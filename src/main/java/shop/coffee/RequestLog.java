package shop.coffee;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.UUID;
import java.util.function.Supplier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.springframework.http.HttpStatus.*;
import static shop.coffee.Model.*;

@Repository
class RequestLog {
    private static final Logger log = LoggerFactory.getLogger(RequestLog.class);
    private final OrderStore orders;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    RequestLog(JdbcTemplate db, ObjectMapper json, OrderStore orders) {
        this.orders = orders;
        this.db = db;
        this.json = json;
    }

    private record Entry(byte[] hash, String response, String orderId, String outcome) {}

    // Only discard the redundant JSON. Deleting a key would allow a duplicate purchase.
    @Scheduled(fixedDelayString = "PT5M", initialDelayString = "PT1M")
    public void expireResponses() {
        int count = db.update("""
                UPDATE request_log SET response=NULL, cache_until=NULL
                WHERE cache_until <= CURRENT_TIMESTAMP(6) AND order_id IS NOT NULL
                ORDER BY cache_until LIMIT 500
                """);
        if (count > 0) log.info("event=replay_cache_expired count={}", count);
    }

    private <T> T replay(Entry entry, Class<T> type) throws JsonProcessingException {
        if (entry.response() != null) return json.readValue(entry.response(), type);
        Order order = orders.get(UUID.fromString(entry.orderId()));
        if (entry.outcome() == null) return type.cast(order.asPending());
        Outcome outcome = Outcome.valueOf(entry.outcome());
        return type.cast(new PaymentResult(outcome, outcome == Outcome.APPROVED ? order : order.asPending()));
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public <T> T once(String operation, String key, Object payload, Class<T> type, Supplier<T> action) {
        if (key.isBlank() || key.length() < 8 || key.length() > 128) {
            throw new Problem(BAD_REQUEST, "INVALID_KEY", "Idempotency-Key must have 8 to 128 characters.");
        }
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(json.writeValueAsBytes(payload));
            byte[] keyBytes = key.getBytes(UTF_8);
            // A duplicate INSERT waits for the original writer to commit or roll back.
            db.update("""
                    INSERT INTO request_log (operation, request_key, request_hash) VALUES (?, ?, ?)
                    ON DUPLICATE KEY UPDATE request_key=request_key
                    """, operation, keyBytes, hash);
            Entry entry = db.queryForObject("""
                    SELECT request_hash, response, order_id, outcome FROM request_log
                    WHERE operation=? AND request_key=? FOR UPDATE
                    """, (r, i) -> new Entry(r.getBytes(1), r.getString(2), r.getString(3), r.getString(4)),
                    operation, keyBytes);
            if (!Arrays.equals(entry.hash(), hash)) {
                throw new Problem(CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                        "Key has already been used with a different request body.");
            }
            if (entry.orderId() != null) {
                log.info("event=idempotency_replay cached={}", entry.response() != null);
                return replay(entry, type);
            }

            T result = action.get();
            PaymentResult payment = result instanceof PaymentResult p ? p : null;
            Order order = payment == null ? (Order) result : payment.order();
            db.update("""
                    UPDATE request_log SET response=?, order_id=?, outcome=?,
                        cache_until=CURRENT_TIMESTAMP(6) + INTERVAL 1 DAY
                    WHERE operation=? AND request_key=?
                    """, json.writeValueAsString(result), order.id().toString(),
                    payment == null ? null : payment.outcome().name(), operation, keyBytes);
            return result;
        } catch (NoSuchAlgorithmException | JsonProcessingException e) {
            throw new IllegalStateException("Could not encode or restore request", e);
        }
    }
}
