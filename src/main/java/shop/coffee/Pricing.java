package shop.coffee;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY;
import static shop.coffee.Model.*;

final class Pricing {
    private Pricing() {}

    static Quote quote(Cart cart, Menu menu) {
        Map<String, Item> items = new HashMap<>();
        menu.items().forEach(item -> items.put(item.id(), item));
        // Aggregate repeated lines first. Use the same lock order for every cart.
        Map<String, Integer> quantities = new TreeMap<>();
        for (Selection selection : cart.items()) {
            if (quantities.merge(selection.itemId(), selection.quantity(), Integer::sum) > 20) {
                throw new Problem(UNPROCESSABLE_ENTITY, "INVALID_QUANTITY", "At most 20 units per item.");
            }
        }

        var lines = new ArrayList<Line>();
        long subtotal = 0;
        for (var entry : quantities.entrySet()) {
            Item item = items.get(entry.getKey());
            if (item == null) {
                throw new Problem(UNPROCESSABLE_ENTITY, "UNKNOWN_ITEM", "Item is unknown or disabled.");
            }
            if (!item.available() || item.availableStock() < entry.getValue()) {
                throw Problem.insufficientStock();
            }
            Line line = new Line(item.id(), item.name(), item.priceMinor(), entry.getValue());
            lines.add(line);
            subtotal = Math.addExact(subtotal, line.lineTotalMinor());
        }

        long discount = 0;
        for (Offer offer : menu.comboOffers()) {
            String a = offer.firstItemId();
            String b = offer.secondItemId();
            int pairs = Math.min(quantities.getOrDefault(a, 0), quantities.getOrDefault(b, 0));
            if (!offer.active() || pairs == 0) continue;
            long saving = Math.addExact(items.get(a).priceMinor(), items.get(b).priceMinor()) - offer.bundlePriceMinor();
            if (saving <= 0) continue;
            discount = Math.addExact(discount, Math.multiplyExact(saving, pairs));
            quantities.merge(a, -pairs, Integer::sum);
            quantities.merge(b, -pairs, Integer::sum);
        }
        return new Quote(List.copyOf(lines), subtotal, discount);
    }
}
