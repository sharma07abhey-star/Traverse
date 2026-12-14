package ticketing.service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import ticketing.concurrent.BaggageProcessor;
import ticketing.exception.NotFoundException;
import ticketing.exception.SeatUnavailableException;
import ticketing.exception.TicketingException;
import ticketing.exception.ValidationException;
import ticketing.model.Baggage;
import ticketing.model.BaggageStatus;
import ticketing.model.Booking;
import ticketing.model.BookingStatus;
import ticketing.model.PriceBreakup;
import ticketing.model.Passenger;
import ticketing.model.Trip;
import ticketing.model.TravelClass;
import ticketing.model.WaitlistEntry;
import ticketing.repository.BookingRepository;
import ticketing.repository.Repository;

/**
 * Core workflow: reserve a seat AND register baggage in one step.
 *
 * Double-booking protection (3 layers):
 *   1. a per-trip lock object -> the "is the seat free? then book it" sequence is atomic per trip
 *   2. the repository itself re-checks inside its own synchronized / transactional method
 *   3. (JDBC) a UNIQUE index on (trip_id, seat_no) for CONFIRMED bookings
 */
public class BookingService {
    private final Repository<Passenger> passengers;
    private final Repository<Trip> trips;
    private final BookingRepository bookings;
    private final BaggageProcessor baggageProcessor;
    private final PricingEngine pricing;
    private final AuditLog audit;
    private final Map<Integer, Object> tripLocks = new ConcurrentHashMap<>();
    /** Waiting passengers per trip, oldest first. Always accessed while holding that trip's lock. */
    private final Map<Integer, List<WaitlistEntry>> waitlists = new ConcurrentHashMap<>();

    public BookingService(Repository<Passenger> passengers, Repository<Trip> trips,
                          BookingRepository bookings, BaggageProcessor baggageProcessor,
                          PricingEngine pricing, AuditLog audit) {
        this.passengers = passengers;
        this.trips = trips;
        this.bookings = bookings;
        this.baggageProcessor = baggageProcessor;
        this.pricing = pricing;
        this.audit = audit;
    }

    private Object lockFor(int tripId) {
        return tripLocks.computeIfAbsent(tripId, k -> new Object());
    }

    /** Full price breakup without saving anything. The seat decides the class (see SeatMap). */
    public PriceBreakup quote(int tripId, int seatNo, List<Double> weights, String promoCode) {
        Trip trip = trips.findById(tripId).orElseThrow(() -> new NotFoundException("No trip with id " + tripId));
        checkSeat(trip, seatNo);
        TravelClass cls = SeatMap.classOf(seatNo, trip.getTotalSeats());
        BaggageFeeCalculator.validate(cls, weights);
        return pricing.price(trip, seatNo, activeSeats(tripId), pricing.discountRate(promoCode),
                BaggageFeeCalculator.totalFee(cls, weights));
    }

    private void checkSeat(Trip trip, int seatNo) {
        if (seatNo < 1 || seatNo > trip.getTotalSeats()) {
            throw new ValidationException("Seat must be between 1 and " + trip.getTotalSeats());
        }
    }

    private int activeSeats(int tripId) {
        return (int) bookings.findAll().stream().filter(b -> b.getTripId() == tripId && b.isActive()).count();
    }

    public Booking bookSeat(int passengerId, int tripId, int seatNo, List<Double> bagWeights) {
        return bookSeat(passengerId, tripId, seatNo, bagWeights, null);
    }

    public Booking bookSeat(int passengerId, int tripId, int seatNo, List<Double> bagWeights, String promoCode) {
        passengers.findById(passengerId)
                .orElseThrow(() -> new NotFoundException("No passenger with id " + passengerId));
        Trip trip = trips.findById(tripId).orElseThrow(() -> new NotFoundException("No trip with id " + tripId));
        if (trip.getDeparture().isBefore(LocalDateTime.now())) {
            throw new ValidationException("Flight " + trip.getFlightNo() + " has already departed");
        }
        checkSeat(trip, seatNo);
        TravelClass cls = SeatMap.classOf(seatNo, trip.getTotalSeats());
        BaggageFeeCalculator.validate(cls, bagWeights);
        double discountRate = pricing.discountRate(promoCode);

        List<Baggage> bags = new ArrayList<>();
        for (double w : bagWeights) {
            bags.add(new Baggage(w, BaggageFeeCalculator.feeFor(cls, w)));
        }
        double bagFee = bags.stream().mapToDouble(Baggage::getFee).sum();

        Booking saved;
        synchronized (lockFor(tripId)) {                       // critical section: check-then-act
            if (bookings.isSeatTaken(tripId, seatNo)) {
                throw new SeatUnavailableException("Seat " + seatNo + " on " + trip.getFlightNo()
                        + " is already booked");
            }
            PriceBreakup price = pricing.price(trip, seatNo, activeSeats(tripId), discountRate, bagFee);
            saved = bookings.saveWithBaggage(new Booking(passengerId, tripId, seatNo, cls, price), bags);
        }
        // Producer side of the baggage queue. Done OUTSIDE the lock because submit() may block.
        for (Baggage b : bags) {
            baggageProcessor.submit(b);
        }
        audit.log("BOOKING", String.format("booking=%d passenger=%d trip=%d seat=%d total=%.2f",
                saved.getId(), passengerId, tripId, seatNo, saved.getTotal()));
        return saved;
    }

    /** Cancels the booking; if a passenger of the same class is waiting, the freed seat goes to them. */
    public Optional<Booking> cancelBooking(int bookingId) {
        Booking b = getBooking(bookingId);
        synchronized (lockFor(b.getTripId())) {
            if (b.getStatus() == BookingStatus.CHECKED_IN) {
                throw new ValidationException("Booking " + bookingId + " is checked in and cannot be cancelled");
            }
            if (!bookings.cancelBooking(bookingId)) {
                throw new ValidationException("Booking " + bookingId + " cannot be cancelled (already cancelled or checked in)");
            }
        }
        audit.log("CANCELLATION", "booking=" + bookingId + " seat=" + b.getSeatNo() + " trip=" + b.getTripId());
        return promoteFromWaitlist(b.getTripId(), b.getSeatNo());
    }

    // ------------------------------------------------------------------ modify booking

    /** Everything a modification needs, computed once for the preview and again (under the locks) for the save. */
    private static final class Change {
        Booking changed;
        List<Baggage> bags;
        double delta;
        PriceBreakup price;
        Trip oldTrip;
        Trip newTrip;
    }

    /** New price if the booking moved to this trip and seat (nothing is saved). */
    public PriceBreakup quoteChange(int bookingId, int newTripId, int newSeat) {
        return prepare(getBooking(bookingId), newTripId, newSeat).price;
    }

    public Booking changeSeat(int bookingId, int newSeat) {
        return modify(bookingId, getBooking(bookingId).getTripId(), newSeat);
    }

    public Booking changeFlight(int bookingId, int newTripId, int newSeat) {
        return modify(bookingId, newTripId, newSeat);
    }

    private Change prepare(Booking old, int newTripId, int newSeat) {
        if (old.getStatus() != BookingStatus.CONFIRMED) {
            throw new ValidationException("Booking " + old.getId() + " is " + old.getStatus() + " and cannot be modified");
        }
        Change ch = new Change();
        ch.oldTrip = trips.findById(old.getTripId()).orElseThrow(() -> new NotFoundException("No trip " + old.getTripId()));
        ch.newTrip = trips.findById(newTripId).orElseThrow(() -> new NotFoundException("No trip with id " + newTripId));
        if (ch.oldTrip.getDeparture().isBefore(LocalDateTime.now())
                || ch.newTrip.getDeparture().isBefore(LocalDateTime.now())) {
            throw new ValidationException("Departed flights cannot be modified or booked");
        }
        checkSeat(ch.newTrip, newSeat);
        if (newTripId == old.getTripId() && newSeat == old.getSeatNo()) {
            throw new ValidationException("The booking already has that seat");
        }
        TravelClass cls = SeatMap.classOf(newSeat, ch.newTrip.getTotalSeats());
        List<Baggage> live = bookings.findBaggageByBooking(old.getId()).stream()
                .filter(g -> g.getStatus() != BaggageStatus.CANCELLED).collect(Collectors.toList());
        List<Double> normalWeights = live.stream().filter(g -> !g.isPrepaid())
                .map(Baggage::getWeightKg).collect(Collectors.toList());
        BaggageFeeCalculator.validate(cls, normalWeights);        // the new class may allow fewer bags
        ch.bags = live.stream()                                    // prepaid bags keep their fee, the others follow the new class
                .map(g -> g.isPrepaid() ? g : g.withFee(BaggageFeeCalculator.feeFor(cls, g.getWeightKg())))
                .collect(Collectors.toList());
        double bagFee = ch.bags.stream().mapToDouble(Baggage::getFee).sum();
        PriceBreakup before = PriceBreakup.fromBooking(old);       // keep the promo the passenger already used
        double rate = before.getClassFare() == 0 ? 0 : old.getDiscount() / before.getClassFare();
        int booked = activeSeats(newTripId) - (newTripId == old.getTripId() ? 1 : 0);
        ch.price = pricing.price(ch.newTrip, newSeat, booked, rate, bagFee);
        ch.delta = ch.price.getTotal() - old.getTotal();
        ch.changed = new Booking(old.getId(), old.getPassengerId(), newTripId, newSeat, cls, ch.price,
                old.getStatus(), old.getBookedAt());
        return ch;
    }

    private Booking modify(int bookingId, int newTripId, int newSeat) {
        Booking old = getBooking(bookingId);
        Change ch;
        int low = Math.min(old.getTripId(), newTripId);
        int high = Math.max(old.getTripId(), newTripId);
        synchronized (lockFor(low)) {                  // locks always taken in id order => no deadlock between two moves
            synchronized (lockFor(high)) {             // (same trip: the monitor is simply re-entered)
                ch = prepare(getBooking(bookingId), newTripId, newSeat);
                if (bookings.isSeatTaken(newTripId, newSeat)) {
                    throw new SeatUnavailableException("Seat " + newSeat + " on " + ch.newTrip.getFlightNo()
                            + " is already booked");
                }
                bookings.modifyBooking(ch.changed, ch.bags, ch.delta);   // one transaction: booking + bags + payment
            }
        }
        audit.log("MODIFY", String.format("booking=%d trip %d seat %d -> trip %d seat %d, fare difference %.2f",
                bookingId, old.getTripId(), old.getSeatNo(), newTripId, newSeat, ch.delta));
        promoteFromWaitlist(old.getTripId(), old.getSeatNo());           // the seat just left is free again
        return ch.changed;
    }

    /** Joins the waitlist of a trip. Only allowed when the chosen class has no free seat. Returns the position. */
    public int joinWaitlist(int passengerId, int tripId, TravelClass cls, List<Double> bagWeights) {
        passengers.findById(passengerId)
                .orElseThrow(() -> new NotFoundException("No passenger with id " + passengerId));
        Trip trip = trips.findById(tripId).orElseThrow(() -> new NotFoundException("No trip with id " + tripId));
        if (trip.getDeparture().isBefore(LocalDateTime.now())) {
            throw new ValidationException("Flight " + trip.getFlightNo() + " has already departed");
        }
        BaggageFeeCalculator.validate(cls, bagWeights);
        synchronized (lockFor(tripId)) {
            boolean seatFree = availableSeats(tripId).stream()
                    .anyMatch(seat -> SeatMap.classOf(seat, trip.getTotalSeats()) == cls);
            if (seatFree) {
                throw new ValidationException(cls + " seats are still free on " + trip.getFlightNo() + " - book directly");
            }
            List<WaitlistEntry> queue = waitlists.computeIfAbsent(tripId, k -> new ArrayList<>());
            boolean already = queue.stream().anyMatch(e -> e.getPassengerId() == passengerId && e.getTravelClass() == cls);
            if (already) {
                throw new ValidationException("Passenger " + passengerId + " is already waiting for " + cls);
            }
            queue.add(new WaitlistEntry(passengerId, cls, bagWeights));
            return (int) queue.stream().filter(e -> e.getTravelClass() == cls).count();
        }
    }

    private Optional<Booking> promoteFromWaitlist(int tripId, int seatNo) {
        Optional<Trip> trip = trips.findById(tripId);
        if (!trip.isPresent()) {
            return Optional.empty();
        }
        TravelClass zone = SeatMap.classOf(seatNo, trip.get().getTotalSeats());
        WaitlistEntry next;
        synchronized (lockFor(tripId)) {
            List<WaitlistEntry> queue = waitlists.get(tripId);
            next = queue == null ? null
                    : queue.stream().filter(e -> e.getTravelClass() == zone).findFirst().orElse(null);
            if (next == null) {
                return Optional.empty();
            }
            queue.remove(next);
        }
        try {
            Booking promoted = bookSeat(next.getPassengerId(), tripId, seatNo, next.getBagWeights());
            audit.log("WAITLIST_PROMOTION", "booking=" + promoted.getId() + " passenger=" + next.getPassengerId()
                    + " seat=" + seatNo);
            return Optional.of(promoted);
        } catch (SeatUnavailableException e) {          // someone booked it first: keep their place in the queue
            synchronized (lockFor(tripId)) {
                waitlists.get(tripId).add(0, next);
            }
            return Optional.empty();
        } catch (TicketingException e) {                // passenger/flight no longer valid: drop the entry
            return Optional.empty();
        }
    }

    public Booking getBooking(int id) {
        return bookings.findById(id).orElseThrow(() -> new NotFoundException("No booking with id " + id));
    }

    public List<Booking> listBookings() {
        return bookings.findAll();
    }

    public List<Booking> bookingsOfPassenger(int passengerId) {
        return bookings.findAll().stream()
                .filter(b -> b.getPassengerId() == passengerId)
                .collect(Collectors.toList());
    }

    public List<Baggage> baggageOf(int bookingId) {
        return bookings.findBaggageByBooking(bookingId);
    }

    public List<Baggage> allBaggage() {
        return bookings.findAllBaggage();
    }

    public List<Integer> availableSeats(int tripId) {
        Trip trip = trips.findById(tripId).orElseThrow(() -> new NotFoundException("No trip with id " + tripId));
        List<Integer> taken = bookings.findAll().stream()
                .filter(b -> b.getTripId() == tripId && b.isActive())
                .map(Booking::getSeatNo)
                .collect(Collectors.toList());
        return IntStream.rangeClosed(1, trip.getTotalSeats())
                .filter(s -> !taken.contains(s))
                .boxed()
                .collect(Collectors.toList());
    }
}
