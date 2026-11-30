package com.akshay.triageagent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import com.github.tomakehurst.wiremock.WireMockServer;
import org.junit.jupiter.api.Test;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.options;
import static org.assertj.core.api.Assertions.assertThat;

class WireMockSmokeTests {

    @Test
    void resolvedStandaloneWireMockServesALoopbackHttpExchange() throws Exception {
        var server = new WireMockServer(options().bindAddress("127.0.0.1").dynamicPort());
        server.start();
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()) {
            server.stubFor(get("/fixture").willReturn(aResponse().withStatus(200).withBody("fixture response")));
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/fixture"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.body()).isEqualTo("fixture response");
            server.verify(1, getRequestedFor(com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo("/fixture")));
        } finally {
            server.stop();
        }
    }
}
