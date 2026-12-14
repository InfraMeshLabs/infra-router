package koboolean.jevrouter.controller;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * DIRECT request deadline against a (stub) Jev API that never answers, with the Router's own Jev timeout longer than the budget:
 * the budget interrupts the blocked call, which cancels the Jev HTTP request (the stub sees the connection close), and the answer
 * is 504 - not the Router's fallback for a failed Jev call.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"jev.timeout=10s", "jev.api-key=test-key"})
class DirectRouteDeadlineJevCallTest {

    private static final HttpServer JEV = stubJev();
    private static final AtomicLong CLOSED_AFTER_MILLIS = new AtomicLong(-1);

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Value("${infra.node.api-key}")
    private String apiKey;

    @DynamicPropertySource
    static void jev(DynamicPropertyRegistry registry) {
        registry.add("jev.base-url", () -> "http://127.0.0.1:" + JEV.getAddress().getPort());
    }

    @AfterAll
    static void stop() {
        JEV.stop(0);
    }

    @Test
    void budgetCancelsTheJevCall_andAnswers504() throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/route"))
                .header("X-Infra-Api-Key", apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"messages": [{"role": "USER", "content": "hello"}], "timeoutMillis": 500, "workers": [
                          {"workerId": 1, "provider": "OLLAMA", "models": [{"provider": "OLLAMA", "modelName": "a", "executionLocation": "LOCAL"}]},
                          {"workerId": 2, "provider": "OLLAMA", "models": [{"provider": "OLLAMA", "modelName": "b", "executionLocation": "LOCAL"}]}]}"""))
                .build();
        long started = System.nanoTime();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(504);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isBetween(450L, 5_000L);
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (CLOSED_AFTER_MILLIS.get() < 0 && System.nanoTime() < until) {
            Thread.sleep(20);
        }
        assertThat(CLOSED_AFTER_MILLIS.get()).as("Jev HTTP call closed by the Router near the budget").isBetween(400L, 5_000L);
    }

    // Jev API stand-in that keeps every answer open (JSON whitespace) until the caller closes the connection.
    private static HttpServer stubJev() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(Executors.newCachedThreadPool());
            server.createContext("/", exchange -> {
                exchange.getRequestBody().readAllBytes();
                long started = System.nanoTime();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, 0);
                OutputStream out = exchange.getResponseBody();
                try {
                    while (true) {
                        out.write(' ');
                        out.flush();
                        Thread.sleep(50);
                    }
                } catch (IOException closed) {
                    CLOSED_AFTER_MILLIS.set(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    exchange.close();
                }
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
