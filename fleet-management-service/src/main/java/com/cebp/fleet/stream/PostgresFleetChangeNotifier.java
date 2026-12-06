package com.cebp.fleet.stream;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.stereotype.Component;

/**
 * Postgres LISTEN/NOTIFY transport. A trigger on the vehicles table (migration V6) calls pg_notify
 * inside the writing transaction, so Postgres delivers the notification only if the transaction
 * commits, and in commit order. The payload is only the vehicle id.
 *
 * One dedicated connection per instance, deliberately outside the Hikari pool (a LISTEN connection
 * must never be handed back to the pool). Notifications are lost while it is down, so every
 * successful (re)connect tells the listener to ask clients to resynchronise.
 */
@Component
@ConditionalOnProperty(name = "fleet.stream.enabled", havingValue = "true", matchIfMissing = true)
public class PostgresFleetChangeNotifier implements FleetChangeNotifier {
    static final String CHANNEL = "fleet_vehicle_changed";
    static final String APPLICATION_NAME = "fleet-change-listener";

    private static final Logger log = LoggerFactory.getLogger(PostgresFleetChangeNotifier.class);
    private static final long INITIAL_BACKOFF_MS = 1_000;
    private static final long MAX_BACKOFF_MS = 30_000;
    private static final long KEEPALIVE_NANOS = 10_000_000_000L;

    private final String url;
    private final String user;
    private final String password;

    private volatile boolean running;
    private volatile Connection connection;
    private Thread thread;

    @Autowired
    public PostgresFleetChangeNotifier(DataSourceProperties properties) {
        this(properties.determineUrl(), properties.determineUsername(), properties.determinePassword());
    }

    public PostgresFleetChangeNotifier(String url, String user, String password) {
        this.url = url;
        this.user = user;
        this.password = password;
    }

    @Override
    public synchronized void start(Listener listener) {
        if (running) return;
        running = true;
        thread = new Thread(() -> listen(listener), APPLICATION_NAME);
        thread.setDaemon(true);
        thread.start();
    }

    @Override
    public synchronized void stop() {
        running = false;
        Connection current = connection;
        if (current != null) {
            try {
                current.close();
            } catch (SQLException ignored) {
                // closing only to wake the listener thread
            }
        }
        if (thread != null) thread.interrupt();
    }

    private void listen(Listener listener) {
        long backoff = INITIAL_BACKOFF_MS;
        while (running) {
            try (Connection c = open()) {
                connection = c;
                try (Statement st = c.createStatement()) {
                    st.execute("LISTEN " + CHANNEL);
                }
                PGConnection pg = c.unwrap(PGConnection.class);
                backoff = INITIAL_BACKOFF_MS;
                log.info("Listening for vehicle changes on channel {}", CHANNEL);
                listener.resyncNeeded();   // anything committed while we were not listening was missed

                long lastCheck = System.nanoTime();
                while (running) {
                    PGNotification[] received = pg.getNotifications(1_000);
                    if (received != null) {
                        for (PGNotification n : received) listener.vehicleChanged(n.getParameter());
                    }
                    if (System.nanoTime() - lastCheck > KEEPALIVE_NANOS) {
                        if (!c.isValid(2)) throw new SQLException("Listener connection is no longer valid");
                        lastCheck = System.nanoTime();
                    }
                }
            } catch (SQLException | RuntimeException e) {
                if (running) log.warn("Vehicle change listener lost its connection, retrying in {} ms: {}", backoff, e.toString());
            } finally {
                connection = null;
            }
            if (!running) return;
            try {
                Thread.sleep(backoff);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
        }
    }

    private Connection open() throws SQLException {
        Properties props = new Properties();
        props.setProperty("user", user);
        if (password != null) props.setProperty("password", password);
        props.setProperty("ApplicationName", APPLICATION_NAME);
        props.setProperty("connectTimeout", "5");
        props.setProperty("tcpKeepAlive", "true");
        return DriverManager.getConnection(url, props);
    }
}
