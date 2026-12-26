package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpSession;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/** /ws/rooms/{code}: live code and chat. Who you are comes from your login, never from the message. */
public class RoomSocket extends Endpoint {
    private static final Logger LOG = Logger.getLogger(RoomSocket.class.getName());

    private final RoomStore rooms;
    private final RoomHub hub;
    private Room room;
    private LiveRoom live;
    private Client client;

    RoomSocket(RoomStore rooms, RoomHub hub) {
        this.rooms = rooms;
        this.hub = hub;
    }

    @Override
    public void onOpen(Session socket, EndpointConfig config) {
        try {
            HttpSession login = (HttpSession) config.getUserProperties().get(Configurator.LOGIN);
            User user = login == null ? null : (User) login.getAttribute(ApiServlet.USER_KEY);
            if (user == null) {
                refuse(socket, "Please log in");
                return;
            }
            room = rooms.find(socket.getPathParameters().get("code"));
            Access access = rooms.requireMember(room, user);
            client = new Client(socket, user, login.getId(), access);
            socket.setMaxTextMessageBufferSize(LiveRoom.MAX_CODE_LENGTH * 2 + 1000);
            live = hub.enter(room, client);
            socket.addMessageHandler(String.class, (MessageHandler.Whole<String>) this::onMessage);
        } catch (ApiException | IllegalStateException e) {
            refuse(socket, "You cannot open this room");
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Could not open a room", e);
            refuse(socket, "Something went wrong");
        }
    }

    private void onMessage(String text) {
        try {
            JsonNode message = Json.parse(text);
            switch (Json.text(message, "type")) {
                case "edit" -> live.edit(client, message.path("baseVersion").asLong(-1), Json.text(message, "code"));
                case "chat" -> hub.chat(live, client.user, Json.text(message, "text"));
                default -> throw new ApiException(400, "Unknown message type.");
            }
        } catch (ApiException e) {
            client.send(Json.write(Map.of("type", "error", "message", e.getMessage())));
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Message failed", e);
            client.send(Json.write(Map.of("type", "error", "message", "Something went wrong.")));
        }
    }

    @Override
    public void onClose(Session socket, CloseReason reason) {
        if (live != null) {
            hub.exit(room, live, client);
        }
    }

    @Override
    public void onError(Session socket, Throwable error) {
        LOG.log(Level.FINE, "Socket error", error);
    }

    private static void refuse(Session socket, String reason) {
        try {
            socket.close(new CloseReason(CloseReason.CloseCodes.VIOLATED_POLICY, reason));
        } catch (Exception ignored) {
            // It is already gone.
        }
    }

    /** Hands the login over to the socket, and refuses connections started by other websites. */
    static class Configurator extends ServerEndpointConfig.Configurator {
        static final String LOGIN = "login";
        private final RoomStore rooms;
        private final RoomHub hub;

        Configurator(RoomStore rooms, RoomHub hub) {
            this.rooms = rooms;
            this.hub = hub;
        }

        @Override
        public <T> T getEndpointInstance(Class<T> type) {
            return type.cast(new RoomSocket(rooms, hub));
        }

        @Override
        public void modifyHandshake(ServerEndpointConfig config, HandshakeRequest request, HandshakeResponse response) {
            Object login = request.getHttpSession();
            if (login != null && sameSite(request)) {
                config.getUserProperties().put(LOGIN, login);
            } else {
                config.getUserProperties().remove(LOGIN);
            }
        }

        private static boolean sameSite(HandshakeRequest request) {
            String origin = first(request.getHeaders().get("origin"));
            String host = first(request.getHeaders().get("host"));
            try {
                return origin != null && host != null && host.equalsIgnoreCase(URI.create(origin).getAuthority());
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        private static String first(List<String> values) {
            return values == null || values.isEmpty() ? null : values.get(0);
        }
    }
}
