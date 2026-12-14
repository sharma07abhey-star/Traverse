package ticketing.model;

/** CONFIRMED -> CHECKED_IN (online check-in, cancellation no longer allowed) or CONFIRMED -> CANCELLED. */
public enum BookingStatus {
    CONFIRMED, CHECKED_IN, CANCELLED
}
