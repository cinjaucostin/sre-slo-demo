package demo.payments.chaos;

import java.util.Map;

import org.springframework.boot.actuate.endpoint.annotation.DeleteOperation;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.ReadOperation;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.boot.actuate.endpoint.web.WebEndpointResponse;
import org.springframework.stereotype.Component;

/**
 * Endpoint Actuator: GET/POST/DELETE /actuator/chaos.
 *
 * E sub /actuator intenționat: SLI-urile exclud uri=~"/actuator.*", deci
 * comenzile de chaos nu se numără în SLO.
 */
@Component
@Endpoint(id = "chaos")
public class ChaosEndpoint {

    private final Chaos chaos;

    public ChaosEndpoint(Chaos chaos) {
        this.chaos = chaos;
    }

    @ReadOperation
    public Map<String, Object> state() {
        return Map.of("errorRate", chaos.errorRate(), "latencyMs", chaos.extraLatencyMs());
    }

    /** POST /actuator/chaos cu {"errorRate": 0.2, "latencyMs": 500} */
    @WriteOperation
    public WebEndpointResponse<Map<String, Object>> configure(double errorRate, long latencyMs) {
        try {
            chaos.configure(errorRate, latencyMs);
        } catch (IllegalArgumentException e) {
            // 400 cu motivul în răspuns (Spring Boot ascunde implicit mesajele excepțiilor)
            return new WebEndpointResponse<>(Map.of("error", e.getMessage()), WebEndpointResponse.STATUS_BAD_REQUEST);
        }
        return new WebEndpointResponse<>(state());
    }

    /** DELETE /actuator/chaos: revine la normal. */
    @DeleteOperation
    public Map<String, Object> reset() {
        chaos.configure(0, 0);
        return state();
    }
}
