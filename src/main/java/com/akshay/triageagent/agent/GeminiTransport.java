package com.akshay.triageagent.agent;

import java.io.IOException;
import java.net.ProtocolException;
import java.net.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.akshay.triageagent.config.GeminiProperties;
import com.akshay.triageagent.queue.*;
import com.google.genai.Client;
import com.google.genai.types.ClientOptions;
import com.google.genai.types.HttpOptions;
import com.google.genai.types.HttpRetryOptions;
import okhttp3.*;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.google.genai.GoogleGenAiChatModel;
import org.springframework.ai.google.genai.GoogleGenAiChatOptions;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public final class GeminiTransport implements AutoCloseable {
    private static final String ORIGIN = "https://generativelanguage.googleapis.com";
    private static final String PATH = "/v1beta/models/" + GeminiProperties.MODEL + ":generateContent";
    private static final int MAX_BYTES = 256 * 1024;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("gemini-deadline").factory());
    private final ThreadLocal<Invocation> active = new ThreadLocal<>();
    private final Client client;
    private final ChatModel model;
    private final String endpoint;

    public GeminiTransport(String key) {
        this(key, 0);
    }

    // The only alternate destination is a literal loopback address, selected inside this package.
    GeminiTransport(String key, int port) {
        String origin = port == 0 ? ORIGIN : "http://127.0.0.1:" + port;
        endpoint = origin + PATH;
        timer.setRemoveOnCancelPolicy(true);
        var transport = new OkHttpClient.Builder().proxy(Proxy.NO_PROXY)
                .retryOnConnectionFailure(false).followRedirects(false).followSslRedirects(false)
                .connectTimeout(Duration.ofSeconds(5)).readTimeout(Duration.ofSeconds(15))
                .callTimeout(Duration.ofSeconds(30))
                .addInterceptor(this::register).addNetworkInterceptor(this::transmit).build();
        var options = HttpOptions.builder().baseUrl(origin + "/").apiVersion("v1beta").timeout(30000)
                .retryOptions(HttpRetryOptions.builder().attempts(1).httpStatusCodes(List.<Integer>of()).build());
        client = Client.builder().vertexAI(false).apiKey(key).httpOptions(options.build())
                .clientOptions(ClientOptions.builder().customHttpClient(transport).build()).build();
        try {
            if (client.vertexAI()) throw new IllegalStateException();
            model = GoogleGenAiChatModel.builder().genAiClient(client)
                    .options(GoogleGenAiChatOptions.builder().model(GeminiProperties.MODEL)
                            .includeExtendedUsageMetadata(true).build())
                    .retryTemplate(new RetryTemplate(RetryPolicy.withMaxRetries(0))).build();
        } catch (RuntimeException invalid) {
            client.close();
            throw new IllegalStateException("Provider initialization failed");
        }
    }

    private Invocation owner(Interceptor.Chain chain) throws IOException {
        var inv = active.get();
        if (inv == null || !chain.request().method().equals("POST")
                || !endpoint.equals(chain.request().url().toString())) throw new ProtocolException();
        return inv;
    }

    private Response register(Interceptor.Chain chain) throws IOException {
        var inv = owner(chain);
        if (!inv.call.compareAndSet(null, chain.call())) throw new ProtocolException();
        inv.checkPermit();
        if (inv.revoked.get()) throw new ProtocolException();
        Response response = null;
        try {
            response = chain.proceed(inv.wire.correlate(chain.request(),inv.input-512));
            // Application interceptor sees decompressed bytes. Never let the SDK buffer an unbounded body.
            try (var peek=response.peekBody(MAX_BYTES + 1L)) {
                if (peek.contentLength() > MAX_BYTES) throw new ProtocolException();
                inv.wire.inspect(peek.string(),MAX_BYTES);
            }
            inv.bodyReceived = true;
            return response;
        } catch (IOException | RuntimeException error) {
            if (error instanceof IOException && !(error instanceof ProtocolException)
                    && inv.deadlineCancelled.get() && chain.call().isCanceled()) inv.cancelledIo=true;
            if (response!=null) response.close();
            throw error;
        }
    }

    private Response transmit(Interceptor.Chain chain) throws IOException {
        var inv = owner(chain);
        var body = chain.request().body();
        long size = body == null ? -1 : body.contentLength();
        if (size < 1 || size > inv.input - 512) {
            inv.over = true;
            throw new ProtocolException();
        }
        inv.checkPermit();
        if (chain.call() != inv.call.get() || inv.revoked.get() || !inv.sent.compareAndSet(false, true)) {
            throw new ProtocolException();
        }
        Response response = chain.proceed(chain.request());
        inv.status = response.code();
        inv.retry = response.header("Retry-After");
        if (!response.isSuccessful()) {
            // Stop before OkHttp's follow-up interceptor can replay a 503 with Retry-After zero.
            response.close();
            throw new ProtocolException();
        }
        return response;
    }

    static final class Invocation {
        final RunContext run;
        final GeminiWire wire=new GeminiWire();
        final int input;
        final AtomicReference<Call> call = new AtomicReference<>();
        final AtomicBoolean sent = new AtomicBoolean();
        final AtomicBoolean revoked = new AtomicBoolean();
        Integer status;
        String retry;
        volatile boolean over;
        volatile boolean bodyReceived, cancelledIo, expiredBeforeSend;

        void checkPermit() {
            run.job.check();
            if (!sent.get() && (deadlineCancelled.get() || run.remaining()<=0)) {
                expiredBeforeSend=true;
                throw run.stop(RunLimit.Reason.DEADLINE);
            }
        }
        final AtomicBoolean deadlineCancelled = new AtomicBoolean();

        void expire() {
            deadlineCancelled.set(true);
            cancel();
        }

        Invocation(RunContext run, int input) {
            this.run = run;
            this.input = input;
        }

        void cancel() {
            revoked.set(true);
            Call current = call.get();
            if (current != null) current.cancel();
        }

        RuntimeException failure() {
            run.job.check();
            if (wire.correlationFailure) return new ProviderFailure(ProviderFailure.Kind.PROVIDER_PROTOCOL);
            if (over) return new RunLimit(RunLimit.Reason.BUDGET,true);
            if (status != null && (status >= 500 || status == 408)) return new RetryableException();
            if (status != null && (status == 401 || status == 403))
                return new ProviderFailure(ProviderFailure.Kind.PROVIDER_AUTH);
            if (status != null && status == 429) {
                var now = Instant.now();
                try {
                    if (retry != null) {
                        Instant at = retry.matches("[0-9]{1,18}") ? now.plusSeconds(Long.parseLong(retry))
                                : ZonedDateTime.parse(retry, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                        if (at.isAfter(now)) return new RateLimitedException(at);
                    }
                } catch (java.time.DateTimeException | IllegalArgumentException ignored) {
                    // Missing, malformed or unrepresentable delay uses durable queue fallback.
                }
                return RateLimitedException.withoutGuidance(now);
            }
            if (expiredBeforeSend && !sent.get() && status==null) return run.stop(RunLimit.Reason.DEADLINE);
            if (cancelledIo && !bodyReceived && (status == null || status == 200))
                return run.stop(RunLimit.Reason.DEADLINE);
            if (status == null) return new RetryableException();
            return new ProviderFailure(ProviderFailure.Kind.PROVIDER_PROTOCOL);
        }
    }

    ChatResponse call(Prompt prompt, Invocation invocation) {
        if (invocation.revoked.get() || active.get() != null || TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Invalid provider scope");
        }
        RunContext run = invocation.run;
        run.check();
        Runnable abort = invocation::cancel;
        var cancellation = run.job.cancellation();
        cancellation.register(abort);
        try {
            var timeout = timer.schedule(invocation::expire, Math.max(0, run.remaining()), TimeUnit.NANOSECONDS);
            try {
                invocation.wire.expected=prompt.getInstructions().stream()
                        .filter(org.springframework.ai.chat.messages.ToolResponseMessage.class::isInstance)
                        .map(org.springframework.ai.chat.messages.ToolResponseMessage.class::cast)
                        .flatMap(message->message.getResponses().stream()).toList();
                active.set(invocation);
                run.check();
                ChatResponse response;
                try {
                    response = model.call(prompt);
                } catch (RuntimeException failure) {
                    if (failure instanceof RunLimit limit && !invocation.sent.get() && !invocation.over)
                        throw limit;
                    throw invocation.failure();
                }
                run.job.check();
                if (response==null && (invocation.status==null || invocation.status==200))
                    throw new ProviderFailure(ProviderFailure.Kind.PROVIDER_PROTOCOL);
                if (!invocation.sent.get() || invocation.status == null || invocation.status != 200) {
                    throw invocation.failure();
                }
                return response;
            } finally {
                invocation.wire.expected=List.of();
                active.remove();
                timeout.cancel(false);
            }
        } finally {
            invocation.revoked.set(true);
            cancellation.remove(abort);
        }
    }

    @Override public void close() {
        timer.shutdownNow();
        client.close();
    }
}
