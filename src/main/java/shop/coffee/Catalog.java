package shop.coffee;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import static shop.coffee.Model.*;

@Repository
class Catalog {
    private final JdbcTemplate db;
    private final String currency;

    Catalog(JdbcTemplate db, @Value("${shop.currency}") String currency) {
        this.db = db;
        this.currency = currency;
    }

    @Transactional(readOnly = true)
    public Menu menu() {
        var categories = db.query("SELECT id, name FROM category ORDER BY id DESC",
                (r, i) -> new Category(r.getString("id"), r.getString("name")));
        var items = db.query("SELECT * FROM product WHERE enabled ORDER BY category_id DESC, price_minor DESC, id",
                (r, i) -> new Item(r.getString("id"), r.getString("category_id"), r.getString("name"),
                        r.getLong("price_minor"), currency, r.getInt("stock"), r.getInt("stock") > 0));
        var offers = db.query("""
                SELECT c.* FROM combo_offer c
                JOIN product a ON a.id=c.first_item AND a.enabled
                JOIN product b ON b.id=c.second_item AND b.enabled
                WHERE c.active ORDER BY c.id
                """,
                (r, i) -> new Offer(r.getString("id"), r.getString("name"), r.getString("first_item"),
                        r.getString("second_item"), r.getLong("price_minor"), true));
        return new Menu(currency, categories, items, offers);
    }
}
