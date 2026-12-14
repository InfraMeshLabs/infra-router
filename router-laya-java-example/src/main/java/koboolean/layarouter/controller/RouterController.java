package koboolean.layarouter.controller;

import com.inframesh.node.connection.ResponseFormatGuard;
import com.inframesh.node.controller.NodeEndpoints;
import com.inframesh.node.properties.NodeProperties;

import com.inframesh.node.dto.router.RoutingRequest;
import com.inframesh.node.dto.router.RoutingResponse;
import koboolean.layarouter.service.RouterService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * Router-only API: a Routing Decision, not an inference call.
 * <p>
 * {@code /route} here means "choose a Worker for this request" — it never
 * runs AI inference and it never calls a Worker itself. There is
 * intentionally no {@code /stream} endpoint: the Router is not a runtime.
 */
@RestController
@RequiredArgsConstructor
public class RouterController {

    private final RouterService routerService;
    private final NodeProperties nodeProperties;

    // v1 for every request, v2 (DIRECT_PROTOCOL_V2) for requests carrying a response format - Console sends a JSON schema only to a
    // Router declaring ROUTING_RESPONSE_SCHEMA_SENSITIVITY, and only on v2. Both paths check the format first (a schema without that
    // declaration is refused) and then route with the same sensitivity judgment.
    @PostMapping({NodeEndpoints.ROUTE, NodeEndpoints.ROUTE_V2})
    public RoutingResponse route(@RequestBody RoutingRequest request) {
        // Request deadline (timeoutMillis): DIRECT only - the SDK enforces it over OUTBOUND (DirectRequestDeadline).
        return DirectRequestDeadline.run(request.timeoutMillis(), () -> {
            ResponseFormatGuard.check(request, nodeProperties.capabilities());
            return routerService.route(request);
        });
    }
}
