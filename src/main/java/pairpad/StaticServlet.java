package pairpad;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

/** Serves the web page. Only the files listed here can be read. */
public class StaticServlet extends HttpServlet {
    private static final Map<String, String> FILES = Map.of(
            "/index.html", "text/html",
            "/app.js", "text/javascript",
            "/merge.js", "text/javascript",
            "/style.css", "text/css",
            "/icon.svg", "image/svg+xml");

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getServletPath() + (request.getPathInfo() == null ? "" : request.getPathInfo());
        if (path.isEmpty() || path.equals("/")) {
            path = "/index.html";
        }
        String type = FILES.get(path);
        if (type == null) {
            response.sendError(404);
            return;
        }
        response.setContentType(type + ";charset=UTF-8");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'");
        try (InputStream in = StaticServlet.class.getResourceAsStream("/public" + path)) {
            in.transferTo(response.getOutputStream());
        }
    }
}
