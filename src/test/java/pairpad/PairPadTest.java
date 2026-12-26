package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Starts the real server and talks to it the way browsers do. */
class PairPadTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private HttpServer fakeRunner;
    private String dbUrl;
    private App app;

    @BeforeEach
    void start() throws Exception {
        fakeRunner = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        fakeRunner.createContext("/run", exchange -> {
            JsonNode sent = JSON.readTree(exchange.getRequestBody());
            String output = sent.get("language").asText() + ":" + sent.get("stdin").asText();
            byte[] reply = ("{\"run\":{\"code\":0,\"output\":\"" + output + "\"}}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        fakeRunner.start();
        // Uses a real MySQL when TEST_DB_URL is set (as on GitHub), otherwise an in-memory database.
        dbUrl = System.getenv().getOrDefault("TEST_DB_URL",
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        startApp();
    }

    private void startApp() throws Exception {
        app = newServer();
    }

    /** Also uses Redis when TEST_REDIS_URL is set (as on GitHub). */
    private App newServer() throws Exception {
        App server = new App(new Config(0, dbUrl, System.getenv().getOrDefault("TEST_DB_USER", "sa"),
                System.getenv().getOrDefault("TEST_DB_PASSWORD", ""),
                System.getenv().getOrDefault("TEST_REDIS_URL", ""),
                "http://localhost:" + fakeRunner.getAddress().getPort() + "/run", false));
        server.start();
        return server;
    }

    @AfterEach
    void stop() throws Exception {
        app.close();
        fakeRunner.stop(0);
    }

    @Test
    void passwordsAreStoredAsHashes() throws Exception {
        Person ana = new Person("ana");
        try (Database db = new Database(dbUrl, System.getenv().getOrDefault("TEST_DB_USER", "sa"),
                System.getenv().getOrDefault("TEST_DB_PASSWORD", ""));
             Connection c = db.connect();
             ResultSet rs = c.createStatement().executeQuery(
                     "SELECT password_hash FROM users WHERE username = '" + ana.name + "'")) {
            assertTrue(rs.next());
            assertTrue(rs.getString(1).startsWith("$2a$"));
        }
    }

    @Test
    void repeatedWrongPasswordsAreBlocked() throws Exception {
        Person ana = new Person("ana");
        String wrong = "{\"username\":\"" + ana.name + "\",\"password\":\"wrong-password\"}";
        for (int i = 0; i < 5; i++) {
            assertEquals(401, ana.call("POST", "/auth/login", wrong).statusCode());
        }
        assertEquals(429, ana.call("POST", "/auth/login", wrong).statusCode());
    }

    @Test
    void requestsFromOtherWebsitesAreRefused() throws Exception {
        Person ana = new Person("ana");
        HttpRequest form = HttpRequest.newBuilder(URI.create(ana.base + "/api/rooms"))
                .header("Content-Type", "text/plain")
                .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"x\",\"language\":\"java\"}")).build();
        assertEquals(415, ana.http.send(form, HttpResponse.BodyHandlers.ofString()).statusCode());

        String code = ana.createRoom();
        Socket fromElsewhere = ana.open(code, "http://evil.example");
        assertEquals(1008, fromElsewhere.closed.get(5, TimeUnit.SECONDS));
    }

    @Test
    void strangersCannotOpenOrRunARoom() throws Exception {
        String code = new Person("host").createRoom();
        Person stranger = new Person("eve");
        assertEquals(1008, stranger.open(code).closed.get(5, TimeUnit.SECONDS));
        assertEquals(404, stranger.call("POST", "/rooms/" + code + "/run",
                "{\"code\":\"\",\"stdin\":\"\"}").statusCode());
    }

    @Test
    void readersCannotEditUntilTheHostAllowsIt() throws Exception {
        Person host = new Person("host");
        Person guest = new Person("guest");
        String code = host.createRoom();
        guest.join(code);
        Socket hostTab = host.open(code);
        Socket guestTab = guest.open(code);
        hostTab.next("welcome");
        guestTab.next("welcome");

        guestTab.edit(0, "sneaky");
        assertEquals("", guestTab.next("denied").get("code").asText());

        assertEquals(403, guest.setAccess(code, guest.id, "EDIT"));
        assertEquals(200, host.setAccess(code, guest.id, "EDIT"));
        guestTab.edit(0, "allowed");
        assertEquals(1, guestTab.next("accepted").get("version").asLong());
        JsonNode update = hostTab.next("code");
        assertEquals("allowed", update.get("code").asText());
        assertEquals(guest.name, update.get("by").asText());

        assertEquals(200, host.setAccess(code, guest.id, "READ"));
        guestTab.edit(1, "too late");
        assertEquals("allowed", guestTab.next("denied").get("code").asText());
    }

    @Test
    void anEditBasedOnOldCodeIsRefused() throws Exception {
        Person host = new Person("host");
        String code = host.createRoom();
        Socket first = host.open(code);
        Socket second = host.open(code);
        first.next("welcome");
        second.next("welcome");
        first.edit(0, "first");
        first.next("accepted");
        second.next("code");
        second.edit(0, "would wipe out the first edit");
        assertNotNull(second.next("stale"));
        second.edit(1, "first and second");
        assertEquals(2, second.next("accepted").get("version").asLong());
        assertEquals("first and second", first.next("code").get("code").asText());
    }

    @Test
    void codeAndChatSurviveARestart() throws Exception {
        Person host = new Person("host");
        String code = host.createRoom();
        Socket tab = host.open(code);
        tab.next("welcome");
        tab.edit(0, "print('வணக்கம்')");
        tab.next("accepted");
        tab.send("{\"type\":\"chat\",\"text\":\"hello\"}");
        assertEquals(host.name, tab.next("chat").get("message").get("username").asText());

        app.close();
        startApp();
        host.base = "http://localhost:" + app.port();
        assertEquals(200, host.call("POST", "/auth/login", host.credentials()).statusCode());
        JsonNode welcome = host.open(code).next("welcome");
        assertEquals("print('வணக்கம்')", welcome.get("code").asText());
        assertEquals("hello", welcome.get("chat").get(0).get("text").asText());
    }

    @Test
    void peopleOnTwoServersShareOneRoom() throws Exception {
        assumeTrue(System.getenv("TEST_REDIS_URL") != null, "Needs Redis");
        Person host = new Person("host");
        Person guest = new Person("guest");
        String code = host.createRoom();
        guest.join(code);
        try (App second = newServer()) {
            guest.base = "http://localhost:" + second.port();
            guest.cookies.getCookieStore().removeAll();
            assertEquals(200, guest.call("POST", "/auth/login", guest.credentials()).statusCode());
            Socket hostTab = host.open(code);
            hostTab.next("welcome");
            Socket guestTab = guest.open(code);
            guestTab.next("welcome");

            host.setAccess(code, guest.id, "EDIT");
            guestTab.waitForAccess(guest.id, "EDIT");

            // Both edit version 0 at the same moment. Exactly one may win.
            hostTab.edit(0, "from host");
            guestTab.edit(0, "from guest");
            JsonNode hostAnswer = hostTab.nextOf("accepted", "stale");
            JsonNode guestAnswer = guestTab.nextOf("accepted", "stale");
            assertNotEquals(hostAnswer.get("type"), guestAnswer.get("type"));

            hostTab.edit(1, "second edit");
            JsonNode update;
            do {
                update = guestTab.next("code");
            } while (update.get("version").asLong() < 2);
            assertEquals("second edit", update.get("code").asText());

            guestTab.send("{\"type\":\"chat\",\"text\":\"hi from server two\"}");
            assertEquals("hi from server two", hostTab.next("chat").get("message").get("text").asText());

            assertEquals(200, host.call("DELETE", "/rooms/" + code, "{}").statusCode());
            assertEquals(1000, guestTab.closed.get(5, TimeUnit.SECONDS));
        }
    }

    @Test
    void runSendsLanguageAndInput() throws Exception {
        Person host = new Person("host");
        String code = host.createRoom();
        HttpResponse<String> result = host.call("POST", "/rooms/" + code + "/run",
                "{\"code\":\"x\",\"stdin\":\"42\"}");
        assertEquals("python:42", JSON.readTree(result.body()).get("output").asText());
    }

    @Test
    void pressingRunTooOftenIsRefused() throws Exception {
        Person host = new Person("host");
        String code = host.createRoom();
        String run = "{\"code\":\"x\",\"stdin\":\"\"}";
        for (int i = 0; i < 10; i++) {
            assertEquals(200, host.call("POST", "/rooms/" + code + "/run", run).statusCode());
        }
        assertEquals(429, host.call("POST", "/rooms/" + code + "/run", run).statusCode());
    }

    @Test
    void leavingLoggingOutAndDisbandingCloseTheRightTabs() throws Exception {
        Person host = new Person("host");
        Person guest = new Person("guest");
        String code = host.createRoom();
        guest.join(code);
        Socket guestTab = guest.open(code);
        guestTab.next("welcome");
        assertEquals(200, guest.call("POST", "/rooms/" + code + "/leave", "{}").statusCode());
        assertEquals(1000, guestTab.closed.get(5, TimeUnit.SECONDS));
        assertEquals(400, host.call("POST", "/rooms/" + code + "/leave", "{}").statusCode());

        guest.join(code);
        assertEquals(403, guest.call("DELETE", "/rooms/" + code, "{}").statusCode());
        Socket second = guest.open(code);
        second.next("welcome");
        guest.call("POST", "/auth/logout", "{}");
        assertEquals(1000, second.closed.get(5, TimeUnit.SECONDS));

        Socket hostTab = host.open(code);
        hostTab.next("welcome");
        assertFalse(hostTab.closed.isDone());
        assertEquals(200, host.call("DELETE", "/rooms/" + code, "{}").statusCode());
        assertEquals(1000, hostTab.closed.get(5, TimeUnit.SECONDS));
        assertEquals(404, host.call("POST", "/rooms/" + code + "/join", "{}").statusCode());
    }

    /** One user with their own cookies. */
    private class Person {
        final CookieManager cookies = new CookieManager();
        final HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();
        final String name;
        final long id;
        String base = "http://localhost:" + app.port();

        Person(String prefix) throws Exception {
            name = prefix + "_" + UUID.randomUUID().toString().substring(0, 8);
            HttpResponse<String> response = call("POST", "/auth/register", credentials());
            assertEquals(200, response.statusCode(), response.body());
            id = JSON.readTree(response.body()).get("id").asLong();
        }

        String credentials() {
            return "{\"username\":\"" + name + "\",\"password\":\"correct-horse\"}";
        }

        HttpResponse<String> call(String method, String path, String body) throws Exception {
            return http.send(HttpRequest.newBuilder(URI.create(base + "/api" + path))
                    .header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        String createRoom() throws Exception {
            HttpResponse<String> response = call("POST", "/rooms", "{\"name\":\"Test\",\"language\":\"python\"}");
            return JSON.readTree(response.body()).get("code").asText();
        }

        void join(String code) throws Exception {
            assertEquals(200, call("POST", "/rooms/" + code + "/join", "{}").statusCode());
        }

        int setAccess(String code, long userId, String access) throws Exception {
            return call("PUT", "/rooms/" + code + "/members/" + userId, "{\"access\":\"" + access + "\"}").statusCode();
        }

        Socket open(String code) throws Exception {
            return open(code, base);
        }

        Socket open(String code, String origin) throws Exception {
            Socket socket = new Socket();
            socket.socket = http.newWebSocketBuilder().header("Origin", origin)
                    .buildAsync(URI.create(base.replace("http", "ws") + "/ws/rooms/" + code), socket)
                    .get(5, TimeUnit.SECONDS);
            return socket;
        }
    }

    /** One open browser tab. */
    private static class Socket implements WebSocket.Listener {
        final BlockingQueue<JsonNode> inbox = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        private final StringBuilder partial = new StringBuilder();
        WebSocket socket;

        void send(String text) throws Exception {
            socket.sendText(text, true).get(5, TimeUnit.SECONDS);
        }

        void edit(long baseVersion, String code) throws Exception {
            send(JSON.writeValueAsString(java.util.Map.of("type", "edit", "baseVersion", baseVersion, "code", code)));
        }

        /** Waits for a message of this type, skipping others. */
        JsonNode next(String type) throws Exception {
            return nextOf(type);
        }

        void waitForAccess(long userId, String access) throws Exception {
            while (true) {
                for (JsonNode member : next("members").get("members")) {
                    if (member.get("userId").asLong() == userId && member.get("access").asText().equals(access)) {
                        return;
                    }
                }
            }
        }

        JsonNode nextOf(String... types) throws Exception {
            while (true) {
                JsonNode message = inbox.poll(5, TimeUnit.SECONDS);
                assertNotNull(message, "No " + String.join(" or ", types) + " message arrived");
                if (Arrays.asList(types).contains(message.get("type").asText())) {
                    return message;
                }
            }
        }

        @Override
        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                try {
                    inbox.add(JSON.readTree(partial.toString()));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                partial.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            closed.complete(status);
            return null;
        }
    }
}
