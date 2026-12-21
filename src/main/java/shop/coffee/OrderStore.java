package shop.coffee;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.*;

import static org.springframework.http.HttpStatus.NOT_FOUND;
import static shop.coffee.Model.*;

@Repository
class OrderStore {
    private final JdbcTemplate db;

    OrderStore(JdbcTemplate db) {
        this.db = db;
    }

    Order insert(Cart cart, Quote quote, String currency) {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO shop_order (id, customer_name, currency, subtotal_minor, discount_minor)
                VALUES (?, ?, ?, ?, ?)
                """, id.toString(), cart.customerName(), currency, quote.subtotalMinor(), quote.discountMinor());
        db.batchUpdate("""
                INSERT INTO order_line (order_id, item_id, name, unit_price_minor, quantity)
                VALUES (?, ?, ?, ?, ?)
                """, quote.lines(), 100, (ps, line) -> {
            ps.setString(1, id.toString());
            ps.setString(2, line.itemId());
            ps.setString(3, line.name());
            ps.setLong(4, line.unitPriceMinor());
            ps.setInt(5, line.quantity());
        });
        return get(id);
    }

    Order lock(UUID id) {
        // The payment transaction uses READ COMMITTED, including after a lock wait.
        db.queryForList("SELECT id FROM shop_order WHERE id=? FOR UPDATE", id.toString());
        return get(id);
    }

    void recordAttempt(UUID id, Outcome outcome) {
        db.update("INSERT INTO payment_attempt (order_id, outcome) VALUES (?, ?)", id.toString(), outcome.name());
    }

    Order approve(Order order) {
        for (Line line : order.lines()) {
            int updated = db.update("""
                    UPDATE product SET stock=stock-?
                    WHERE id=? AND enabled AND stock>=?
                    """, line.quantity(), line.itemId(), line.quantity());
            if (updated != 1) throw Problem.insufficientStock();
        }
        int changed = db.update("UPDATE shop_order SET paid_at=CURRENT_TIMESTAMP(6) WHERE id=? AND paid_at IS NULL",
                order.id().toString());
        if (changed != 1) throw new IllegalStateException("Order was not locked for payment");
        return get(order.id());
    }

    private static final String SELECT = """
            SELECT o.*, CONCAT('C-', o.seq) AS order_number, l.item_id, l.name, l.unit_price_minor, l.quantity
            FROM shop_order o JOIN order_line l ON o.id=l.order_id
            """;

    Order get(UUID id) {
        return read(SELECT + " WHERE o.id=? ORDER BY l.item_id", id.toString()).stream().findFirst()
                .orElseThrow(() -> new Problem(NOT_FOUND, "ORDER_NOT_FOUND", "Order not found."));
    }

    List<Order> paid() {
        return read(SELECT + " WHERE o.paid_at IS NOT NULL ORDER BY o.paid_at, order_number, l.item_id");
    }

    private List<Order> read(String sql, Object... args) {
        Map<UUID, Order> orders = new LinkedHashMap<>();
        db.query(sql, (ResultSet r) -> {
            UUID id = UUID.fromString(r.getString("id"));
            Order order = orders.get(id);
            if (order == null) {
                order = header(id, r);
                orders.put(id, order);
            }
            order.lines().add(new Line(r.getString("item_id"), r.getString("name"),
                    r.getLong("unit_price_minor"), r.getInt("quantity")));
        }, args);
        return List.copyOf(orders.values());
    }

    private Order header(UUID id, ResultSet r) throws SQLException {
        Timestamp paid = r.getTimestamp("paid_at");
        long subtotal = r.getLong("subtotal_minor");
        long discount = r.getLong("discount_minor");
        return new Order(id, r.getString("order_number"), r.getString("customer_name"),
                paid == null ? Status.PENDING_PAYMENT : Status.PAID, r.getString("currency"),
                new ArrayList<>(), subtotal, discount, subtotal - discount,
                r.getTimestamp("created_at").toInstant(), paid == null ? null : paid.toInstant());
    }
}
