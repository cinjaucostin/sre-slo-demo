package demo.orders;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;

import demo.orders.chaos.ChaosException;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

/**
 * Fiecare eroare a serverului iese ca 5xx, ca să intre corect în SLI.
 * Greșeala clasică ar fi să prindem excepția și să întoarcem 200 cu
 * {"status": "FAILED"}: Micrometer ar număra request-ul ca succes.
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
        log.warn("Comandă eșuată: {}", e.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
    }

    /** payments a răspuns cu eroare. */
    @ExceptionHandler(RestClientResponseException.class)
    public ProblemDetail paymentsFailed(RestClientResponseException e) {
        marcheazaEroarea(e);
        log.warn("payments a răspuns cu {}", e.getStatusCode());
        return ProblemDetail.forStatusAndDetail(HttpStatus.BAD_GATEWAY,
                "Serviciul payments a răspuns cu " + e.getStatusCode().value());
    }

    /**
     * Orice altă problemă în apelul către payments: timeout sau serviciu indisponibil.
     *
     * Prindem RestClientException (clasa de bază), nu doar ResourceAccessException:
     * un timeout la citirea răspunsului poate ajunge împachetat într-un
     * RestClientException generic, cu SocketTimeoutException drept cauză.
     */
    @ExceptionHandler(RestClientException.class)
    public ProblemDetail paymentsUnavailable(RestClientException e) {
        marcheazaEroarea(e);
        if (isTimeout(e)) {
            log.warn("payments nu a răspuns în 2s");
            return ProblemDetail.forStatusAndDetail(HttpStatus.GATEWAY_TIMEOUT,
                    "Serviciul payments nu a răspuns la timp");
        }
        log.warn("payments indisponibil: {}", e.getMessage());
        return ProblemDetail.forStatusAndDetail(HttpStatus.SERVICE_UNAVAILABLE,
                "Serviciul payments nu este disponibil");
    }

    private static boolean isTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SocketTimeoutException || t instanceof HttpTimeoutException) {
                return true;
            }
        }
        return false;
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
