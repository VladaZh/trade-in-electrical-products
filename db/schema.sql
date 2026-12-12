CREATE TABLE client (
    client_id INTEGER PRIMARY KEY CHECK (client_id > 0),
    name TEXT NOT NULL CHECK (length(trim(name)) > 0),
    phone TEXT NOT NULL,
    address TEXT NOT NULL
);

CREATE TABLE product (
    product_id INTEGER PRIMARY KEY CHECK (product_id > 0),
    name TEXT NOT NULL CHECK (length(trim(name)) > 0),
    price_cents BIGINT NOT NULL CHECK (price_cents >= 0)
);

CREATE TABLE stock_lot (
    lot_id INTEGER PRIMARY KEY CHECK (lot_id > 0),
    product_id INTEGER NOT NULL REFERENCES product ON DELETE RESTRICT,
    qty BIGINT NOT NULL CHECK (qty >= 0),
    received DATE NOT NULL,
    cell TEXT NOT NULL CHECK (length(trim(cell)) > 0)
);

CREATE TABLE customer_order (
    order_id INTEGER PRIMARY KEY CHECK (order_id > 0),
    client_id INTEGER NOT NULL REFERENCES client ON DELETE RESTRICT,
    delivery_type TEXT NOT NULL CHECK (delivery_type IN ('самовывоз', 'доставка')),
    created DATE NOT NULL,
    status TEXT NOT NULL CHECK (status IN (
        'создан',
        'на проверке в отделе продаж',
        'ожидает уточнения данных от клиента',
        'передан на склад',
        'склад получил информацию о заказе',
        'партия сформирована',
        'готов к выдаче (самовывоз)',
        'оформлены документы на расформирование',
        'ожидает согласования даты доставки',
        'передан в отдел доставки',
        'отдел доставки получил информацию',
        'товар загружен',
        'доставлен, ожидает решения клиента',
        'клиент принял заказ',
        'клиент отказался от заказа',
        'заказ отменён, товар возвращается на склад',
        'заказ получен',
        'заказ не получен',
        'заказ выполнен',
        'заказ отменён')),
    reserved BOOLEAN NOT NULL DEFAULT FALSE,
    clarification TEXT NOT NULL,
    ready_date DATE CHECK (ready_date IS NULL OR delivery_type = 'самовывоз')
);

CREATE TABLE order_item (
    order_id INTEGER NOT NULL REFERENCES customer_order ON DELETE CASCADE,
    line_no INTEGER NOT NULL CHECK (line_no > 0),
    product_id INTEGER NOT NULL REFERENCES product ON DELETE RESTRICT,
    qty BIGINT NOT NULL CHECK (qty > 0),
    price_cents BIGINT NOT NULL CHECK (price_cents >= 0),
    PRIMARY KEY (order_id, line_no),
    UNIQUE (order_id, product_id)
);

CREATE TABLE order_history (
    order_id INTEGER NOT NULL REFERENCES customer_order ON DELETE CASCADE,
    event_no INTEGER NOT NULL CHECK (event_no > 0),
    event_description TEXT NOT NULL CHECK (length(trim(event_description)) > 0),
    PRIMARY KEY (order_id, event_no)
);

CREATE TABLE order_pick (
    order_id INTEGER NOT NULL REFERENCES customer_order ON DELETE CASCADE,
    line_no INTEGER NOT NULL CHECK (line_no > 0),
    lot_id INTEGER NOT NULL REFERENCES stock_lot ON DELETE RESTRICT,
    qty BIGINT NOT NULL CHECK (qty > 0),
    PRIMARY KEY (order_id, line_no),
    UNIQUE (order_id, lot_id)
);

CREATE TABLE shipment (
    shipment_id INTEGER PRIMARY KEY CHECK (shipment_id > 0),
    order_id INTEGER NOT NULL REFERENCES customer_order ON DELETE CASCADE,
    date DATE NOT NULL,
    status TEXT NOT NULL CHECK (status = 'оформлена')
);

CREATE TABLE shipment_line (
    shipment_id INTEGER NOT NULL REFERENCES shipment ON DELETE CASCADE,
    line_no INTEGER NOT NULL CHECK (line_no > 0),
    lot_id INTEGER NOT NULL REFERENCES stock_lot ON DELETE RESTRICT,
    qty BIGINT NOT NULL CHECK (qty > 0),
    PRIMARY KEY (shipment_id, line_no),
    UNIQUE (shipment_id, lot_id)
);

CREATE TABLE delivery (
    delivery_id INTEGER PRIMARY KEY CHECK (delivery_id > 0),
    order_id INTEGER NOT NULL UNIQUE REFERENCES customer_order ON DELETE CASCADE,
    planned_date DATE NOT NULL,
    status TEXT NOT NULL CHECK (status IN ('запланирована', 'в пути', 'доставлена', 'отклонена клиентом'))
);

CREATE TABLE message (
    order_id INTEGER NOT NULL REFERENCES customer_order ON DELETE CASCADE,
    message_no INTEGER NOT NULL CHECK (message_no > 0),
    text TEXT NOT NULL CHECK (length(trim(text)) > 0),
    time TEXT NOT NULL,
    read BOOLEAN NOT NULL DEFAULT FALSE,
    PRIMARY KEY (order_id, message_no)
);

CREATE INDEX stock_lot_fifo ON stock_lot (product_id, received, lot_id);
CREATE INDEX order_client ON customer_order (client_id, order_id);
CREATE INDEX item_product ON order_item (product_id);
CREATE INDEX pick_lot ON order_pick (lot_id);
CREATE INDEX shipment_order ON shipment (order_id);
CREATE INDEX shipment_line_lot ON shipment_line (lot_id);

CREATE VIEW stock_balance AS
SELECT l.lot_id, l.product_id, l.cell, l.qty,
       COALESCE(r.qty, 0) AS reserved_qty,
       l.qty - COALESCE(r.qty, 0) AS available_qty
FROM stock_lot AS l
LEFT JOIN (
    SELECT p.lot_id, SUM(p.qty) AS qty
    FROM order_pick AS p JOIN customer_order AS o USING (order_id)
    WHERE o.reserved
    GROUP BY p.lot_id
) AS r USING (lot_id);
