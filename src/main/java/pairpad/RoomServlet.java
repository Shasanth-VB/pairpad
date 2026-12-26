package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Map;

/**
 * /api/rooms
 *   GET    /                      my rooms
 *   POST   /                      create a room
 *   POST   /{code}/join           join with a code
 *   POST   /{code}/leave          leave the room
 *   PUT    /{code}/members/{id}   host changes someone's access
 *   POST   /{code}/run            run the code
 *   DELETE /{code}                host disbands the room
 */
public class RoomServlet extends ApiServlet {
    private final transient RoomStore rooms;
    private final transient RoomHub hub;
    private final transient CodeRunner runner;
    private final transient RunLimiter runLimiter = new RunLimiter();

    public RoomServlet(RoomStore rooms, RoomHub hub, CodeRunner runner) {
        this.rooms = rooms;
        this.hub = hub;
        this.runner = runner;
    }

    @Override
    Object handle(String method, String path, HttpServletRequest request) throws Exception {
        User user = requireUser(request);
        String[] parts = path.substring(1).split("/");
        if (parts[0].isEmpty()) {
            return switch (method) {
                case "GET" -> rooms.roomsOf(user);
                case "POST" -> {
                    JsonNode body = body(request);
                    yield rooms.create(user, Json.text(body, "name"), Json.text(body, "language"));
                }
                default -> throw notFound();
            };
        }
        String action = parts.length > 1 ? parts[1] : "";
        if (method.equals("POST") && action.equals("join")) {
            Room room = rooms.join(user, parts[0]);
            hub.membersChanged(room.code());
            return room;
        }
        Room room = rooms.find(parts[0]);
        rooms.requireMember(room, user);
        return switch (method + " " + action) {
            case "POST leave" -> {
                rooms.leave(room, user);
                hub.removeUser(room.code(), user.id());
                yield Map.of("ok", true);
            }
            case "PUT members" -> {
                Access access = parseAccess(Json.text(body(request), "access"));
                rooms.setAccess(room, user, parseId(parts), access);
                hub.membersChanged(room.code());
                yield Map.of("ok", true);
            }
            case "POST run" -> {
                runLimiter.take(user.id());
                JsonNode body = body(request);
                yield Map.of("output", runner.run(room.language(), Json.text(body, "code"), Json.text(body, "stdin")));
            }
            case "DELETE " -> {
                rooms.disband(room, user);
                hub.closeRoom(room.code());
                yield Map.of("ok", true);
            }
            default -> throw notFound();
        };
    }

    private static Access parseAccess(String value) {
        try {
            return Access.valueOf(value);
        } catch (IllegalArgumentException e) {
            throw new ApiException(400, "Access must be EDIT or READ.");
        }
    }

    private static long parseId(String[] parts) {
        try {
            return Long.parseLong(parts[2]);
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            throw notFound();
        }
    }

    private static ApiException notFound() {
        return new ApiException(404, "Not found.");
    }
}
