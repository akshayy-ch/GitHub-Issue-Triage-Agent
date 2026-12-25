package com.akshay.triageagent.github;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.akshay.triageagent.config.RepositoryProperties;
import com.akshay.triageagent.queue.FatalException;
import com.akshay.triageagent.queue.RateLimitedException;
import com.akshay.triageagent.queue.RetryableException;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class GithubHttp {
    private com.akshay.triageagent.observability.QuotaSnapshot quota;
    GithubHttp observe(com.akshay.triageagent.observability.QuotaSnapshot snapshot) {
        quota = snapshot;
        return this;
    }
    private static final JsonMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Pattern LINK = Pattern.compile("<([^<>]+)>\\s*;\\s*rel=\"(next|prev|first|last)\"");
    private static final Pattern PAGE = Pattern.compile(
            "(?:per_page=100&page=([1-9][0-9]{0,8})|page=([1-9][0-9]{0,8})&per_page=100)");
    private static final int LIMIT = 2 * 1024 * 1024;
    private final String origin;
    private final RestClient client;
    final Clock clock;
    final String repo;

    long checkQuota() {
        return GithubResponses.number(get("/rate_limit").path("rate"), "remaining");
    }

    GithubHttp(String origin, RepositoryProperties repository, String token, Clock clock, Duration timeout) {
        if (token == null || !token.matches("[A-Za-z0-9._~-]+")) {
            throw new IllegalStateException("A valid GitHub credential is required");
        }
        if (!origin.equals("https://api.github.com") && !origin.matches("http://127\\.0\\.0\\.1:[0-9]{1,5}")) {
            throw new IllegalArgumentException("Invalid origin");
        }
        this.origin = origin;
        this.clock = clock;
        repo = repository.fullName();
        var factory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build());
        factory.setReadTimeout(timeout);
        client = RestClient.builder().baseUrl(origin).requestFactory(factory)
                .defaultHeaders(h -> {
                    h.setBearerAuth(token);
                    h.set(HttpHeaders.ACCEPT, "application/vnd.github+json");
                    h.set("X-GitHub-Api-Version", "2022-11-28");
                    h.set(HttpHeaders.USER_AGENT, "github-issue-triage-agent");
                }).build();
    }

    String issue(int number) {
        if (number <= 0) throw new IllegalArgumentException("Expected positive issue number");
        return "/repos/" + repo + "/issues/" + number;
    }

    JsonNode get(String path, Object... args) {
        return exchange(client.get().uri(path, args)).body();
    }

    JsonNode post(String path, Object payload) {
        return exchange(client.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .body(JSON.writeValueAsBytes(payload))).body();
    }

    List<JsonNode> pages(String path) {
        var result = new ArrayList<JsonNode>();
        for (int page = 1; page <= 10; page++) {
            var response = exchange(client.get().uri(path + "?per_page=100&page={page}", page));
            if (!response.body.isArray() || response.body.size() > 100) throw new MalformedResponse();
            response.body.forEach(result::add);
            boolean next = hasNext(response.links, path, page);
            // A full comment page without continuation is ambiguous. Probe the next fixed page.
            if (!next && !(path.endsWith("/comments") && response.body.size()==100)) return List.copyOf(result);
        }
        throw new FatalException();
    }

    private record Response(JsonNode body, List<String> links) {}

    private boolean hasNext(List<String> links, String path, int page) {
        var seen = new java.util.HashSet<String>();
        boolean more = false;
        for (String header : links) {
            for (String part : header.split(",", -1)) {
                var match = LINK.matcher(part.strip());
                if (!match.matches() || !seen.add(match.group(2))) throw new MalformedResponse();
                String target = match.group(1);
                if (!target.startsWith(origin + path + "?")) throw new MalformedResponse();
                String query = target.substring(target.indexOf('?') + 1);
                var params = PAGE.matcher(query);
                if (!params.matches()) throw new MalformedResponse();
                int number = Integer.parseInt(params.group(1) == null ? params.group(2) : params.group(1));
                boolean valid = switch (match.group(2)) {
                    case "first" -> number == 1;
                    case "prev" -> number == page - 1;
                    case "next" -> number == page + 1;
                    default -> number >= page;
                };
                if (!valid) throw new MalformedResponse();
                more |= number > page;
            }
        }
        if (more != seen.contains("next")) throw new MalformedResponse();
        return more;
    }

    private Response exchange(RestClient.RequestHeadersSpec<?> request) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("GitHub request inside transaction");
        }
        try {
            return request.exchange((req, res) -> {
                int status = res.getStatusCode().value();
                var headers = res.getHeaders();
                long remaining = number(headers.getFirst("X-RateLimit-Remaining"));
                if (quota!=null) quota.observe(headers.getFirst("X-RateLimit-Resource"),remaining);
                if (remaining >= 0) LoggerFactory.getLogger(GithubHttp.class).atDebug()
                        .addKeyValue("remaining", remaining).log("GitHub quota");
                if (status != 200 && status != 201) {
                    byte[] error = status == 403 ? res.getBody().readNBytes(8192) : new byte[0];
                    throw classify(status, headers, remaining, error);
                }
                byte[] bytes = res.getBody().readNBytes(LIMIT + 1);
                if (bytes.length > LIMIT) throw new FatalException();
                var body = JSON.readTree(bytes);
                if (body == null || (!body.isObject() && !body.isArray())) throw new MalformedResponse();
                return new Response(body, List.copyOf(headers.getOrEmpty(HttpHeaders.LINK)));
            });
        } catch (JacksonException badJson) {
            throw new MalformedResponse();
        } catch (RestClientException io) {
            throw new RetryableException();
        }
    }

    private RuntimeException classify(int status, HttpHeaders h, long remaining, byte[] error) {
        if (status == 403 || status == 429) {
            var now = clock.instant();
            // A valid Retry-After identifies throttling even if its deadline has already passed.
            long delay = seconds(h.getFirst(HttpHeaders.RETRY_AFTER), now);
            long reset = number(h.getFirst("X-RateLimit-Reset"));
            if ((remaining == 0 || (status == 429 && remaining < 0))
                    && reset > now.getEpochSecond() && reset <= 253402300799L) {
                delay = Math.max(delay, reset - now.getEpochSecond());
            }
            if (status == 429 || remaining == 0 || delay >= 0 || throttleMessage(error)) {
                if (delay <= 0) return RateLimitedException.withoutGuidance(now);
                Instant at = now.plusSeconds(delay);
                return new RateLimitedException(at.getEpochSecond() == 253402300799L
                        ? Instant.ofEpochSecond(253402300799L) : at);
            }
        }
        return switch (status) {
            case 401, 403, 404, 410, 422 -> new GithubFailure(status);
            default -> new RetryableException();
        };
    }

    private static boolean throttleMessage(byte[] bytes) {
        try {
            var root = JSON.readTree(bytes);
            if (root == null || !root.path("message").isString()) return false;
            String message = root.path("message").asString().toLowerCase(Locale.ROOT);
            return message.startsWith("you have exceeded a secondary rate limit")
                    || message.startsWith("you have triggered an abuse detection mechanism")
                    || message.startsWith("api rate limit exceeded");
        } catch (JacksonException ignored) {
            return false;
        }
    }

    private static long seconds(String value, Instant now) {
        if (value == null) return -1;
        long seconds = number(value);
        if (seconds < 0) {
            try {
                seconds = Math.max(0, ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toEpochSecond() - now.getEpochSecond());
            } catch (java.time.DateTimeException ignored) {
                return -1;
            }
        }
        return seconds <= 253402300799L - now.getEpochSecond() ? seconds : -1;
    }

    private static long number(String value) {
        return value != null && value.matches("[0-9]{1,18}") ? Long.parseLong(value) : -1;
    }
}
