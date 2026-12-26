package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import java.util.Locale;
import java.util.Map;

/** /api/auth: register, login, logout, me. */
public class AuthServlet extends ApiServlet {
    private final transient UserStore users;
    private final transient RoomHub hub;
    private final transient LoginLimiter limiter = new LoginLimiter();

    public AuthServlet(UserStore users, RoomHub hub) {
        this.users = users;
        this.hub = hub;
    }

    @Override
    Object handle(String method, String path, HttpServletRequest request) throws Exception {
        return switch (method + " " + path) {
            case "GET /me" -> requireUser(request);
            case "POST /register" -> {
                JsonNode body = body(request);
                yield startSession(request, users.register(Json.text(body, "username"), Json.text(body, "password")));
            }
            case "POST /login" -> startSession(request, login(request));
            case "POST /logout" -> logout(request);
            default -> throw new ApiException(404, "Not found.");
        };
    }

    private User login(HttpServletRequest request) throws Exception {
        JsonNode body = body(request);
        String username = Json.text(body, "username");
        String key = username.toLowerCase(Locale.ROOT) + "|" + request.getRemoteAddr();
        limiter.check(key);
        try {
            User user = users.login(username, Json.text(body, "password"));
            limiter.succeeded(key);
            return user;
        } catch (ApiException e) {
            if (e.status == 401) {
                limiter.failed(key);
            }
            throw e;
        }
    }

    /** A new session id on login stops session fixation. */
    private static User startSession(HttpServletRequest request, User user) {
        HttpSession old = request.getSession(false);
        if (old != null) {
            old.invalidate();
        }
        request.getSession(true).setAttribute(USER_KEY, user);
        return user;
    }

    private Object logout(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            hub.disconnectLogin(session.getId());
            session.invalidate();
        }
        return Map.of("ok", true);
    }
}
