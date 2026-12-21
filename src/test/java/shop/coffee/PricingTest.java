package shop.coffee;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static shop.coffee.Model.*;

class PricingTest {
    private final Menu menu = new Menu("USD", List.of(), List.of(
            new Item("a", "coffee", "Coffee", 450, "USD", 30, true),
            new Item("b", "pastry", "Croissant", 350, "USD", 30, true)),
            List.of(new Offer("combo", "Combo", "a", "b", 700, true)));

    @Test
    void combinesRepeatedSelectionsBeforeApplyingOffer() {
        var quote = Pricing.quote(new Cart("Alex", List.of(new Selection("b", 3),
                new Selection("a", 1), new Selection("a", 1))), menu);
        assertThat(quote.lines()).containsExactly(new Line("a", "Coffee", 450, 2),
                new Line("b", "Croissant", 350, 3));
        assertThat(quote.subtotalMinor()).isEqualTo(1950);
        assertThat(quote.discountMinor()).isEqualTo(200);
    }

    @Test
    void noDiscountForUnpairedUnits() {
        var quote = Pricing.quote(new Cart("Alex", List.of(new Selection("a", 2))), menu);
        assertThat(quote.subtotalMinor()).isEqualTo(900);
        assertThat(quote.discountMinor()).isZero();
    }

    @Test
    void splittingLinesCannotBypassLimit() {
        var cart = new Cart("Alex", List.of(new Selection("a", 20), new Selection("a", 1)));
        assertThatThrownBy(() -> Pricing.quote(cart, menu)).isInstanceOf(Problem.class)
                .hasMessage("At most 20 units per item.");
    }
}
