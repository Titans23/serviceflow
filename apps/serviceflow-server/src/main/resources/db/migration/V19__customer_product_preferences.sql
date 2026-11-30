CREATE TABLE customer_preference (
  customer_id BIGINT NOT NULL,
  kind ENUM('BRAND', 'CATEGORY', 'SCREEN') NOT NULL,
  value VARCHAR(120) NOT NULL,
  source_event_id VARCHAR(64),
  updated_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (customer_id, kind),
  CONSTRAINT fk_preference_customer FOREIGN KEY (customer_id) REFERENCES customer(id)
);

CREATE TABLE customer_product_view (
  customer_id BIGINT NOT NULL,
  product_id BIGINT NOT NULL,
  viewed_on DATE NOT NULL,
  PRIMARY KEY (customer_id, product_id, viewed_on),
  INDEX idx_product_view_customer_date (customer_id, viewed_on),
  CONSTRAINT fk_product_view_customer FOREIGN KEY (customer_id) REFERENCES customer(id),
  CONSTRAINT fk_product_view_product FOREIGN KEY (product_id) REFERENCES product(id) ON DELETE CASCADE
);
