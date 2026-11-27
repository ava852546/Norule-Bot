package com.norule.musicbot.domain.stats;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class MySqlMessageStatsRepositoryTest {
    @Test
    void failedSchemaCreationClosesEveryPhysicalConnection(@TempDir Path directory) throws Exception {
        // SQLite accepts the connection but rejects the MySQL-specific DDL.
        String url = "jdbc:stats-pool-test:" + directory.resolve("stats.db");
        var connections = new CopyOnWriteArrayList<Connection>();
        Driver driver = new Driver() {
            public boolean acceptsURL(String candidate) { return url.equals(candidate); }
            public Connection connect(String candidate, Properties settings) throws SQLException {
                if (!acceptsURL(candidate)) return null;
                Connection connection = DriverManager.getConnection("jdbc:sqlite:" + directory.resolve("stats.db"));
                connections.add(connection);
                return connection;
            }
            public DriverPropertyInfo[] getPropertyInfo(String candidate, Properties settings) { return new DriverPropertyInfo[0]; }
            public int getMajorVersion() { return 1; }
            public int getMinorVersion() { return 0; }
            public boolean jdbcCompliant() { return false; }
            public Logger getParentLogger() { return Logger.getGlobal(); }
        };
        DriverManager.registerDriver(driver);
        try {
            var error = assertThrows(IllegalStateException.class,
                    () -> new MySqlMessageStatsRepository(url, "", "", 2));
            assertInstanceOf(SQLException.class, error.getCause());
            assertFalse(connections.isEmpty());
            for (Connection connection : connections) assertTrue(connection.isClosed());
        } finally {
            DriverManager.deregisterDriver(driver);
            for (Connection connection : connections) connection.close();
        }
    }
}
