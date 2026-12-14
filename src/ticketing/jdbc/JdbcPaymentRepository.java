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
import ticketing.model.Payment;
import ticketing.model.PaymentMethod;
import ticketing.model.PaymentStatus;
import ticketing.repository.Repository;

public class JdbcPaymentRepository implements Repository<Payment> {
    private static final String SELECT =
            "SELECT id, booking_id, amount, method, status, refund_amount, paid_at FROM payment";
    private final DbConnection db;

    public JdbcPaymentRepository(DbConnection db) {
        this.db = db;
    }

    @Override
    public Payment save(Payment p) {
        String sql = "INSERT INTO payment(booking_id, amount, method, status, refund_amount, paid_at) VALUES (?,?,?,?,?,?)";
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
                ps.setInt(1, p.getBookingId());
                ps.setDouble(2, p.getAmount());
                ps.setString(3, p.getMethod().name());
                ps.setString(4, p.getStatus().name());
                ps.setDouble(5, p.getRefundAmount());
                ps.setTimestamp(6, Timestamp.valueOf(p.getPaidAt()));
                ps.executeUpdate();
                try (ResultSet keys = ps.getGeneratedKeys()) {
                    if (keys.next()) {
                        p.setId(keys.getInt(1));
                    }
                }
                return p;
            } catch (SQLException e) {
                throw new PersistenceException("Could not save payment: " + e.getMessage(), e);
            }
        }
    }

    @Override
    public Optional<Payment> findById(int id) {
        return query(SELECT + " WHERE id = ?", id).stream().findFirst();
    }

    @Override
    public List<Payment> findAll() {
        return query(SELECT + " ORDER BY id");
    }

    @Override
    public boolean update(Payment p) {
        return execute("UPDATE payment SET amount = ?, status = ?, refund_amount = ? WHERE id = ?",
                p.getAmount(), p.getStatus().name(), p.getRefundAmount(), p.getId());
    }

    @Override
    public boolean delete(int id) {
        return execute("DELETE FROM payment WHERE id = ?", id);
    }

    private List<Payment> query(String sql, Object... params) {
        try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setObject(i + 1, params[i]);
            }
            List<Payment> list = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(new Payment(rs.getInt("id"), rs.getInt("booking_id"), rs.getDouble("amount"),
                            PaymentMethod.valueOf(rs.getString("method")), PaymentStatus.valueOf(rs.getString("status")),
                            rs.getDouble("refund_amount"), rs.getTimestamp("paid_at").toLocalDateTime()));
                }
            }
            return list;
        } catch (SQLException e) {
            throw new PersistenceException("Could not read payments: " + e.getMessage(), e);
        }
    }

    private boolean execute(String sql, Object... params) {
        synchronized (DbConnection.WRITE_LOCK) {
            try (Connection c = db.open(); PreparedStatement ps = c.prepareStatement(sql)) {
                for (int i = 0; i < params.length; i++) {
                    ps.setObject(i + 1, params[i]);
                }
                return ps.executeUpdate() > 0;
            } catch (SQLException e) {
                throw new PersistenceException("Could not change payment: " + e.getMessage(), e);
            }
        }
    }
}
