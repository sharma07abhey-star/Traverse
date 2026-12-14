package ticketing.jdbc;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import ticketing.exception.PersistenceException;
import ticketing.exception.SeatUnavailableException;
import ticketing.exception.ValidationException;
import ticketing.model.Baggage;
import ticketing.model.BaggageStatus;
import ticketing.model.Booking;
import ticketing.model.BookingStatus;
import ticketing.model.SpecialItem;
import ticketing.model.TravelClass;
import ticketing.repository.BookingRepository;
import ticketing.util.TagGenerator;

/**
 * Booking + baggage persistence. The important methods (saveWithBaggage, cancelBooking) run as
 * JDBC transactions: setAutoCommit(false) ... commit(), or rollback() on any failure.
 */
public class JdbcBookingRepository implements BookingRepository {
    private static final String BOOKING_COLUMNS =
            "id, passenger_id, trip_id, seat_no, travel_class, fare, baggage_fee, seat_fee, tax, discount,"
                    + " status, checked_in, booked_at";
    private static final String BAGGAGE_COLUMNS = "id, booking_id, tag_no, weight_kg, fee, status, prepaid, special_item";

    private final DbConnection db;

    public JdbcBookingRepository(DbConnection db) {
        this.db = db;
    }

    // ---------------------------------------------------------------- transactional operations

    @Override
    public Booking saveWithBaggage(Booking booking, List<Baggage> baggage) {
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open()) {
                c.setAutoCommit(false);                     // begin transaction
                try {
                    insertBooking(c, booking);
                    int n = 1;
                    for (Baggage b : baggage) {
                        b.setBookingId(booking.getId());
                        b.setTagNo(TagGenerator.tag(booking.getId(), n++));
                        insertBaggage(c, b);
                    }
                    c.commit();                             // both booking and baggage saved
                    return booking;
                } catch (SQLException e) {
                    c.rollback();                           // nothing saved
                    // MySQL error 1062 = "Duplicate entry" for the unique (trip, seat) key
                    if (e.getErrorCode() == 1062 || "23000".equals(e.getSQLState())
                            && e.getMessage() != null && e.getMessage().contains("Duplicate")) {
                        throw new SeatUnavailableException("Seat " + booking.getSeatNo() + " is already booked");
                    }
                    throw new PersistenceException("Booking rolled back: " + e.getMessage(), e);
                }
            } catch (SQLException e) {
                throw new PersistenceException("Database error: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public boolean cancelBooking(int bookingId) {
        String cancelBooking = "UPDATE booking SET status = 'CANCELLED' WHERE id = ? AND status = 'CONFIRMED' AND checked_in = 0";
        String cancelBags = "UPDATE baggage SET status = 'CANCELLED' WHERE booking_id = ?";
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open()) {
                c.setAutoCommit(false);
                try (PreparedStatement p1 = c.prepareStatement(cancelBooking);
                     PreparedStatement p2 = c.prepareStatement(cancelBags)) {
                    p1.setInt(1, bookingId);
                    if (p1.executeUpdate() == 0) {
                        c.rollback();
                        return false;
                    }
                    p2.setInt(1, bookingId);
                    p2.executeUpdate();
                    c.commit();
                    return true;
                } catch (SQLException e) {
                    c.rollback();
                    throw new PersistenceException("Cancel rolled back: " + e.getMessage(), e);
                }
            } catch (SQLException e) {
                throw new PersistenceException("Database error: " + e.getMessage(), e);
            }
        }
    }

    private void insertBooking(Connection c, Booking b) throws SQLException {
        String sql = "INSERT INTO booking(passenger_id, trip_id, seat_no, travel_class, fare, baggage_fee,"
                + " seat_fee, tax, discount, status, booked_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setInt(1, b.getPassengerId());
            ps.setInt(2, b.getTripId());
            ps.setInt(3, b.getSeatNo());
            ps.setString(4, b.getTravelClass().name());
            ps.setDouble(5, b.getFare());
            ps.setDouble(6, b.getBaggageFee());
            ps.setDouble(7, b.getSeatFee());
            ps.setDouble(8, b.getTax());
            ps.setDouble(9, b.getDiscount());
            ps.setString(10, dbStatus(b));
            ps.setTimestamp(11, Timestamp.valueOf(b.getBookedAt()));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    b.setId(keys.getInt(1));
                }
            }
        }
    }

    private void insertBaggage(Connection c, Baggage g) throws SQLException {
        String sql = "INSERT INTO baggage(booking_id, tag_no, weight_kg, fee, status, prepaid, special_item)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setInt(1, g.getBookingId());
            ps.setString(2, g.getTagNo());
            ps.setDouble(3, g.getWeightKg());
            ps.setDouble(4, g.getFee());
            ps.setString(5, g.getStatus().name());
            ps.setBoolean(6, g.isPrepaid());
            ps.setString(7, g.getSpecialItem().name());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (keys.next()) {
                    g.setId(keys.getInt(1));
                }
            }
        }
    }

    // ---------------------------------------------------------------- simple CRUD

    /** Bookings are only created through saveWithBaggage, so plain save() delegates with no baggage. */
    @Override
    public Booking save(Booking booking) {
        return saveWithBaggage(booking, new ArrayList<>());
    }

    @Override
    public Optional<Booking> findById(int id) {
        String sql = "SELECT " + BOOKING_COLUMNS + " FROM booking WHERE id = ?";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(mapBooking(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new PersistenceException("Could not read booking: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Booking> findAll() {
        String sql = "SELECT " + BOOKING_COLUMNS + " FROM booking ORDER BY id";
        List<Booking> list = new ArrayList<>();
        try (Connection c = db.open();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                list.add(mapBooking(rs));
            }
            return list;
        } catch (SQLException e) {
            throw new PersistenceException("Could not list bookings: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean update(Booking b) {
        String sql = "UPDATE booking SET fare = ?, baggage_fee = ?, status = ?, checked_in = ? WHERE id = ?";
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setDouble(1, b.getFare());
                ps.setDouble(2, b.getBaggageFee());
                ps.setString(3, dbStatus(b));
                ps.setBoolean(4, b.getStatus() == BookingStatus.CHECKED_IN);
                ps.setInt(5, b.getId());
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new PersistenceException("Could not update booking: " + e.getMessage(), e);
            }
        }
    }

    /** Bookings are cancelled, never physically deleted (they are needed for revenue history). */
    @Override
    public boolean delete(int id) {
        return cancelBooking(id);
    }

    @Override
    public boolean isSeatTaken(int tripId, int seatNo) {
        String sql = "SELECT COUNT(*) FROM booking WHERE trip_id = ? AND seat_no = ? AND status = 'CONFIRMED'";
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, tripId);
            ps.setInt(2, seatNo);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) > 0;
            }
        } catch (SQLException e) {
            throw new PersistenceException("Could not check seat: " + e.getMessage(), e);
        }
    }

    // ---------------------------------------------------------------- baggage

    @Override
    public List<Baggage> findBaggageByBooking(int bookingId) {
        String sql = "SELECT " + BAGGAGE_COLUMNS + " FROM baggage WHERE booking_id = ? ORDER BY id";
        List<Baggage> list = new ArrayList<>();
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setInt(1, bookingId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapBaggage(rs));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new PersistenceException("Could not read baggage: " + e.getMessage(), e);
        }
    }

    @Override
    public List<Baggage> findAllBaggage() {
        String sql = "SELECT " + BAGGAGE_COLUMNS + " FROM baggage ORDER BY id";
        List<Baggage> list = new ArrayList<>();
        try (Connection c = db.open();
             Statement st = c.createStatement();
             ResultSet rs = st.executeQuery(sql)) {
            while (rs.next()) {
                list.add(mapBaggage(rs));
            }
            return list;
        } catch (SQLException e) {
            throw new PersistenceException("Could not list baggage: " + e.getMessage(), e);
        }
    }

    @Override
    public boolean markLoaded(int baggageId) {
        String sql = "UPDATE baggage SET status = 'LOADED' WHERE id = ? AND status = 'CHECKED_IN'";
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
                ps.setInt(1, baggageId);
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new PersistenceException("Could not update baggage: " + e.getMessage(), e);
            }
        }
    }

    // ---------------------------------------------------------------- check-in, baggage lifecycle, modification

    /**
     * The table keeps status CONFIRMED for a checked-in booking and sets checked_in = 1, so the UNIQUE
     * (trip, seat, active_key) index keeps protecting the seat without changing the generated column.
     */
    private static String dbStatus(Booking b) {
        return b.getStatus() == BookingStatus.CHECKED_IN ? "CONFIRMED" : b.getStatus().name();
    }

    @Override
    public boolean markCheckedIn(int bookingId) {
        return executeWrite("UPDATE booking SET checked_in = 1 WHERE id = ? AND status = 'CONFIRMED' AND checked_in = 0",
                bookingId);
    }

    @Override
    public boolean updateBaggageStatus(int baggageId, BaggageStatus from, BaggageStatus to) {
        return executeWrite("UPDATE baggage SET status = ? WHERE id = ? AND status = ?",
                to.name(), baggageId, from.name());
    }

    @Override
    public Baggage addBaggage(int bookingId, Baggage bag) {
        String raiseFee = "UPDATE booking SET baggage_fee = baggage_fee + ? WHERE id = ? AND status = 'CONFIRMED'";
        String raisePayment = "UPDATE payment SET amount = amount + ? WHERE booking_id = ? AND status = 'PAID'";
        String count = "SELECT COUNT(*) FROM baggage WHERE booking_id = ?";
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open()) {
                c.setAutoCommit(false);
                try (PreparedStatement p1 = c.prepareStatement(raiseFee);
                     PreparedStatement p2 = c.prepareStatement(raisePayment);
                     PreparedStatement p3 = c.prepareStatement(count)) {
                    p1.setDouble(1, bag.getFee());
                    p1.setInt(2, bookingId);
                    if (p1.executeUpdate() == 0) {
                        throw new ValidationException("Booking " + bookingId + " is not active");
                    }
                    p2.setDouble(1, bag.getFee());
                    p2.setInt(2, bookingId);
                    p2.executeUpdate();                       // 0 rows when the booking is still unpaid: fine
                    p3.setInt(1, bookingId);
                    try (ResultSet rs = p3.executeQuery()) {
                        rs.next();
                        bag.setTagNo(TagGenerator.tag(bookingId, rs.getInt(1) + 1));
                    }
                    bag.setBookingId(bookingId);
                    insertBaggage(c, bag);
                    c.commit();
                    return bag;
                } catch (SQLException | RuntimeException e) {
                    c.rollback();
                    if (e instanceof ValidationException) {
                        throw (ValidationException) e;
                    }
                    throw new PersistenceException("Extra bag rolled back: " + e.getMessage(), e);
                }
            } catch (SQLException e) {
                throw new PersistenceException("Database error: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public Booking modifyBooking(Booking changed, List<Baggage> bagsWithNewFees, double paymentDelta) {
        String updateBooking = "UPDATE booking SET trip_id = ?, seat_no = ?, travel_class = ?, fare = ?, baggage_fee = ?,"
                + " seat_fee = ?, tax = ?, discount = ? WHERE id = ? AND status = 'CONFIRMED' AND checked_in = 0";
        String updateBag = "UPDATE baggage SET fee = ? WHERE id = ?";
        String updatePayment = "UPDATE payment SET amount = amount + ? WHERE booking_id = ? AND status = 'PAID'";
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open()) {
                c.setAutoCommit(false);
                try (PreparedStatement pb = c.prepareStatement(updateBooking);
                     PreparedStatement pg = c.prepareStatement(updateBag);
                     PreparedStatement pp = c.prepareStatement(updatePayment)) {
                    pb.setInt(1, changed.getTripId());
                    pb.setInt(2, changed.getSeatNo());
                    pb.setString(3, changed.getTravelClass().name());
                    pb.setDouble(4, changed.getFare());
                    pb.setDouble(5, changed.getBaggageFee());
                    pb.setDouble(6, changed.getSeatFee());
                    pb.setDouble(7, changed.getTax());
                    pb.setDouble(8, changed.getDiscount());
                    pb.setInt(9, changed.getId());
                    if (pb.executeUpdate() == 0) {
                        throw new ValidationException("Booking " + changed.getId() + " can no longer be modified");
                    }
                    for (Baggage g : bagsWithNewFees) {
                        pg.setDouble(1, g.getFee());
                        pg.setInt(2, g.getId());
                        pg.executeUpdate();
                    }
                    pp.setDouble(1, paymentDelta);
                    pp.setInt(2, changed.getId());
                    pp.executeUpdate();
                    c.commit();
                    return changed;
                } catch (SQLException | RuntimeException e) {
                    c.rollback();                              // booking, bags and payment all stay as they were
                    if (e instanceof ValidationException) {
                        throw (ValidationException) e;
                    }
                    if (e instanceof SQLException && (((SQLException) e).getErrorCode() == 1062
                            || "23000".equals(((SQLException) e).getSQLState()))) {
                        throw new SeatUnavailableException("Seat " + changed.getSeatNo() + " is already booked");
                    }
                    throw new PersistenceException("Modification rolled back: " + e.getMessage(), e);
                }
            } catch (SQLException e) {
                throw new PersistenceException("Database error: " + e.getMessage(), e);
            }
        }
    }

    private boolean executeWrite(String sql, Object... params) {
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new PersistenceException("Database write failed: " + e.getMessage(), e);
            }
        }
    }

    // ---------------------------------------------------------------- ResultSet -> object mapping

    private Booking mapBooking(ResultSet rs) throws SQLException {
        return new Booking(rs.getInt("id"), rs.getInt("passenger_id"), rs.getInt("trip_id"),
                rs.getInt("seat_no"), TravelClass.valueOf(rs.getString("travel_class")),
                rs.getDouble("fare"), rs.getDouble("baggage_fee"),
                rs.getDouble("seat_fee"), rs.getDouble("tax"), rs.getDouble("discount"),
                rs.getBoolean("checked_in") ? BookingStatus.CHECKED_IN : BookingStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("booked_at").toLocalDateTime());
    }

    private Baggage mapBaggage(ResultSet rs) throws SQLException {
        return new Baggage(rs.getInt("id"), rs.getInt("booking_id"), rs.getString("tag_no"),
                rs.getDouble("weight_kg"), rs.getDouble("fee"),
                BaggageStatus.valueOf(rs.getString("status")), rs.getBoolean("prepaid"),
                SpecialItem.valueOf(rs.getString("special_item")));
    }
}
