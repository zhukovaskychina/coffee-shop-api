package shop.coffee;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;

import java.util.UUID;

import static org.springframework.http.HttpStatus.CONFLICT;
import static shop.coffee.Model.*;

@Service
class Checkout {
    private static final Logger log = LoggerFactory.getLogger(Checkout.class);
    private final CheckoutTransactions transactions;
    private final Catalog catalog;
    private final OrderStore orders;
    private final RequestLog requests;

    Checkout(Catalog catalog, OrderStore orders, RequestLog requests, CheckoutTransactions transactions) {
        this.transactions = transactions;
        this.catalog = catalog;
        this.orders = orders;
        this.requests = requests;
    }

    Order create(String key, Cart cart) {
        Order result = transactions.execute(Isolation.REPEATABLE_READ, () ->
                requests.once("create", key, cart, Order.class, () -> {
                    Menu menu = catalog.menu();
                    return orders.insert(cart, Pricing.quote(cart, menu), menu.currency());
                }));
        log.info("event=order_response orderNumber={}", result.orderNumber());
        return result;
    }

    PaymentResult pay(UUID id, String key, Payment attempt) {
        PaymentResult result = transactions.execute(Isolation.READ_COMMITTED, () ->
                requests.once("pay/" + id, key, attempt, PaymentResult.class,
                        () -> decide(orders.lock(id), attempt.outcome())));
        log.info("event=payment_response orderNumber={} outcome={}", result.order().orderNumber(), result.outcome());
        return result;
    }

    private PaymentResult decide(Order order, Decision decision) {
        if (order.status() == Status.PAID) {
            if (decision == Decision.DECLINE) {
                throw new Problem(CONFLICT, "ORDER_ALREADY_PAID", "Cannot decline a completed payment.");
            }
            return new PaymentResult(Outcome.APPROVED, order);
        }
        if (decision == Decision.DECLINE) {
            orders.recordAttempt(order.id(), Outcome.DECLINED);
            return new PaymentResult(Outcome.DECLINED, order);
        }
        try {
            Order paid = orders.approve(order);
            orders.recordAttempt(order.id(), Outcome.APPROVED);
            return new PaymentResult(Outcome.APPROVED, paid);
        } catch (Problem problem) {
            log.info("event=payment_rejected orderNumber={} code={}", order.orderNumber(), problem.code);
            throw problem;
        }
    }

    Order get(UUID id) {
        return orders.get(id);
    }

    Receipt receipt(UUID id) {
        Order order = orders.get(id);
        if (order.status() != Status.PAID) {
            throw new Problem(CONFLICT, "ORDER_NOT_PAID", "Receipt is available only after confirmed payment.");
        }
        return new Receipt(order.orderNumber(), order.customerName(), order.currency(),
                order.subtotalMinor(), order.discountMinor(), order.totalMinor(), order.paidAt(), order.lines());
    }

    PaidOrders paid() {
        return new PaidOrders(orders.paid());
    }
}
