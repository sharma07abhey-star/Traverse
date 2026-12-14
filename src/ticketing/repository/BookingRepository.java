package ticketing.repository;

import java.util.List;

import ticketing.model.Baggage;
import ticketing.model.BaggageStatus;
import ticketing.model.Booking;

/** Booking + baggage must always be written together, so they share one repository. */
public interface BookingRepository extends Repository<Booking> {

    /**
     * Atomically stores the booking and all its baggage (JDBC: one transaction, commit or rollback).
     * Sets ids and tag numbers on the objects passed in.
     *
     * @throws ticketing.exception.SeatUnavailableException if the seat is already confirmed for the trip
     */
    Booking saveWithBaggage(Booking booking, List<Baggage> baggage);

    boolean isSeatTaken(int tripId, int seatNo);

    /** Marks the booking and all its baggage as CANCELLED in one atomic step. */
    boolean cancelBooking(int bookingId);

    List<Baggage> findBaggageByBooking(int bookingId);

    List<Baggage> findAllBaggage();

    /** CHECKED_IN -> LOADED. Returns false if the bag was cancelled (or already loaded) meanwhile. */
    boolean markLoaded(int baggageId);

    /** CONFIRMED -> CHECKED_IN. Returns false if the booking is not CONFIRMED (cancelled or already checked in). */
    boolean markCheckedIn(int bookingId);

    /** Compare-and-set on a bag's status (e.g. LOADED -> LOST). Returns false if the bag was not in state {@code from}. */
    boolean updateBaggageStatus(int baggageId, BaggageStatus from, BaggageStatus to);

    /**
     * Adds a bag to an existing active booking and raises booking.baggage_fee by the bag's fee. If the booking
     * is already paid, the payment amount grows by the same fee. All in one transaction. Sets id and tag on the bag.
     */
    Baggage addBaggage(int bookingId, Baggage bag);

    /**
     * Applies a seat / flight change in ONE transaction: the booking row, the new fee of every bag and the payment
     * amount (+paymentDelta, only if a payment exists). Rolls back everything on any failure.
     *
     * @throws ticketing.exception.SeatUnavailableException if the new seat is taken
     */
    Booking modifyBooking(Booking changed, List<Baggage> bagsWithNewFees, double paymentDelta);
}
