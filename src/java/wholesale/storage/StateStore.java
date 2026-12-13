package wholesale.storage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.Properties;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.function.Consumer;
import wholesale.model.ShopState;
import wholesale.util.Out;

public final class StateStore {
    private final Path scripts;
    private final StateRows rows = new StateRows();

    public StateStore(Path scripts) {
        this.scripts = scripts;
    }

    private Connection connect() throws SQLException {
        var env = System.getenv();
        String host = env.getOrDefault("PGHOST", "127.0.0.1");
        String port = env.getOrDefault("PGPORT", "5432");
        String database = env.getOrDefault("PGDATABASE", "wholesale");
        var properties = new Properties();
        properties.setProperty("user", env.getOrDefault("PGUSER", System.getProperty("user.name")));
        properties.setProperty("connectTimeout", "5");
        if (env.containsKey("PGPASSWORD")) {
            properties.setProperty("password", env.get("PGPASSWORD"));
        }
        if (env.containsKey("PGSSLMODE")) {
            properties.setProperty("sslmode", env.get("PGSSLMODE"));
        }
        properties.setProperty("currentSchema", env.getOrDefault("WHOLESALE_SCHEMA", "public"));
        return DriverManager.getConnection("jdbc:postgresql://" + host + ":" + port + "/" + database, properties);
    }

    public ShopState read() {
        return transaction(false, c -> ShopState.fromJson(rows.load(c)));
    }

    public void reset() {
        transaction(true, c -> {
            try (Statement statement = c.createStatement()) {
                statement.executeUpdate("DELETE FROM customer_order");
                statement.executeUpdate("DELETE FROM stock_lot");
                statement.executeUpdate("DELETE FROM product");
                statement.executeUpdate("DELETE FROM client");
                statement.execute(Files.readString(scripts.resolve("seed.sql"), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new SQLException("Не удалось прочитать seed.sql", e);
            }
            return null;
        });
    }

    public <R> R runLocked(StateAction<R> action) {
        ByteArrayOutputStream messages = new ByteArrayOutputStream();
        try (PrintStream staged = new PrintStream(messages, false, StandardCharsets.UTF_8)) {
            PrintStream previous = Out.redirect(staged);
            R result;
            try {
                result = transaction(true, connection -> {
                    var before = rows.load(connection);
                    ShopState state = ShopState.fromJson(before);
                    R value = action.apply(state);
                    rows.saveChanges(connection, before, state.toJson());
                    return value;
                });
            } finally {
                Out.redirect(previous);
            }
            Out.print(messages.toString(StandardCharsets.UTF_8));
            return result;
        }
    }

    public void runLockedVoid(Consumer<ShopState> action) {
        runLocked(state -> {
            action.accept(state);
            return null;
        });
    }

    @FunctionalInterface
    private interface Transaction<R> {
        R run(Connection connection) throws SQLException;
    }

    private <R> R transaction(boolean write, Transaction<R> operation) {
        try (Connection connection = connect()) {
            if (!write) {
                connection.setReadOnly(true);
                connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            }
            connection.setAutoCommit(false);
            try {
                if (write) {
                    try (Statement lock = connection.createStatement()) {
                        lock.execute("SET LOCAL lock_timeout = '5s'");
                        lock.execute("LOCK TABLE customer_order IN SHARE ROW EXCLUSIVE MODE");
                    }
                }
                R result = operation.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Ошибка PostgreSQL [" + e.getSQLState() + "]: " + e.getMessage(), e);
        }
    }
}
