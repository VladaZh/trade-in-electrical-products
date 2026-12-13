package wholesale.storage;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

final class StateRows {
    private enum Table {
        CLIENT("client", 1, "client_id name phone address"),
        PRODUCT("product", 1, "product_id name price_cents"),
        LOT("stock_lot", 1, "lot_id product_id qty received cell"),
        ORDER("customer_order", 1, "order_id client_id delivery_type created status reserved clarification ready_date"),
        ITEM("order_item", 2, "order_id line_no product_id qty price_cents"),
        HISTORY("order_history", 2, "order_id event_no event_description"),
        PICK("order_pick", 2, "order_id line_no lot_id qty"),
        SHIPMENT("shipment", 1, "shipment_id order_id date status"),
        SHIPMENT_LINE("shipment_line", 2, "shipment_id line_no lot_id qty"),
        DELIVERY("delivery", 1, "delivery_id order_id planned_date status"),
        MESSAGE("message", 2, "order_id message_no text time read");

        final String name;
        final List<String> columns;
        final List<String> key;
        final String select;
        final String upsert;
        final String delete;

        Table(String name, int keySize, String columns) {
            this.name = name;
            this.columns = List.of(columns.split(" "));
            key = this.columns.subList(0, keySize);
            String all = String.join(", ", this.columns);
            String primary = String.join(", ", key);
            select = "SELECT " + all + " FROM " + name + " ORDER BY " + primary;
            String updates = this.columns.subList(keySize, this.columns.size()).stream()
                    .map(c -> c + " = excluded." + c).collect(Collectors.joining(", "));
            upsert = "INSERT INTO " + name + " (" + all + ") VALUES ("
                    + String.join(", ", Collections.nCopies(this.columns.size(), "?")) + ")"
                    + " ON CONFLICT (" + primary + ") DO UPDATE SET " + updates;
            delete = "DELETE FROM " + name + " WHERE "
                    + key.stream().map(c -> c + " = ?").collect(Collectors.joining(" AND "));
        }

        List<Map<String, Object>> read(Connection connection) throws SQLException {
            List<Map<String, Object>> result = new ArrayList<>();
            try (var statement = connection.prepareStatement(select); var data = statement.executeQuery()) {
                while (data.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (String column : columns) {
                        Object value = data.getObject(column);
                        if (value instanceof java.sql.Date date) {
                            value = date.toLocalDate().toString();
                        }
                        row.put(column, value instanceof Number number ? number.longValue() : value);
                    }
                    result.add(row);
                }
            }
            return result;
        }

        List<Object> key(List<Object> row) {
            return row.subList(0, key.size());
        }
    }

    Map<String, Object> load(Connection c) throws SQLException {
        var clients = byId(Table.CLIENT.read(c), "client_id");
        var products = byId(Table.PRODUCT.read(c), "product_id");
        var lots = byId(Table.LOT.read(c), "lot_id");
        var orders = byId(Table.ORDER.read(c), "order_id");
        var shipments = byId(Table.SHIPMENT.read(c), "shipment_id");
        var deliveries = byId(Table.DELIVERY.read(c), "delivery_id");
        var items = Table.ITEM.read(c);
        var messages = Table.MESSAGE.read(c);

        products.values().forEach(StateRows::readPrice);
        items.forEach(StateRows::readPrice);
        orders.values().forEach(order -> {
            order.put("history", new ArrayList<>());
            order.put("picks", new ArrayList<>());
        });
        shipments.values().forEach(shipment -> shipment.put("lines", new ArrayList<>()));
        deliveries.values().forEach(delivery -> {
            var order = orders.get(id(delivery, "order_id"));
            order.put("delivery_id", delivery.get("delivery_id"));
            order.put("delivery_date", delivery.get("planned_date"));
        });
        for (var event : Table.HISTORY.read(c)) {
            append(orders.get(id(event, "order_id")), "history", event.get("event_description"));
        }
        for (var pick : Table.PICK.read(c)) {
            readPick(pick, lots);
            append(orders.get(id(pick, "order_id")), "picks", pick);
        }
        for (var line : Table.SHIPMENT_LINE.read(c)) {
            readPick(line, lots);
            append(shipments.get(id(line, "shipment_id")), "lines", line);
        }
        for (var message : messages) {
            message.put("client_id", orders.get(id(message, "order_id")).get("client_id"));
        }

        return Map.of("clients", clients, "products", products, "stock_lots", new ArrayList<>(lots.values()),
                "orders", orders, "order_items", items, "shipments", shipments,
                "deliveries", deliveries, "messages", messages);
    }

    private static void readPrice(Map<String, Object> row) {
        row.put("price", BigDecimal.valueOf(Json.lng(row.get("price_cents")), 2));
    }

    private static void readPick(Map<String, Object> row, Map<String, Map<String, Object>> lots) {
        var lot = lots.get(id(row, "lot_id"));
        row.put("product_id", lot.get("product_id"));
        row.put("cell", lot.get("cell"));
    }

    private static String id(Map<String, Object> row, String column) {
        return row.get(column).toString();
    }

    private static Map<String, Map<String, Object>> byId(List<Map<String, Object>> rows, String column) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();
        for (var row : rows) {
            result.put(id(row, column), row);
        }
        return result;
    }

    private static void append(Map<String, Object> parent, String column, Object value) {
        Json.arr(parent.get(column)).add(value);
    }

    void saveChanges(Connection c, Map<String, Object> before, Map<String, Object> after) throws SQLException {
        var oldRows = flatten(before);
        var newRows = flatten(after);
        var tables = Table.values();
        for (int i = tables.length - 1; i >= 0; i--) {
            Table table = tables[i];
            try (var statement = c.prepareStatement(table.delete)) {
                for (var key : oldRows.get(table).keySet()) {
                    if (!newRows.get(table).containsKey(key)) {
                        bind(statement, key);
                        statement.executeUpdate();
                    }
                }
            }
        }
        for (Table table : tables) {
            try (var statement = c.prepareStatement(table.upsert)) {
                for (var entry : newRows.get(table).entrySet()) {
                    if (!entry.getValue().equals(oldRows.get(table).get(entry.getKey()))) {
                        bind(statement, entry.getValue());
                        statement.executeUpdate();
                    }
                }
            }
        }
    }

    private static void bind(java.sql.PreparedStatement statement, List<Object> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            statement.setObject(i + 1, values.get(i));
        }
    }

    private Map<Table, Map<List<Object>, List<Object>>> flatten(Map<String, Object> root) {
        Map<Table, Map<List<Object>, List<Object>>> result = new java.util.EnumMap<>(Table.class);
        for (Table table : Table.values()) {
            result.put(table, new LinkedHashMap<>());
        }
        for (var client : Json.obj(root.get("clients")).values()) {
            put(result, Table.CLIENT, Json.obj(client));
        }
        for (var product : Json.obj(root.get("products")).values()) {
            put(result, Table.PRODUCT, Json.obj(product));
        }
        for (var lot : Json.arr(root.get("stock_lots"))) {
            put(result, Table.LOT, Json.obj(lot));
        }
        for (var value : Json.obj(root.get("orders")).values()) {
            var order = Json.obj(value);
            Object orderId = order.get("order_id");
            put(result, Table.ORDER, order);
            int position = 0;
            for (Object event : Json.arr(order.get("history"))) {
                put(result, Table.HISTORY, Map.of("order_id", orderId, "event_no", ++position,
                        "event_description", event));
            }
            putPicks(result, Table.PICK, orderId, Json.arr(order.get("picks")));
        }
        putNumbered(result, Table.ITEM, "line_no", Json.arr(root.get("order_items")));
        for (var value : Json.obj(root.get("shipments")).values()) {
            var shipment = Json.obj(value);
            put(result, Table.SHIPMENT, shipment);
            putPicks(result, Table.SHIPMENT_LINE, shipment.get("shipment_id"), Json.arr(shipment.get("lines")));
        }
        for (var delivery : Json.obj(root.get("deliveries")).values()) {
            put(result, Table.DELIVERY, Json.obj(delivery));
        }
        putNumbered(result, Table.MESSAGE, "message_no", Json.arr(root.get("messages")));
        return result;
    }

    private static void putNumbered(Map<Table, Map<List<Object>, List<Object>>> result,
                                    Table table, String number, List<Object> values) {
        Map<String, Integer> positions = new LinkedHashMap<>();
        for (Object value : values) {
            var row = new LinkedHashMap<>(Json.obj(value));
            row.put(number, positions.merge(id(row, "order_id"), 1, Integer::sum));
            put(result, table, row);
        }
    }

    private static void putPicks(Map<Table, Map<List<Object>, List<Object>>> result,
                                 Table table, Object owner, List<Object> picks) {
        int position = 0;
        for (Object value : picks) {
            var pick = Json.obj(value);
            put(result, table, Map.of(table.key.get(0), owner, "line_no", ++position,
                    "lot_id", pick.get("lot_id"), "qty", pick.get("qty")));
        }
    }

    private static void put(Map<Table, Map<List<Object>, List<Object>>> result, Table table,
                            Map<String, Object> values) {
        List<Object> row = new ArrayList<>();
        for (String column : table.columns) {
            Object value = switch (column) {
                case "price_cents" -> Json.decimal(values.get("price")).movePointRight(2).longValueExact();
                case "created", "received", "ready_date", "planned_date", "date" -> {
                    String date = Json.str(values.get(column));
                    yield date == null ? null : LocalDate.parse(date);
                }
                default -> values.get(column);
            };
            row.add(value instanceof Number number ? number.longValue() : value);
        }
        result.get(table).put(table.key(row), row);
    }
}
