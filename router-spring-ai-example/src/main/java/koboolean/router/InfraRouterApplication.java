package koboolean.router;

import com.inframesh.node.connection.NodeRequestHandler;
import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.router.RoutingResponse;
import koboolean.router.service.RouterService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.context.annotation.Bean;

@SpringBootApplication
public class InfraRouterApplication {

    public static void main(String[] args) {
        SpringApplication.run(InfraRouterApplication.class, args);
    }

    /**
     * Router REQUEST handler: serves routing REQUESTs received over the OUTBOUND persistent
     * connection with the same {@link RouterService} DIRECT's {@code POST /api/v1/route} uses -
     * only the transport differs. The connection itself (WebSocket, auth, heartbeat, reconnect,
     * lifecycle) comes from infra-node's Outbound Connection SDK, and this bean is only picked up
     * when {@code inframesh.node.connection-mode: OUTBOUND}.
     */
    @Bean
    public NodeRequestHandler<RoutingRequest, RoutingResponse> outboundRequestHandler(RouterService routerService) {
        return NodeRequestHandler.of(RoutingRequest.class, routerService::route);
    }

    /**
     * Sends Ollama request bodies with Content-Length instead of chunked. Ollama (Go net/http) notices a closed client connection
     * only after it has read the request body to its end; with chunked encoding the final empty chunk arrives after the JSON and is
     * never read, so an aborted routing call (DIRECT request deadline, DIRECT_ROUTE_CANCEL, OUTBOUND CANCEL) ended here while Ollama
     * kept generating until done (measured: 2 s budget, the routing model still ran its full ~5 s). With Content-Length, closing the
     * connection stops the generation. The routing model is called without streaming, so its JSON bodies are read whole anyway.
     * Same setting as infra-worker's worker-webmvc-example.
     */
    @Bean
    public RestClientCustomizer bufferedRequestBodies() {
        return builder -> builder.bufferContent((uri, method) -> true);
    }
}
