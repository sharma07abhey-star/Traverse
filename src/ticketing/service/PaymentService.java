package ticketing.service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import ticketing.exception.ValidationException;
import ticketing.model.Booking;
import ticketing.model.Payment;
import ticketing.model.PaymentMethod;
import ticketing.model.PaymentStatus;
import ticketing.repository.Repository;

public class PaymentService {
    private final Repository<Payment> payments;
    private final BookingService bookingService;
    private final TripService tripService;
    private final AuditLog audit;

    public PaymentService(Repository<Payment> payments, BookingService bookingService, TripService tripService,
                          AuditLog audit) {
        this.audit = audit;
        this.payments = payments;
        this.bookingService = bookingService;
        this.tripService = tripService;
    }

    public synchronized Payment pay(int bookingId, PaymentMethod method) {
        Booking b = bookingService.getBooking(bookingId);
        if (!b.isActive()) {
            throw new ValidationException("Booking " + bookingId + " is cancelled and cannot be paid");
        }
        if (findByBooking(bookingId).isPresent()) {
            throw new ValidationException("Booking " + bookingId + " is already paid");
        }
        Payment saved = payments.save(new Payment(bookingId, b.getTotal(), method));
        audit.log("PAYMENT", String.format("booking=%d amount=%.2f method=%s", bookingId, saved.getAmount(), method));
        return saved;
    }

    public Optional<Payment> findByBooking(int bookingId) {
        return payments.findAll().stream().filter(p -> p.getBookingId() == bookingId).findFirst();
    }

    public List<Payment> list() {
        return payments.findAll();
    }

    /** Call after the booking is cancelled. Returns the refund (0 if unpaid, already refunded or too late). */
    public synchronized double refund(int bookingId) {
        Optional<Payment> found = findByBooking(bookingId);
        if (!found.isPresent() || found.get().getStatus() == PaymentStatus.REFUNDED) {
            return 0;
        }
        Payment p = found.get();
        LocalDateTime departure = tripService.get(bookingService.getBooking(bookingId).getTripId()).getDeparture();
        double refund = p.getAmount() * RefundPolicy.percent(Duration.between(LocalDateTime.now(), departure).toHours());
        p.markRefunded(refund);
        payments.update(p);
        audit.log("REFUND", String.format("booking=%d refund=%.2f of %.2f", bookingId, refund, p.getAmount()));
        return refund;
    }
}
