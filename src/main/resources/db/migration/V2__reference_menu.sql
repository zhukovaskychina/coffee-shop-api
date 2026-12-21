INSERT INTO category (id, name) VALUES ('beverages', 'Beverages'), ('bakery', 'Bakery');
INSERT INTO product (id, category_id, name, price_minor, stock) VALUES
    ('cappuccino', 'beverages', 'Cappuccino', 450, 10),
    ('croissant', 'bakery', 'Croissant', 350, 8),
    ('cookie', 'bakery', 'Cookie', 250, 12);
INSERT INTO combo_offer (id, name, first_item, second_item, price_minor)
VALUES ('coffee-pastry', 'Coffee and pastry', 'cappuccino', 'croissant', 700);
