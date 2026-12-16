package demo.payments;

import io.micrometer.tracing.exporter.SpanExportingPredicate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
class TracingConfig {

    /**
     * Nu trimite în Tempo span-urile pentru /actuator/* (health-check-uri, scrape-uri
     * Prometheus): ar fi zeci pe minut, fără valoare la investigare.
     * Metricile pentru /actuator rămân neatinse; SLI-urile le exclud oricum.
     */
    @Bean
    SpanExportingPredicate faraActuator() {
        return span -> !span.getTags().getOrDefault("uri", "").startsWith("/actuator");
    }
}
