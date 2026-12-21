package shop.coffee;

import jakarta.validation.Valid;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static org.springframework.http.HttpStatus.*;
import static shop.coffee.Model.*;

@RestController
@RequestMapping(value = "/api/v1", produces = "application/json")
class OrderController {
    private final Checkout checkout;

    OrderController(Checkout checkout) {
        this.checkout = checkout;
    }

    @PostMapping(value = "/orders", consumes = "application/json")
    @ResponseStatus(CREATED)
    Order create(@RequestHeader("Idempotency-Key") String key, @RequestBody @Valid Cart cart) {
        return checkout.create(key, cart);
    }

    @GetMapping("/orders/{id}")
    Order get(@PathVariable String id) {
        return checkout.get(orderId(id));
    }

    @PostMapping(value = "/orders/{id}/payments/mock", consumes = "application/json")
    PaymentResult pay(@PathVariable String id, @RequestHeader("Idempotency-Key") String key,
                      @RequestBody @Valid Payment attempt) {
        return checkout.pay(orderId(id), key, attempt);
    }

    @GetMapping("/orders/{id}/receipt")
    Receipt receipt(@PathVariable String id) {
        return checkout.receipt(orderId(id));
    }

    private static UUID orderId(String raw) {
        try {
            UUID parsed = UUID.fromString(raw);
            if (parsed.toString().equalsIgnoreCase(raw)) return parsed;
        } catch (IllegalArgumentException ignored) {
            // Reject both malformed and shortened UUIDs with the same API error.
        }
        throw new Problem(BAD_REQUEST, "INVALID_ORDER_ID", "Expected a UUID in standard form.");
    }

    @GetMapping("/owner/orders")
    PaidOrders paid(@RequestParam(required = false) String status) {
        if (status != null && !status.equals("PAID")) throw new Problem(BAD_REQUEST, "INVALID_STATUS", "Only PAID is supported.");
        return checkout.paid();
    }
}
