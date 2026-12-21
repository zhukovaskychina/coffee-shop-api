CREATE TABLE category (
    id VARCHAR(50) PRIMARY KEY,
    name VARCHAR(100) NOT NULL
) ENGINE=InnoDB;

CREATE TABLE product (
    id VARCHAR(50) PRIMARY KEY,
    category_id VARCHAR(50) NOT NULL,
    name VARCHAR(100) NOT NULL,
    price_minor BIGINT NOT NULL CHECK (price_minor >= 0),
    stock INT NOT NULL CHECK (stock >= 0),
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    FOREIGN KEY (category_id) REFERENCES category(id)
) ENGINE=InnoDB;

CREATE TABLE combo_offer (
    id VARCHAR(50) PRIMARY KEY,
    name VARCHAR(100) NOT NULL,
    first_item VARCHAR(50) NOT NULL,
    second_item VARCHAR(50) NOT NULL,
    price_minor BIGINT NOT NULL CHECK (price_minor >= 0),
    active BOOLEAN NOT NULL DEFAULT TRUE,
    CHECK (first_item <> second_item),
    FOREIGN KEY (first_item) REFERENCES product(id),
    FOREIGN KEY (second_item) REFERENCES product(id)
) ENGINE=InnoDB;

CREATE TABLE shop_order (
    seq BIGINT AUTO_INCREMENT PRIMARY KEY,
    id CHAR(36) NOT NULL UNIQUE,
    customer_name VARCHAR(80) NOT NULL,
    currency CHAR(3) NOT NULL,
    subtotal_minor BIGINT NOT NULL CHECK (subtotal_minor >= 0),
    discount_minor BIGINT NOT NULL,
    CHECK (discount_minor BETWEEN 0 AND subtotal_minor),
    created_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
    paid_at TIMESTAMP(6) NULL,
    INDEX paid_queue (paid_at, seq)
) ENGINE=InnoDB AUTO_INCREMENT=1001;

CREATE TABLE order_line (
    order_id CHAR(36) NOT NULL,
    item_id VARCHAR(50) NOT NULL,
    name VARCHAR(100) NOT NULL,
    unit_price_minor BIGINT NOT NULL CHECK (unit_price_minor >= 0),
    quantity INT NOT NULL CHECK (quantity BETWEEN 1 AND 20),
    PRIMARY KEY (order_id, item_id),
    FOREIGN KEY (order_id) REFERENCES shop_order(id),
    FOREIGN KEY (item_id) REFERENCES product(id)
) ENGINE=InnoDB;

CREATE TABLE request_log (
    operation VARCHAR(48) CHARACTER SET ascii NOT NULL,
    request_key VARBINARY(512) NOT NULL,
    request_hash BINARY(32) NOT NULL,
    response JSON,
    PRIMARY KEY (operation, request_key)
) ENGINE=InnoDB;
