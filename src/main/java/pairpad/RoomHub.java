package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import pairpad.LiveStore.EditResult;
import pairpad.RoomStore.ChatMessage;
import pairpad.RoomStore.Document;
import pairpad.RoomStore.MemberRow;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Connects people's tabs to the live code. Edits go to the LiveStore, which decides if they are
 * accepted. Accepted edits come back through onEvent, on this server and on every other one.
 */
public class RoomHub implements AutoCloseable {
    static final int MAX_CODE_LENGTH = 200_000;
    private static final Logger LOG = Logger.getLogger(RoomHub.class.getName());
    private static final int SAVE_SECONDS = 3;

    private final RoomStore rooms;
    private final LiveStore store;
    private final Map<String, LiveRoom> open = new ConcurrentHashMap<>();
    private final ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor();

    RoomHub(RoomStore rooms, LiveStore store) {
        this.rooms = rooms;
        this.store = store;
        store.start(this::onEvent, this::catchUp);
        saver.scheduleWithFixedDelay(this::everyFewSeconds, SAVE_SECONDS, SAVE_SECONDS, TimeUnit.SECONDS);
    }

    // ---------- people coming and going ----------

    synchronized LiveRoom enter(Room room, Client client) throws SQLException {
        Document saved = rooms.loadDocument(room.id());
        LiveRoom live = open.computeIfAbsent(room.code(), code -> new LiveRoom(room, saved));
        // Added before reading the code, so no edit can slip in between and be missed.
        live.add(client);
        try {
            Document current = store.open(room.code(), saved);
            live.remember(current);
            store.online(room.code(), client.id, client.user.id());
            client.send(Json.write(Map.of("type", "welcome", "userId", client.user.id(), "code", current.content(),
                    "version", current.version(), "chat", rooms.recentMessages(room.id()))));
            membersChanged(room.code());
            return live;
        } catch (SQLException | RuntimeException e) {
            live.remove(client);
            throw e;
        }
    }

    synchronized void exit(LiveRoom live, Client client) {
        boolean lastOneHere = live.remove(client);
        store.offline(live.code, client.id);
        if (lastOneHere) {
            closeIfSaved(live);
        }
        membersChanged(live.code);
    }

    /** Keeps the room open if saving failed, so the next save can try again. */
    private synchronized void closeIfSaved(LiveRoom live) {
        if (live.isEmpty() && open.get(live.code) == live && save(live)) {
            open.remove(live.code);
            store.release(live.code);
        }
    }

    // ---------- code and chat ----------

    void edit(LiveRoom live, Client author, long baseVersion, String content) throws SQLException {
        if (!author.access.canEdit()) {
            Document latest = live.latest();
            author.send(Json.write(Map.of("type", "denied", "code", latest.content(), "version", latest.version())));
            return;
        }
        if (content.length() > MAX_CODE_LENGTH) {
            throw new ApiException(400, "This file is too long to share.");
        }
        EditResult result = store.edit(live.code, baseVersion, content, author.id, author.user.username());
        if (result == EditResult.MISSING) {
            // Redis forgot this room after a quiet day. Put it back, and let the browser try again.
            store.open(live.code, rooms.loadDocument(live.roomId));
        }
        if (result != EditResult.ACCEPTED) {
            author.send(Json.write(Map.of("type", "stale")));
        }
    }

    void chat(LiveRoom live, User user, String text) throws SQLException {
        String message = text.strip();
        if (message.isEmpty() || message.length() > 1000) {
            throw new ApiException(400, "Messages must be 1-1000 characters.");
        }
        ChatMessage saved = rooms.addMessage(live.roomId, user, message);
        live.broadcast(Map.of("type", "chat", "message", saved));
        store.publish(Map.of("type", "chat", "roomCode", live.code, "message", saved));
    }

    // ---------- changes to the room, done here first and then told to the other servers ----------

    void membersChanged(String roomCode) {
        refreshMembers(roomCode);
        store.publish(Map.of("type", "members", "roomCode", roomCode));
    }

    void removeUser(String roomCode, long userId) {
        closeTabs(roomCode, userId);
        store.publish(Map.of("type", "removed", "roomCode", roomCode, "userId", userId));
        membersChanged(roomCode);
    }

    void closeRoom(String roomCode) {
        closeEveryTab(roomCode);
        store.delete(roomCode);
        store.publish(Map.of("type", "disbanded", "roomCode", roomCode));
    }

    /** A login belongs to one server, so only this server's tabs need closing. */
    void disconnectLogin(String loginId) {
        for (LiveRoom live : open.values()) {
            live.clients().stream().filter(c -> c.loginId.equals(loginId)).forEach(c -> c.close("Logged out"));
        }
    }

    private void onEvent(JsonNode event) {
        String roomCode = event.path("roomCode").asText();
        LiveRoom live = open.get(roomCode);
        if (live == null) {
            return;
        }
        switch (event.path("type").asText()) {
            case "code" -> live.deliver(new Document(event.get("code").asText(), event.get("version").asLong()),
                    event.get("clientId").asText(), event.get("by").asText());
            case "chat" -> live.broadcast(Map.of("type", "chat", "message", event.get("message")));
            case "members" -> refreshMembers(roomCode);
            case "removed" -> closeTabs(roomCode, event.get("userId").asLong());
            case "disbanded" -> closeEveryTab(roomCode);
            default -> LOG.warning("Unknown event");
        }
    }

    /** Re-reads access from the database, applies it to open tabs and shows everyone the new list. */
    private void refreshMembers(String roomCode) {
        LiveRoom live = open.get(roomCode);
        if (live == null) {
            return;
        }
        // One at a time, so an older answer cannot replace a newer one.
        synchronized (live) {
            try {
                List<MemberRow> members = rooms.members(live.roomId);
                Map<Long, Access> access = members.stream()
                        .collect(Collectors.toMap(MemberRow::userId, MemberRow::access));
                for (Client client : live.clients()) {
                    client.access = access.getOrDefault(client.user.id(), Access.READ);
                }
                Set<Long> online = store.onlineUsers(roomCode);
                List<Map<String, Object>> list = new ArrayList<>();
                for (MemberRow m : members) {
                    list.add(Map.of("userId", m.userId(), "username", m.username(),
                            "access", m.access(), "online", online.contains(m.userId())));
                }
                live.broadcast(Map.of("type", "members", "members", list));
            } catch (SQLException e) {
                LOG.log(Level.SEVERE, "Could not refresh members", e);
            }
        }
    }

    private void closeTabs(String roomCode, long userId) {
        LiveRoom live = open.get(roomCode);
        if (live != null) {
            live.clients().stream().filter(c -> c.user.id() == userId).forEach(c -> c.close("You left the room"));
        }
    }

    private void closeEveryTab(String roomCode) {
        LiveRoom live = open.remove(roomCode);
        if (live != null) {
            live.clients().forEach(c -> c.close("The host disbanded this room"));
        }
    }

    /** After losing Redis for a while: everyone gets the current code again. */
    private void catchUp() {
        for (LiveRoom live : open.values()) {
            Document current = store.open(live.code, live.latest());
            live.remember(current);
            live.broadcast(Map.of("type", "resync", "code", current.content(), "version", current.version()));
        }
    }

    // ---------- saving ----------

    private void everyFewSeconds() {
        for (LiveRoom live : open.values()) {
            try {
                save(live);
                for (Client client : live.clients()) {
                    store.online(live.code, client.id, client.user.id());
                }
                closeIfSaved(live);
            } catch (RuntimeException e) {
                LOG.log(Level.WARNING, "Could not update room " + live.roomId, e);
            }
        }
    }

    private boolean save(LiveRoom live) {
        Document document = live.unsaved();
        if (document == null) {
            return true;
        }
        try {
            rooms.saveDocument(live.roomId, document);
            live.markSaved(document.version());
            return true;
        } catch (SQLException e) {
            LOG.log(Level.SEVERE, "Could not save room " + live.roomId, e);
            return false;
        }
    }

    @Override
    public void close() {
        saver.shutdown();
        open.values().forEach(this::save);
        store.close();
    }
}
