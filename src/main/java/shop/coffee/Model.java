package shop.coffee;

import com.fasterxml.jackson.annotation.JsonCreator;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.hibernate.validator.constraints.CodePointLength;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

final class Model {
    private Model() {}

    record Category(String id, String name) {}
    record Item(String id, String categoryId, String name, long priceMinor, String currency,
                int availableStock, boolean available) {}
    record Offer(String id, String name, String firstItemId, String secondItemId,
                 long bundlePriceMinor, boolean active) {}
    record Menu(String currency, List<Category> categories, List<Item> items, List<Offer> comboOffers) {}

    record Selection(@NotBlank String itemId, @NotNull @Min(1) @Max(20) Integer quantity) {}
    record Cart(@NotNull @CodePointLength(max = 80) @Pattern(regexp = "(?Us).*\\S.*") String customerName,
                @NotEmpty List<@NotNull @Valid Selection> items) {}

    record Line(String itemId, String name, long unitPriceMinor, int quantity, long lineTotalMinor) {
        Line(String id, String name, long price, int quantity) {
            this(id, name, price, quantity, Math.multiplyExact(price, quantity));
        }
    }
    record Quote(List<Line> lines, long subtotalMinor, long discountMinor) {}
    enum Status { PENDING_PAYMENT, PAID }
    record Order(UUID id, String orderNumber, String customerName, Status status, String currency,
                 List<Line> lines, long subtotalMinor, long discountMinor, long totalMinor,
                 Instant createdAt, Instant paidAt) {
        Order asPending() {
            return new Order(id, orderNumber, customerName, Status.PENDING_PAYMENT, currency, lines,
                    subtotalMinor, discountMinor, totalMinor, createdAt, null);
        }
    }
    enum Decision {
        APPROVE, DECLINE;

        @JsonCreator
        static Decision exact(String value) {
            return Decision.valueOf(value);
        }
    }
    enum Outcome { APPROVED, DECLINED }
    record Payment(@NotNull Decision outcome) {}
    record PaymentResult(Outcome outcome, Order order) {}
    record Receipt(String orderNumber, String customerName, String currency, long subtotalMinor,
                   long discountMinor, long totalMinor, Instant paidAt, List<Line> lines) {}
    record PaidOrders(List<Order> orders) {}
    record ApiError(String code, String message) {}
}
