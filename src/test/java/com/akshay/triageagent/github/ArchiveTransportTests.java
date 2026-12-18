package com.akshay.triageagent.github;

import com.akshay.triageagent.config.RepositoryProperties;
import java.util.*;
import java.io.IOException;
import okhttp3.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.assertj.core.api.Assertions.*;

class ArchiveTransportTests {
    private static final String SHA="a".repeat(40);
    private static final String DEST="https://codeload.github.com/org/repo/legacy.tar.gz/"+SHA;
    private final List<Request> requests=new ArrayList<>();

    private byte[] fetch(String location,int code) throws IOException {
        var builder=new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.add(chain.request());
            var reply=new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .message("fixture").body(ResponseBody.create(new byte[]{12,34},null));
            if (requests.size()==1) return reply.code(302).header("Location",location)
                    .header("Set-Cookie","fixture=value").build();
            return reply.code(code).build();
        });
        try (var downloader=new GithubArchiveDownloader(new RepositoryProperties("org","repo"),"fixture",builder)) {
            return downloader.download(SHA,System.nanoTime()+5_000_000_000L);
        }
    }

    @Test void onlyApiGetsAuthentication() throws IOException {
        assertThat(fetch(DEST+"?signed=fixture",200)).containsExactly(12,34);
        assertThat(requests).hasSize(2);
        assertThat(requests.getFirst().url().host()).isEqualTo("api.github.com");
        assertThat(requests.getFirst().header("Authorization")).isEqualTo("Bearer fixture");
        assertThat(requests.getLast().headers().names()).containsExactly("Accept-Encoding");
    }

    @ParameterizedTest @ValueSource(strings={"http://codeload.github.com","https://codeload.github.com.evil.test",
            "https://user@codeload.github.com","https://codeload.github.com:8443","https://api.github.com",
            "https://codeload.github.com/wrong","https://codeload.github.com/%2e%2e"})
    void rejectOriginOrScope(String origin) {
        assertThatThrownBy(()->fetch(origin+"/org/repo/legacy.tar.gz/"+SHA,200)).isInstanceOf(IOException.class);
        assertThat(requests).hasSize(1);
    }

    @Test void noSecondRedirectOrSignedLocationDiagnostic() {
        assertThatThrownBy(()->fetch(DEST+"?signed=sensitive",302)).isInstanceOf(IOException.class)
                .hasMessageNotContaining("sensitive").hasNoCause();
        assertThat(requests).hasSize(2);
    }

    @ParameterizedTest @ValueSource(ints={200,503})
    void wirePermitAndHeaderIsolation(int status) throws Exception {
        var server=com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        var seen=new java.util.concurrent.CopyOnWriteArrayList<com.sun.net.httpserver.Headers>();
        server.createContext("/",exchange->{
            try(exchange) {
                seen.add(exchange.getRequestHeaders());
                if (seen.size()==1) {
                    exchange.getResponseHeaders().set("Location",DEST);
                    exchange.getResponseHeaders().set("Set-Cookie","fixture=value");
                    exchange.sendResponseHeaders(302,-1);
                } else {
                    exchange.getResponseHeaders().set("Retry-After","0");
                    exchange.sendResponseHeaders(status,1);
                    exchange.getResponseBody().write(42);
                }
            }
        });
        server.start();
        var builder=new OkHttpClient.Builder().addInterceptor(chain->chain.proceed(chain.request().newBuilder()
                .url("http://127.0.0.1:"+server.getAddress().getPort()+"/").build()));
        try(var downloader=new GithubArchiveDownloader(new RepositoryProperties("org","repo"),"fixture",builder)) {
            long end=System.nanoTime()+5_000_000_000L;
            if(status==200) assertThat(downloader.download(SHA,end)).containsExactly(42);
            else assertThatThrownBy(()->downloader.download(SHA,end)).isInstanceOf(IOException.class);
            assertThat(seen).hasSize(2);
            assertThat(seen.getFirst().getFirst("Authorization")).isEqualTo("Bearer fixture");
            assertThat(seen.getLast().getFirst("Authorization")).isNull();
            assertThat(seen.getLast().getFirst("Cookie")).isNull();
        } finally { server.stop(0); }
    }
}
