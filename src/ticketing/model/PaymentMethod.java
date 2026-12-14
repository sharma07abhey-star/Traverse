package ticketing.model;

import ticketing.exception.ValidationException;

public enum PaymentMethod {
    UPI, CARD, CASH;

    public static PaymentMethod parse(String text) {
        try {
            return valueOf(text.trim().toUpperCase());
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new ValidationException("Unknown payment method: " + text + " (use UPI, CARD or CASH)");
        }
    }
}
