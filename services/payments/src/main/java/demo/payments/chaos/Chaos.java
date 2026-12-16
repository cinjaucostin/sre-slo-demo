package demo.payments.chaos;

import java.util.concurrent.ThreadLocalRandom;

import org.springframework.stereotype.Component;

/**
 * Injectează latență și erori în request-uri, ca să putem vedea cum reacționează
 * SLI-urile, error budget-ul și alertele. Se controlează din /actuator/chaos.
 */
@Component
public class Chaos {

    private volatile double errorRate = 0.0;
    private volatile long extraLatencyMs = 0;

    /**
     * Simulează munca unui request: o latență de bază aleatoare în [baseMinMs, baseMaxMs],
     * plus latența injectată, apoi o eroare cu probabilitatea errorRate.
     */
    public void apply(long baseMinMs, long baseMaxMs) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        long latency = random.nextLong(baseMinMs, baseMaxMs + 1);
        if (extraLatencyMs > 0) {
            // ±25% jitter, ca distribuția să nu fie o linie perfectă
            latency += (long) (extraLatencyMs * (0.75 + random.nextDouble() * 0.5));
        }
        sleep(latency);
        if (random.nextDouble() < errorRate) {
            throw new ChaosException();
        }
    }

    public void configure(double errorRate, long extraLatencyMs) {
        if (errorRate < 0 || errorRate > 1) {
            throw new IllegalArgumentException("errorRate trebuie să fie între 0 și 1");
        }
        if (extraLatencyMs < 0) {
            throw new IllegalArgumentException("latencyMs nu poate fi negativ");
        }
        this.errorRate = errorRate;
        this.extraLatencyMs = extraLatencyMs;
    }

    public double errorRate() {
        return errorRate;
    }

    public long extraLatencyMs() {
        return extraLatencyMs;
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
