package koboolean.layarouter.controller;

import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.router.RoutingResponse;
import koboolean.layarouter.service.RouterService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * DIRECT request deadline on the real route endpoint: absent = as before, expired = 504 without routing, a used-up budget interrupts
 * the routing and answers 504 (no Worker, no fallback), and the next request on the same (only) server thread routes normally.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "server.tomcat.threads.max=1")
class DirectRouteDeadlineHttpTest {

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @LocalServerPort
    private int port;

    @Value("${infra.node.api-key}")
    private String apiKey;

    @MockitoBean
    private RouterService routerService;

    // Needs checkpoints on disk; not used here (RouterService is mocked).
    @MockitoBean
    private koboolean.layarouter.laya.LayaTierClassifier classifier;

    @Test
    void expired_isRefusedWithoutRouting() throws Exception {
        assertThat(route(0L).statusCode()).isEqualTo(504);
        assertThat(route(-1L).statusCode()).isEqualTo(504);
        verify(routerService, never()).route(any(RoutingRequest.class));
    }

    @Test
    void usedUpBudget_interruptsTheRouting_then504_andTheNextRequestRoutesNormally() throws Exception {
        AtomicBoolean interrupted = new AtomicBoolean();
        when(routerService.route(any(RoutingRequest.class))).thenAnswer(invocation -> {
            try {
                new CountDownLatch(1).await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted.set(true);
                throw new IllegalStateException("aborted", e);
            }
            return new RoutingResponse(1L);
        });
        long started = System.nanoTime();
        assertThat(route(300L).statusCode()).isEqualTo(504);
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isBetween(250L, 5_000L);
        assertThat(interrupted).isTrue();

        when(routerService.route(any(RoutingRequest.class))).thenReturn(new RoutingResponse(1L));
        HttpResponse<String> next = route(5_000L);
        assertThat(next.statusCode()).isEqualTo(200);
        assertThat(JsonMapper.shared().readTree(next.body()).get("workerId").asLong()).isEqualTo(1L);
    }

    @Test
    void absent_isNotBounded() throws Exception {
        when(routerService.route(any(RoutingRequest.class))).thenAnswer(invocation -> {
            Thread.sleep(600);
            return new RoutingResponse(1L);
        });
        assertThat(route(null).statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> route(Long timeoutMillis) throws Exception {
        String budget = timeoutMillis == null ? "" : ", \"timeoutMillis\": " + timeoutMillis;
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/route"))
                .header("X-Infra-Api-Key", apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"messages": [{"role": "USER", "content": "hello"}], "workers": [{"workerId": 1, "provider": "OLLAMA",
                          "models": [{"provider": "OLLAMA", "modelName": "m", "executionLocation": "LOCAL"}]}]""" + budget + "}"))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }
}
