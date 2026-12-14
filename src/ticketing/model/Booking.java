package ticketing.model;

import java.time.LocalDateTime;

public class Booking implements Identifiable {
    private int id;
    private int passengerId;
    private int tripId;
    private int seatNo;
    private TravelClass travelClass;
    private double fare;
    private double baggageFee;
    private double seatFee;
    private double tax;
    private double discount;
    private BookingStatus status;
    private LocalDateTime bookedAt;

    public Booking(int passengerId, int tripId, int seatNo, TravelClass travelClass, PriceBreakup price) {
        this(0, passengerId, tripId, seatNo, travelClass, price, BookingStatus.CONFIRMED, LocalDateTime.now());
    }

    public Booking(int id, int passengerId, int tripId, int seatNo, TravelClass travelClass, PriceBreakup price,
                   BookingStatus status, LocalDateTime bookedAt) {
        this(id, passengerId, tripId, seatNo, travelClass, price.getNetFare(), price.getBaggageFee(),
                price.getSeatFee(), price.getTax(), price.getDiscount(), status, bookedAt);
    }

    public Booking(int id, int passengerId, int tripId, int seatNo, TravelClass travelClass,
                   double fare, double baggageFee, double seatFee, double tax, double discount,
                   BookingStatus status, LocalDateTime bookedAt) {
        this.id = id;
        this.passengerId = passengerId;
        this.tripId = tripId;
        this.seatNo = seatNo;
        this.travelClass = travelClass;
        this.fare = fare;
        this.baggageFee = baggageFee;
        this.seatFee = seatFee;
        this.tax = tax;
        this.discount = discount;
        this.status = status;
        this.bookedAt = bookedAt;
    }

    @Override
    public int getId() {
        return id;
    }

    @Override
    public void setId(int id) {
        this.id = id;
    }

    public int getPassengerId() {
        return passengerId;
    }

    public int getTripId() {
        return tripId;
    }

    public int getSeatNo() {
        return seatNo;
    }

    public TravelClass getTravelClass() {
        return travelClass;
    }

    public double getFare() {
        return fare;
    }

    public double getBaggageFee() {
        return baggageFee;
    }

    /** Extra baggage bought after the booking (prepaid bag). */
    public void addBaggageFee(double extra) {
        this.baggageFee += extra;
    }

    public double getSeatFee() {
        return seatFee;
    }

    public double getTax() {
        return tax;
    }

    public double getDiscount() {
        return discount;
    }

    public BookingStatus getStatus() {
        return status;
    }

    public void setStatus(BookingStatus status) {
        this.status = status;
    }

    public LocalDateTime getBookedAt() {
        return bookedAt;
    }

    public double getTotal() {
        return fare + baggageFee;
    }

    /** Holds a seat: CONFIRMED or CHECKED_IN. */
    public boolean isActive() {
        return status == BookingStatus.CONFIRMED || status == BookingStatus.CHECKED_IN;
    }

    @Override
    public String toString() {
        return String.format("#%-3d passenger:%-3d trip:%-3d seat:%-4d %-9s fare: %9.2f  bag fee: %8.2f  total: %9.2f  %s",
                id, passengerId, tripId, seatNo, travelClass, fare, baggageFee, getTotal(), status);
    }
}
