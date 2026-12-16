package demo.orders;

import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@SpringBootApplication
public class OrdersApplication {

    public static void main(String[] args) {
        SpringApplication.run(OrdersApplication.class, args);
    }

    /**
     * Client către payments. Builder-ul vine din Spring Boot, deci apelurile
     * apar automat în metrica http_client_requests_seconds.
     * Timeout-ul de citire de 2s face ca o latență mare în payments să devină
     * eroare (504) în orders: așa se propagă problemele între servicii.
     */
    @Bean
    RestClient paymentsClient(RestClient.Builder builder, @Value("${payments.url}") String paymentsUrl) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(Duration.ofSeconds(1));
        requestFactory.setReadTimeout(Duration.ofSeconds(2));
        return builder.baseUrl(paymentsUrl).requestFactory(requestFactory).build();
    }
}
