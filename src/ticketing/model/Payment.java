package ticketing.model;

import java.time.LocalDateTime;

/** One payment per booking. Only the method is stored, never card details. */
public class Payment implements Identifiable {
    private int id;
    private final int bookingId;
    private double amount;
    private final PaymentMethod method;
    private PaymentStatus status;
    private double refundAmount;
    private final LocalDateTime paidAt;

    public Payment(int bookingId, double amount, PaymentMethod method) {
        this(0, bookingId, amount, method, PaymentStatus.PAID, 0, LocalDateTime.now());
    }

    public Payment(int id, int bookingId, double amount, PaymentMethod method,
                   PaymentStatus status, double refundAmount, LocalDateTime paidAt) {
        this.id = id;
        this.bookingId = bookingId;
        this.amount = amount;
        this.method = method;
        this.status = status;
        this.refundAmount = refundAmount;
        this.paidAt = paidAt;
    }

    @Override
    public int getId() {
        return id;
    }

    @Override
    public void setId(int id) {
        this.id = id;
    }

    public int getBookingId() {
        return bookingId;
    }

    public double getAmount() {
        return amount;
    }

    public PaymentMethod getMethod() {
        return method;
    }

    public PaymentStatus getStatus() {
        return status;
    }

    public double getRefundAmount() {
        return refundAmount;
    }

    public LocalDateTime getPaidAt() {
        return paidAt;
    }

    /** Adds (or, if negative, removes) money after a modification such as a fare difference or an extra bag. */
    public void addCharge(double delta) {
        this.amount += delta;
    }

    public void markRefunded(double refund) {
        this.status = PaymentStatus.REFUNDED;
        this.refundAmount = refund;
    }

    @Override
    public String toString() {
        return String.format("Payment #%d booking:%d Rs %.2f via %s  %s%s", id, bookingId, amount, method, status,
                status == PaymentStatus.REFUNDED ? String.format(" (refunded Rs %.2f)", refundAmount) : "");
    }
}
