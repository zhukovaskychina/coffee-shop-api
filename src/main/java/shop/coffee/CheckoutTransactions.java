package shop.coffee;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.function.Supplier;

@Component
class CheckoutTransactions {
    private static final Logger log = LoggerFactory.getLogger(CheckoutTransactions.class);
    private final PlatformTransactionManager manager;

    CheckoutTransactions(PlatformTransactionManager manager) {
        this.manager = manager;
    }

    <T> T execute(Isolation isolation, Supplier<T> action) {
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(isolation.value());
        // Only retry a known deadlock victim, after Spring has rolled back the entire unit.
        for (int attempt = 1; ; attempt++) {
            try {
                return tx.execute(status -> action.get());
            } catch (TransientDataAccessException ex) {
                if (attempt >= 3 || !(ex.getMostSpecificCause() instanceof SQLException sql)
                        || sql.getErrorCode() != 1213) {
                    throw ex;
                }
                log.warn("event=deadlock_retry attempt={}", attempt + 1);
            }
        }
    }
}
