package ticketing.service;

import java.time.Duration;
import java.time.LocalDateTime;

import ticketing.exception.ValidationException;
import ticketing.io.TicketExporter;
import ticketing.model.Booking;
import ticketing.model.BookingStatus;
import ticketing.model.Trip;
import ticketing.repository.BookingRepository;

/** Online check-in: opens 24 h and closes 1 h before departure; needs a paid booking; writes the boarding pass. */
public class CheckInService {
    public static final long OPENS_HOURS_BEFORE = 24;
    public static final long CLOSES_HOURS_BEFORE = 1;

    private final BookingRepository bookings;
    private final BookingService bookingService;
    private final TripService tripService;
    private final PassengerService passengerService;
    private final PaymentService paymentService;
    private final AuditLog audit;

    public CheckInService(BookingRepository bookings, BookingService bookingService, TripService tripService,
                          PassengerService passengerService, PaymentService paymentService, AuditLog audit) {
        this.bookings = bookings;
        this.bookingService = bookingService;
        this.tripService = tripService;
        this.passengerService = passengerService;
        this.paymentService = paymentService;
        this.audit = audit;
    }

    /** Checks the passenger in and returns the path of boarding_<bookingId>.txt. */
    public String checkIn(int bookingId, String directory) {
        Booking b = bookingService.getBooking(bookingId);
        if (b.getStatus() == BookingStatus.CHECKED_IN) {
            throw new ValidationException("Booking " + bookingId + " is already checked in");
        }
        if (b.getStatus() != BookingStatus.CONFIRMED) {
            throw new ValidationException("Booking " + bookingId + " is " + b.getStatus());
        }
        Trip t = tripService.get(b.getTripId());
        long minutesLeft = Duration.between(LocalDateTime.now(), t.getDeparture()).toMinutes();
        if (minutesLeft > OPENS_HOURS_BEFORE * 60) {
            throw new ValidationException("Check-in opens " + OPENS_HOURS_BEFORE + " h before departure, at "
                    + t.getDeparture().minusHours(OPENS_HOURS_BEFORE).format(Trip.DISPLAY));
        }
        if (minutesLeft < CLOSES_HOURS_BEFORE * 60) {
            throw new ValidationException("Check-in closed " + CLOSES_HOURS_BEFORE + " h before departure");
        }
        if (!paymentService.findByBooking(bookingId).isPresent()) {
            throw new ValidationException("Pay for booking " + bookingId + " before checking in");
        }
        if (!bookings.markCheckedIn(bookingId)) {
            throw new ValidationException("Booking " + bookingId + " was cancelled or checked in meanwhile");
        }
        Booking now = bookingService.getBooking(bookingId);
        String file = TicketExporter.exportBoardingPass(now, passengerService.get(b.getPassengerId()), t,
                gateOf(t), boardingCode(now, t), directory);
        audit.log("CHECK_IN", "booking=" + bookingId + " seat=" + b.getSeatNo() + " gate=" + gateOf(t));
        return file;
    }

    public static String gateOf(Trip t) {
        return "G" + (t.getId() % 12 + 1);
    }

    public static String boardingCode(Booking b, Trip t) {
        int mix = (b.getId() * 31 + t.getId() * 17 + b.getSeatNo() * 7919) & 0xFFFF;
        return String.format("%s-%02d-%04X", t.getFlightNo(), b.getSeatNo(), mix);
    }
}
