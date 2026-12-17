package com.akshay.triageagent.github;

import java.io.*;
import java.net.URI;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import okhttp3.*;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import com.akshay.triageagent.config.RepositoryProperties;

public final class GithubArchiveDownloader implements AutoCloseable {
    private final OkHttpClient http;
    private final String repo, token;
    private final AtomicReference<Call> active = new AtomicReference<>();
    private volatile boolean closed;

    public GithubArchiveDownloader(RepositoryProperties repository, String token) {
        this(repository,token,new OkHttpClient.Builder());
    }

    GithubArchiveDownloader(RepositoryProperties repository, String token, OkHttpClient.Builder builder) {
        this.repo=repository.fullName();
        this.token=token;
        http=builder.proxy(java.net.Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
                .cookieJar(CookieJar.NO_COOKIES).connectTimeout(5,TimeUnit.SECONDS)
                .addNetworkInterceptor(chain -> {
                    if (!active.compareAndSet(chain.call(),null)) throw new IOException("Unexpected archive replay");
                    return chain.proceed(chain.request());
                }).build();
    }

    private final AtomicReference<Call> running = new AtomicReference<>();

    private Response send(Request request,long end) throws IOException {
        if (closed || Thread.currentThread().isInterrupted() || System.nanoTime()-end>=0) throw new InterruptedIOException();
        Call call=http.newCall(request);
        call.timeout().deadlineNanoTime(end);
        running.set(call);
        active.set(call);
        if (closed) call.cancel();
        return call.execute();
    }

    public byte[] download(String sha,long end) throws IOException {
        if (TransactionSynchronizationManager.isActualTransactionActive() || !sha.matches("[a-f0-9]{40}"))
            throw new IllegalStateException("Invalid archive scope");
        try {
            Request api=new Request.Builder().url("https://api.github.com/repos/"+repo+"/tarball/"+sha)
                    .header("Authorization","Bearer "+token).header("Accept-Encoding","identity").build();
            String destination;
            try (Response response=send(api,end)) {
                if (response.code()!=302 || response.headers("Location").size()!=1) throw new IOException();
                destination=response.header("Location");
                URI u=URI.create(destination);
                if (!"https".equals(u.getScheme()) || !"codeload.github.com".equals(u.getRawAuthority())
                        || u.getRawFragment()!=null || destination.length()>8192
                        || !("/"+repo+"/legacy.tar.gz/"+sha).equals(u.getRawPath())) throw new IOException();
            }
            Request archive=new Request.Builder().url(destination).header("Accept-Encoding","identity").build();
            try (Response response=send(archive,end)) {
                if (response.code()!=200 || response.body()==null ||
                        !"identity".equalsIgnoreCase(response.header("Content-Encoding","identity"))) throw new IOException();
                int limit=32<<20;
                if (response.body().contentLength()>limit) throw new IOException();
                byte[] data=response.body().byteStream().readNBytes(limit+1);
                if (data.length>limit || System.nanoTime()-end>=0) throw new IOException();
                return data;
            }
        } catch (IllegalArgumentException | IOException invalid) {
            throw new IOException("Archive transfer failed");
        } finally {
            running.set(null);
            active.set(null);
        }
    }

    @Override public void close() {
        closed=true;
        Call call=running.get();
        if (call!=null) call.cancel();
        http.connectionPool().evictAll();
    }
}
