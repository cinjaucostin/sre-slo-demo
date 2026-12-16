package demo.orders;

import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicLong;

import demo.orders.chaos.Chaos;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestClient;

@RestController
public class OrderController {

    public record CreateOrder(String item, BigDecimal amount) {
    }

    public record Order(long id, String item, BigDecimal amount, String status, String paymentId) {
    }

    record PaymentRequest(long orderId, BigDecimal amount) {
    }

    record PaymentResponse(String paymentId, String status) {
    }

    private final AtomicLong ids = new AtomicLong();
    private final Chaos chaos;
    private final RestClient payments;

    public OrderController(Chaos chaos, RestClient paymentsClient) {
        this.chaos = chaos;
        this.payments = paymentsClient;
    }

    /** Citire simplă, fără dependențe. */
    @GetMapping("/orders/{id}")
    public Order get(@PathVariable long id) {
        chaos.apply(5, 30);
        return new Order(id, "carte", new BigDecimal("42.50"), "PAID", "demo-" + id);
    }

    /** Creare comandă: apelează payments, deci depinde de sănătatea lui. */
    @PostMapping("/orders")
    @ResponseStatus(HttpStatus.CREATED)
    public Order create(@RequestBody CreateOrder request) {
        chaos.apply(5, 20);
        long id = ids.incrementAndGet();
        PaymentResponse payment = payments.post()
                .uri("/payments")
                .contentType(MediaType.APPLICATION_JSON)
                .body(new PaymentRequest(id, request.amount()))
                .retrieve()
                .body(PaymentResponse.class);
        return new Order(id, request.item(), request.amount(), "PAID", payment.paymentId());
    }
}
