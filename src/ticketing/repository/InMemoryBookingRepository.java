package ticketing.repository;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import ticketing.exception.PersistenceException;
import ticketing.exception.SeatUnavailableException;
import ticketing.model.Baggage;
import ticketing.model.BaggageStatus;
import ticketing.model.Booking;
import ticketing.model.BookingStatus;
import ticketing.model.Payment;
import ticketing.exception.ValidationException;
import ticketing.util.TagGenerator;

public class InMemoryBookingRepository extends InMemoryRepository<Booking> implements BookingRepository {
    private final Map<Integer, Baggage> bags = new ConcurrentHashMap<>();
    private final AtomicInteger bagSequence = new AtomicInteger();
    private final Repository<Payment> payments;

    /** The payment repository is needed so a modification can adjust the payment together with the booking. */
    public InMemoryBookingRepository(Repository<Payment> payments) {
        this.payments = payments;
    }

    /** synchronized => the "check seat, then insert" sequence cannot be interleaved by other threads. */
    @Override
    public synchronized Booking saveWithBaggage(Booking booking, List<Baggage> baggage) {
        if (isSeatTaken(booking.getTripId(), booking.getSeatNo())) {
            throw new SeatUnavailableException("Seat " + booking.getSeatNo() + " is already booked");
        }
        List<Integer> addedBagIds = new ArrayList<>();
        try {
            save(booking);
            int n = 1;
            for (Baggage b : baggage) {
                b.setBookingId(booking.getId());
                b.setTagNo(TagGenerator.tag(booking.getId(), n++));
                b.setId(bagSequence.incrementAndGet());
                bags.put(b.getId(), b);
                addedBagIds.add(b.getId());
            }
            return booking;
        } catch (RuntimeException e) {          // "rollback"
            store.remove(booking.getId());
            addedBagIds.forEach(bags::remove);
            throw new PersistenceException("Booking failed and was rolled back", e);
        }
    }

    @Override
    public boolean isSeatTaken(int tripId, int seatNo) {
        return store.values().stream().anyMatch(b ->
                b.getTripId() == tripId && b.getSeatNo() == seatNo && b.isActive());
    }

    @Override
    public synchronized boolean cancelBooking(int bookingId) {
        Booking b = store.get(bookingId);
        if (b == null || b.getStatus() != BookingStatus.CONFIRMED) {
            return false;
        }
        b.setStatus(BookingStatus.CANCELLED);
        bags.values().stream()
                .filter(g -> g.getBookingId() == bookingId)
                .forEach(g -> g.setStatus(BaggageStatus.CANCELLED));
        return true;
    }

    @Override
    public List<Baggage> findBaggageByBooking(int bookingId) {
        return bags.values().stream()
                .filter(g -> g.getBookingId() == bookingId)
                .sorted(Comparator.comparingInt(Baggage::getId))
                .collect(Collectors.toList());
    }

    @Override
    public List<Baggage> findAllBaggage() {
        return bags.values().stream()
                .sorted(Comparator.comparingInt(Baggage::getId))
                .collect(Collectors.toList());
    }

    @Override
    public synchronized boolean markLoaded(int baggageId) {
        Baggage g = bags.get(baggageId);
        if (g == null || g.getStatus() != BaggageStatus.CHECKED_IN) {
            return false;
        }
        g.setStatus(BaggageStatus.LOADED);
        return true;
    }

    @Override
    public synchronized boolean markCheckedIn(int bookingId) {
        Booking b = store.get(bookingId);
        if (b == null || b.getStatus() != BookingStatus.CONFIRMED) {
            return false;
        }
        b.setStatus(BookingStatus.CHECKED_IN);
        return true;
    }

    @Override
    public synchronized boolean updateBaggageStatus(int baggageId, BaggageStatus from, BaggageStatus to) {
        Baggage g = bags.get(baggageId);
        if (g == null || g.getStatus() != from) {
            return false;
        }
        g.setStatus(to);
        return true;
    }

    @Override
    public synchronized Baggage addBaggage(int bookingId, Baggage bag) {
        Booking b = store.get(bookingId);
        if (b == null || !b.isActive()) {
            throw new ValidationException("Booking " + bookingId + " is not active");
        }
        bag.setBookingId(bookingId);
        bag.setTagNo(TagGenerator.tag(bookingId, findBaggageByBooking(bookingId).size() + 1));
        bag.setId(bagSequence.incrementAndGet());
        bags.put(bag.getId(), bag);
        b.addBaggageFee(bag.getFee());
        adjustPayment(bookingId, bag.getFee());
        return bag;
    }

    @Override
    public synchronized Booking modifyBooking(Booking changed, List<Baggage> bagsWithNewFees, double paymentDelta) {
        Booking current = store.get(changed.getId());
        if (current == null || current.getStatus() != BookingStatus.CONFIRMED) {
            throw new ValidationException("Booking " + changed.getId() + " can no longer be modified");
        }
        boolean moved = changed.getTripId() != current.getTripId() || changed.getSeatNo() != current.getSeatNo();
        if (moved && isSeatTaken(changed.getTripId(), changed.getSeatNo())) {
            throw new SeatUnavailableException("Seat " + changed.getSeatNo() + " is already booked");
        }
        store.put(changed.getId(), changed);               // nothing above can fail after this point,
        bagsWithNewFees.forEach(g -> bags.put(g.getId(), g)); // so check-then-apply gives the same all-or-nothing result
        adjustPayment(changed.getId(), paymentDelta);
        return changed;
    }

    private void adjustPayment(int bookingId, double delta) {
        payments.findAll().stream().filter(p -> p.getBookingId() == bookingId).findFirst().ifPresent(p -> {
            p.addCharge(delta);
            payments.update(p);
        });
    }
}
