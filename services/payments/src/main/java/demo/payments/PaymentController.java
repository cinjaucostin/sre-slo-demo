package demo.payments;

import java.math.BigDecimal;
import java.util.UUID;

import demo.payments.chaos.Chaos;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class PaymentController {

    public record PaymentRequest(long orderId, BigDecimal amount) {
    }

    public record PaymentResponse(String paymentId, long orderId, BigDecimal amount, String status) {
    }

    private final Chaos chaos;

    public PaymentController(Chaos chaos) {
        this.chaos = chaos;
    }

    @PostMapping("/payments")
    public PaymentResponse pay(@RequestBody PaymentRequest request) {
        chaos.apply(20, 60);
        return new PaymentResponse(UUID.randomUUID().toString(), request.orderId(), request.amount(), "APPROVED");
    }
}
