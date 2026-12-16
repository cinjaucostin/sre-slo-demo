package demo.payments.chaos;

public class ChaosException extends RuntimeException {

    public ChaosException() {
        super("Eroare injectată de chaos");
    }
}
