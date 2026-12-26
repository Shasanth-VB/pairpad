package pairpad;

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Everything about rooms that lives in the database: members, access, code and chat. */
public class RoomStore {
    public static final Set<String> LANGUAGES = Set.of("java", "python", "javascript", "c", "c++");
    private static final String CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"; // no 0/O or 1/I/L
    private static final SecureRandom RANDOM = new SecureRandom();

    public record RoomSummary(String code, String name, String language, Access access) {
    }

    public record MemberRow(long userId, String username, Access access) {
    }

    public record Document(String content, long version) {
    }

    public record ChatMessage(String username, String text, long sentAt) {
    }

    private final Database db;

    public RoomStore(Database db) {
        this.db = db;
    }

    /** The room and its first member are saved together or not at all. */
    public Room create(User host, String name, String language) throws SQLException {
        name = name.strip();
        if (name.isEmpty() || name.length() > 60) {
            throw new ApiException(400, "Room name must be 1-60 characters.");
        }
        if (!LANGUAGES.contains(language)) {
            throw new ApiException(400, "Unknown language.");
        }
        try (Connection c = db.connect()) {
            c.setAutoCommit(false);
            try {
                String code = newCode();
                long id;
                try (PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO rooms (code, name, language, host_id, content) VALUES (?, ?, ?, ?, '')",
                        Statement.RETURN_GENERATED_KEYS)) {
                    ps.setString(1, code);
                    ps.setString(2, name);
                    ps.setString(3, language);
                    ps.setLong(4, host.id());
                    ps.executeUpdate();
                    try (ResultSet keys = ps.getGeneratedKeys()) {
                        keys.next();
                        id = keys.getLong(1);
                    }
                }
                insertMember(c, id, host.id(), Access.HOST);
                c.commit();
                return new Room(id, code, name, language, host.id());
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    /** New people start as read-only. Joining twice changes nothing. */
    public Room join(User user, String code) throws SQLException {
        Room room = find(code);
        try (Connection c = db.connect()) {
            insertMember(c, room.id(), user.id(), Access.READ);
        } catch (SQLIntegrityConstraintViolationException alreadyMember) {
            // Keep the access they already have.
        }
        return room;
    }

    private static void insertMember(Connection c, long roomId, long userId, Access access) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT INTO room_members (room_id, user_id, access_level) VALUES (?, ?, ?)")) {
            ps.setLong(1, roomId);
            ps.setLong(2, userId);
            ps.setString(3, access.name());
            ps.executeUpdate();
        }
    }

    public Room find(String code) throws SQLException {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT id, code, name, language, host_id FROM rooms WHERE code = ?")) {
            ps.setString(1, code.strip().toUpperCase());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ApiException(404, "No room has that code.");
                }
                return new Room(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5));
            }
        }
    }

    /** Non-members get the same answer as for a room that does not exist. */
    public Access requireMember(Room room, User user) throws SQLException {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT access_level FROM room_members WHERE room_id = ? AND user_id = ?")) {
            ps.setLong(1, room.id());
            ps.setLong(2, user.id());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new ApiException(404, "No room has that code.");
                }
                return Access.valueOf(rs.getString(1));
            }
        }
    }

    public void setAccess(Room room, User requester, long memberId, Access access) throws SQLException {
        if (room.hostId() != requester.id()) {
            throw new ApiException(403, "Only the host can change access.");
        }
        if (memberId == room.hostId() || access == Access.HOST) {
            throw new ApiException(400, "The host's access cannot be changed.");
        }
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "UPDATE room_members SET access_level = ? WHERE room_id = ? AND user_id = ?")) {
            ps.setString(1, access.name());
            ps.setLong(2, room.id());
            ps.setLong(3, memberId);
            if (ps.executeUpdate() == 0) {
                throw new ApiException(404, "That person is not in this room.");
            }
        }
    }

    public void leave(Room room, User user) throws SQLException {
        if (room.hostId() == user.id()) {
            throw new ApiException(400, "The host cannot leave. Disband the room instead.");
        }
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM room_members WHERE room_id = ? AND user_id = ?")) {
            ps.setLong(1, room.id());
            ps.setLong(2, user.id());
            ps.executeUpdate();
        }
    }

    /** Deletes the room, its chat and its members together or not at all. */
    public void disband(Room room, User requester) throws SQLException {
        if (room.hostId() != requester.id()) {
            throw new ApiException(403, "Only the host can disband the room.");
        }
        try (Connection c = db.connect()) {
            c.setAutoCommit(false);
            try {
                for (String sql : List.of("DELETE FROM messages WHERE room_id = ?",
                        "DELETE FROM room_members WHERE room_id = ?", "DELETE FROM rooms WHERE id = ?")) {
                    try (PreparedStatement ps = c.prepareStatement(sql)) {
                        ps.setLong(1, room.id());
                        ps.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    public List<RoomSummary> roomsOf(User user) throws SQLException {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT r.code, r.name, r.language, m.access_level FROM rooms r "
                        + "JOIN room_members m ON m.room_id = r.id WHERE m.user_id = ? ORDER BY r.id DESC")) {
            ps.setLong(1, user.id());
            try (ResultSet rs = ps.executeQuery()) {
                List<RoomSummary> rooms = new ArrayList<>();
                while (rs.next()) {
                    rooms.add(new RoomSummary(rs.getString(1), rs.getString(2), rs.getString(3),
                            Access.valueOf(rs.getString(4))));
                }
                return rooms;
            }
        }
    }

    public List<MemberRow> members(long roomId) throws SQLException {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT u.id, u.username, m.access_level FROM room_members m "
                        + "JOIN users u ON u.id = m.user_id WHERE m.room_id = ? ORDER BY m.joined_at, u.id")) {
            ps.setLong(1, roomId);
            try (ResultSet rs = ps.executeQuery()) {
                List<MemberRow> members = new ArrayList<>();
                while (rs.next()) {
                    members.add(new MemberRow(rs.getLong(1), rs.getString(2), Access.valueOf(rs.getString(3))));
                }
                return members;
            }
        }
    }

    public Document loadDocument(long roomId) throws SQLException {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT content, version FROM rooms WHERE id = ?")) {
            ps.setLong(1, roomId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new Document(rs.getString(1), rs.getLong(2));
            }
        }
    }

    /** Two servers may save the same room, so an older version never replaces a newer one. */
    public void saveDocument(long roomId, Document document) throws SQLException {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "UPDATE rooms SET content = ?, version = ? WHERE id = ? AND version < ?")) {
            ps.setString(1, document.content());
            ps.setLong(2, document.version());
            ps.setLong(3, roomId);
            ps.setLong(4, document.version());
            ps.executeUpdate();
        }
    }

    public ChatMessage addMessage(long roomId, User user, String text) throws SQLException {
        long now = System.currentTimeMillis();
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "INSERT INTO messages (room_id, user_id, body, sent_at) VALUES (?, ?, ?, ?)")) {
            ps.setLong(1, roomId);
            ps.setLong(2, user.id());
            ps.setString(3, text);
            ps.setLong(4, now);
            ps.executeUpdate();
        }
        return new ChatMessage(user.username(), text, now);
    }

    /** The latest 50 messages, oldest first. */
    public List<ChatMessage> recentMessages(long roomId) throws SQLException {
        try (Connection c = db.connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT u.username, m.body, m.sent_at FROM messages m JOIN users u ON u.id = m.user_id "
                        + "WHERE m.room_id = ? ORDER BY m.id DESC LIMIT 50")) {
            ps.setLong(1, roomId);
            try (ResultSet rs = ps.executeQuery()) {
                List<ChatMessage> messages = new ArrayList<>();
                while (rs.next()) {
                    messages.add(0, new ChatMessage(rs.getString(1), rs.getString(2), rs.getLong(3)));
                }
                return messages;
            }
        }
    }

    private static String newCode() {
        StringBuilder code = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            code.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        }
        return code.toString();
    }
}
