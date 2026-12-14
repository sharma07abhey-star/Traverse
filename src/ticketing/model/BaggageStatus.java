package ticketing.model;

/** CHECKED_IN -> LOADED (loader thread) -> ARRIVED (claimed at destination) or LOST. CANCELLED if the booking is cancelled. */
public enum BaggageStatus {
    CHECKED_IN, LOADED, ARRIVED, LOST, CANCELLED
}
