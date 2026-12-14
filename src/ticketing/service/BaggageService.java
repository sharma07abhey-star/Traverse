package ticketing.service;

import java.util.List;

import ticketing.concurrent.BaggageProcessor;
import ticketing.exception.NotFoundException;
import ticketing.exception.ValidationException;
import ticketing.model.Baggage;
import ticketing.model.BaggageStatus;
import ticketing.model.Booking;
import ticketing.model.SpecialItem;
import ticketing.repository.BookingRepository;

/**
 * Baggage lifecycle after booking: prepaid extra bags (with optional special-item fee),
 * CHECKED_IN -> LOADED (loader threads) -> ARRIVED (claimed) or LOST.
 */
public class BaggageService {
    public static final double PREPAID_BAG_FEE = 1500;       // flat price of one extra bag
    public static final double PREPAID_EXTRA_KG_FACTOR = 0.8; // overweight kilos are 20% cheaper than at the airport
    public static final int MAX_PREPAID_BAGS = 2;

    private final BookingRepository bookings;
    private final BaggageProcessor processor;
    private final AuditLog audit;

    public BaggageService(BookingRepository bookings, BaggageProcessor processor, AuditLog audit) {
        this.bookings = bookings;
        this.processor = processor;
        this.audit = audit;
    }

    public Baggage get(int baggageId) {
        return bookings.findAllBaggage().stream().filter(g -> g.getId() == baggageId).findFirst()
                .orElseThrow(() -> new NotFoundException("No bag with id " + baggageId));
    }

    /** Fee of a prepaid bag: flat price + discounted overweight + special-item fee. */
    public static double prepaidFee(Booking b, double weightKg, SpecialItem item) {
        double extraKg = Math.max(0, weightKg - b.getTravelClass().getFreeAllowanceKg());
        return PREPAID_BAG_FEE + extraKg * b.getTravelClass().getExtraRatePerKg() * PREPAID_EXTRA_KG_FACTOR
                + item.getFee();
    }

    /** Adds an extra bag beyond the class limit. The fee goes onto the booking and onto the payment if already paid. */
    public Baggage addPrepaidBag(int bookingId, double weightKg, SpecialItem item) {
        Booking b = bookings.findById(bookingId)
                .orElseThrow(() -> new NotFoundException("No booking with id " + bookingId));
        if (!b.isActive()) {
            throw new ValidationException("Booking " + bookingId + " is cancelled");
        }
        if (weightKg <= 0 || weightKg > BaggageFeeCalculator.MAX_BAG_WEIGHT_KG) {
            throw new ValidationException("A bag must weigh between 0 and " + BaggageFeeCalculator.MAX_BAG_WEIGHT_KG + " kg");
        }
        long prepaid = bookings.findBaggageByBooking(bookingId).stream()
                .filter(g -> g.isPrepaid() && g.getStatus() != BaggageStatus.CANCELLED).count();
        if (prepaid >= MAX_PREPAID_BAGS) {
            throw new ValidationException("At most " + MAX_PREPAID_BAGS + " prepaid extra bags per booking");
        }
        Baggage saved = bookings.addBaggage(bookingId, new Baggage(weightKg, prepaidFee(b, weightKg, item), item));
        processor.submit(saved);                                  // goes to the loader threads like any other bag
        audit.log("EXTRA_BAG", String.format("booking=%d tag=%s fee=%.2f item=%s",
                bookingId, saved.getTagNo(), saved.getFee(), item));
        return saved;
    }

    public void reportLost(int baggageId) {
        Baggage g = get(baggageId);
        if (g.getStatus() != BaggageStatus.CHECKED_IN && g.getStatus() != BaggageStatus.LOADED) {
            throw new ValidationException("Bag " + g.getTagNo() + " is " + g.getStatus() + " and cannot be reported lost");
        }
        if (!bookings.updateBaggageStatus(baggageId, g.getStatus(), BaggageStatus.LOST)) {
            throw new ValidationException("Bag " + g.getTagNo() + " changed state, try again");
        }
        audit.log("BAG_LOST", "tag=" + g.getTagNo() + " booking=" + g.getBookingId());
    }

    /** Passenger collects the bag at the destination: LOADED -> ARRIVED. */
    public void claim(int baggageId) {
        Baggage g = get(baggageId);
        if (g.getStatus() != BaggageStatus.LOADED) {
            throw new ValidationException(g.getStatus() == BaggageStatus.CHECKED_IN
                    ? "Bag " + g.getTagNo() + " is not loaded yet" : "Bag " + g.getTagNo() + " is " + g.getStatus());
        }
        if (!bookings.updateBaggageStatus(baggageId, BaggageStatus.LOADED, BaggageStatus.ARRIVED)) {
            throw new ValidationException("Bag " + g.getTagNo() + " changed state, try again");
        }
        audit.log("BAG_CLAIMED", "tag=" + g.getTagNo() + " booking=" + g.getBookingId());
    }

    public List<Baggage> ofBooking(int bookingId) {
        return bookings.findBaggageByBooking(bookingId);
    }
}
