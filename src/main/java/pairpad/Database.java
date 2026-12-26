package pairpad;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Owns the connection pool and creates the tables on first start. */
public final class Database implements AutoCloseable {
    private final HikariDataSource pool;

    public Database(String url, String user, String password) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(url);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(10);
        pool = new HikariDataSource(config);
        createTables();
    }

    public Connection connect() throws SQLException {
        return pool.getConnection();
    }

    private void createTables() {
        try (InputStream in = Database.class.getResourceAsStream("/schema.sql");
             Connection connection = connect();
             Statement statement = connection.createStatement()) {
            String schema = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            for (String sql : schema.split(";")) {
                if (!sql.isBlank()) {
                    statement.execute(sql);
                }
            }
        } catch (IOException | SQLException e) {
            throw new IllegalStateException("Could not create the database tables", e);
        }
    }

    @Override
    public void close() {
        pool.close();
    }
}
