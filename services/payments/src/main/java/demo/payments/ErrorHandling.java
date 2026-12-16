package demo.payments;

import demo.payments.chaos.ChaosException;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Erorile serverului ies ca 5xx. Altfel Micrometer le-ar număra ca succes
 * (outcome=SUCCESS), iar SLI-ul de disponibilitate ar minți.
 */
@RestControllerAdvice
public class ErrorHandling {

    private static final Logger log = LoggerFactory.getLogger(ErrorHandling.class);

    private final ObservationRegistry observations;

    public ErrorHandling(ObservationRegistry observations) {
        this.observations = observations;
    }

    @ExceptionHandler(ChaosException.class)
    public ProblemDetail chaos(ChaosException e) {
        marcheazaEroarea(e);
        // Logăm o singură dată, aici unde tratăm eroarea.
        log.warn("Plată eșuată: {}", e.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
    }

    /**
     * O excepție tratată aici nu mai ajunge la Spring ca „eroare”: fără acest pas,
     * span-ul request-ului n-ar fi marcat ca eșuat în Tempo (deși răspunsul e 5xx),
     * iar eticheta `exception` din metrici ar rămâne "none".
     * Observația curentă e cea a request-ului HTTP; error() anunță atât metricile,
     * cât și tracing-ul (status ERROR + evenimentul cu excepția pe span).
     */
    private void marcheazaEroarea(Throwable e) {
        Observation current = observations.getCurrentObservation();
        if (current != null) {
            current.error(e);
        }
    }
}
