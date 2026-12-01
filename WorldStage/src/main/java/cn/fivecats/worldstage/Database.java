package cn.fivecats.worldstage;

import java.sql.*;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.*;

/** A short-lived transaction per work item, serialized across servers by one database lock row. */
public final class Database implements AutoCloseable {
    @FunctionalInterface public interface Work<T> { T run(Connection c) throws Exception; }

    private final String url;
    private final Properties properties = new Properties();
    private final boolean sqlite;
    private final ExecutorService executor;
    private volatile Thread worker;
    private Connection connection;
    private boolean closed;

    public Database(String url, String user, String password) {
        this.url = Objects.requireNonNull(url);
        sqlite = url.startsWith("jdbc:sqlite:");
        if (!sqlite && !url.startsWith("jdbc:mysql:")) {
            throw new IllegalArgumentException("需要 SQLite 或 MySQL JDBC 地址");
        }
        if (!sqlite) {
            properties.setProperty("user", Objects.requireNonNullElse(user, ""));
            properties.setProperty("password", Objects.requireNonNullElse(password, ""));
            properties.setProperty("connectTimeout", "7000");
            properties.setProperty("socketTimeout", "60000");
            properties.setProperty("useCursorFetch", "true");
        }
        executor = Executors.newSingleThreadExecutor(job -> {
            worker = new Thread(job, "WorldStage-database");
            worker.setDaemon(true);
            return worker;
        });
    }

    public synchronized <T> CompletableFuture<T> submit(Work<T> work) {
        Objects.requireNonNull(work);
        if (closed) return CompletableFuture.failedFuture(new IllegalStateException("数据库已关闭"));
        var result = new CompletableFuture<T>();
        executor.execute(() -> {
            try {
                Connection c = connection();
                try {
                    // Take the write lock before the first snapshot read. SQLite can upgrade
                    // a deferred read transaction only until another writer changes its snapshot.
                    try (Statement lock = c.createStatement()) {
                        lock.executeUpdate("UPDATE ws_storage_gate SET id=id WHERE id=1");
                    }
                    T value = work.run(c);
                    c.commit();
                    result.complete(value);
                } catch (Throwable failure) {
                    try {
                        c.rollback();
                    } catch (SQLException rollbackError) {
                        failure.addSuppressed(rollbackError);
                        disconnect();
                    }
                    if (failure instanceof SQLException sql && sql.getSQLState() != null
                            && sql.getSQLState().startsWith("08")) disconnect();
                    result.completeExceptionally(failure);
                }
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
        });
        return result;
    }

    private Connection connection() throws SQLException, ClassNotFoundException {
        if (connection != null && !connection.isClosed()) return connection;
        Class.forName(sqlite ? "org.sqlite.JDBC" : "com.mysql.cj.jdbc.Driver");
        Connection c = DriverManager.getConnection(url, properties);
        try (Statement s = c.createStatement()) {
            if (sqlite) {
                s.execute("PRAGMA busy_timeout=15000");
                s.execute("PRAGMA journal_mode=WAL");
                s.execute("PRAGMA synchronous=FULL");
            } else {
                s.execute("SET SESSION default_storage_engine=InnoDB");
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            }
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_storage_gate (id INTEGER PRIMARY KEY)");
            String insert = sqlite ? "INSERT OR IGNORE" : "INSERT IGNORE";
            s.executeUpdate(insert + " INTO ws_storage_gate (id) VALUES (1)");
            c.setAutoCommit(false);
            connection = c;
            return c;
        } catch (SQLException e) {
            try { c.close(); } catch (SQLException closeError) { e.addSuppressed(closeError); }
            throw e;
        }
    }

    private void disconnect() {
        if (connection == null) return;
        try { connection.close(); } catch (SQLException ignored) { /* Already disconnected. */ }
        connection = null;
    }

    @Override public void close() {
        synchronized (this) {
            if (!closed) {
                closed = true;
                executor.execute(this::disconnect);
                executor.shutdown();
            }
        }
        if (Thread.currentThread() == worker) return;
        boolean interrupted = false;
        for (;;) {
            try {
                if (executor.awaitTermination(1, TimeUnit.MINUTES)) break;
            } catch (InterruptedException ignored) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }
}
