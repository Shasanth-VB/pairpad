package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Shared plumbing: JSON in, JSON out, and errors turned into the right HTTP status. */
abstract class ApiServlet extends HttpServlet {
    static final String USER_KEY = "user";
    private static final int MAX_BODY_BYTES = 1_000_000;
    private static final Logger LOG = Logger.getLogger(ApiServlet.class.getName());

    /** Returns the object to send back as JSON. */
    abstract Object handle(String method, String path, HttpServletRequest request) throws Exception;

    @Override
    protected void service(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        try {
            String path = request.getPathInfo() == null ? "/" : request.getPathInfo();
            requireJson(request);
            response.getWriter().write(Json.write(handle(request.getMethod(), path, request)));
        } catch (ApiException e) {
            response.setStatus(e.status);
            response.getWriter().write(Json.write(Map.of("error", e.getMessage())));
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Request failed", e);
            response.setStatus(500);
            response.getWriter().write(Json.write(Map.of("error", "Something went wrong. Please try again.")));
        }
    }

    /** A form on another website cannot send this content type, which blocks forged requests. */
    private static void requireJson(HttpServletRequest request) {
        String type = request.getContentType();
        if (!request.getMethod().equals("GET") && (type == null || !type.startsWith("application/json"))) {
            throw new ApiException(415, "Send JSON.");
        }
    }

    static JsonNode body(HttpServletRequest request) throws IOException {
        byte[] bytes = request.getInputStream().readNBytes(MAX_BODY_BYTES + 1);
        if (bytes.length > MAX_BODY_BYTES) {
            throw new ApiException(413, "That request is too large.");
        }
        return Json.parse(new String(bytes, StandardCharsets.UTF_8));
    }

    static User requireUser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        User user = session == null ? null : (User) session.getAttribute(USER_KEY);
        if (user == null) {
            throw new ApiException(401, "Please log in.");
        }
        return user;
    }
}
