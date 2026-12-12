SELECT current_database() AS database_name, current_schema() AS schema_name;
SELECT order_id, SUM(qty::numeric * price_cents) AS total_cents
FROM order_item GROUP BY order_id ORDER BY order_id;

SELECT order_id, client_id, delivery_type, status, reserved, ready_date
FROM customer_order ORDER BY order_id;

SELECT order_id, line_no, product_id, qty, price_cents,
       qty::numeric * price_cents AS line_total_cents
FROM order_item ORDER BY order_id, line_no;

SELECT lot_id, product_id, cell, qty, reserved_qty, available_qty
FROM stock_balance ORDER BY lot_id;

SELECT p.order_id, p.line_no, p.lot_id, l.received, p.qty
FROM order_pick AS p JOIN stock_lot AS l USING (lot_id)
ORDER BY p.order_id, p.line_no;

SELECT s.order_id, s.shipment_id, s.date, s.status, l.line_no, l.lot_id, l.qty
FROM shipment AS s JOIN shipment_line AS l USING (shipment_id)
ORDER BY s.shipment_id, l.line_no;

SELECT order_id, delivery_id, planned_date, status FROM delivery ORDER BY order_id;
SELECT order_id, event_no, event_description FROM order_history ORDER BY order_id, event_no;
SELECT o.client_id, m.order_id, m.message_no, m.read, m.text
FROM message AS m JOIN customer_order AS o USING (order_id)
ORDER BY m.order_id, m.message_no;
