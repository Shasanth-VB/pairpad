package pairpad;

import org.mindrot.jbcrypt.BCrypt;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.regex.Pattern;

/** Accounts. Passwords are only ever stored as BCrypt hashes. */
public class UserStore {
    private static final Pattern USERNAME = Pattern.compile("[A-Za-z0-9_]{3,20}");
    private static final int BCRYPT_MAX_BYTES = 72;
    /** Checked when the username is unknown, so both cases take the same time. */
    private static final String DUMMY_HASH = BCrypt.hashpw("not-a-real-password", BCrypt.gensalt());

    private final Database db;

    public UserStore(Database db) {
        this.db = db;
    }

    public User register(String username, String password) throws SQLException {
        if (!USERNAME.matcher(username).matches()) {
            throw new ApiException(400, "Username must be 3-20 letters, numbers or underscores.");
        }
        if (password.length() < 8 || password.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES) {
            throw new ApiException(400, "Password must be 8-72 characters.");
        }
        String sql = "INSERT INTO users (username, password_hash) VALUES (?, ?)";
        try (Connection c = db.connect();
             PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, username);
            ps.setString(2, BCrypt.hashpw(password, BCrypt.gensalt()));
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                keys.next();
                return new User(keys.getLong(1), username);
            }
        } catch (SQLIntegrityConstraintViolationException e) {
            throw new ApiException(409, "That username is taken.");
        }
    }

    public User login(String username, String password) throws SQLException {
        String sql = "SELECT id, username, password_hash FROM users WHERE username = ?";
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, username);
            try (ResultSet rs = ps.executeQuery()) {
                boolean found = rs.next();
                String hash = found ? rs.getString("password_hash") : DUMMY_HASH;
                if (!BCrypt.checkpw(password, hash) || !found) {
                    throw new ApiException(401, "Wrong username or password.");
                }
                return new User(rs.getLong("id"), rs.getString("username"));
            }
        }
    }
}
