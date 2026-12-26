package pairpad;

import pairpad.RoomStore.ChatMessage;
import pairpad.RoomStore.Document;
import pairpad.RoomStore.MemberRow;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/** Keeps track of the rooms that are open, and saves their code to the database every few seconds. */
public class RoomHub implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(RoomHub.class.getName());
    private static final int SAVE_SECONDS = 3;

    private final RoomStore store;
    private final Map<Long, LiveRoom> open = new HashMap<>();
    private final ScheduledExecutorService saver = Executors.newSingleThreadScheduledExecutor();

    public RoomHub(RoomStore store) {
        this.store = store;
        saver.scheduleWithFixedDelay(this::saveAll, SAVE_SECONDS, SAVE_SECONDS, TimeUnit.SECONDS);
    }

    synchronized LiveRoom enter(Room room, Client client) throws SQLException {
        LiveRoom live = open.get(room.id());
        if (live == null) {
            live = new LiveRoom(room.id(), store.loadDocument(room.id()));
            open.put(room.id(), live);
        }
        live.add(client, store.recentMessages(room.id()));
        membersChanged(room);
        return live;
    }

    synchronized void exit(Room room, LiveRoom live, Client client) {
        if (live.remove(client)) {
            // Keep it open if saving failed, so the next save can try again.
            if (open.get(room.id()) == live && save(live)) {
                open.remove(room.id());
            }
        } else {
            membersChanged(room);
        }
    }

    void chat(LiveRoom live, User user, String text) throws SQLException {
        String message = text.strip();
        if (message.isEmpty() || message.length() > 1000) {
            throw new ApiException(400, "Messages must be 1-1000 characters.");
        }
        ChatMessage saved = store.addMessage(live.roomId, user, message);
        live.broadcast(Map.of("type", "chat", "message", saved));
    }

    /** Re-reads access from the database, applies it to open tabs and shows everyone the new list. */
    synchronized void membersChanged(Room room) {
        LiveRoom live = open.get(room.id());
        if (live == null) {
            return;
        }
        try {
            List<MemberRow> members = store.members(room.id());
            Map<Long, Access> access = members.stream()
                    .collect(Collectors.toMap(MemberRow::userId, MemberRow::access));
            Set<Long> online = live.clients().stream().map(c -> c.user.id()).collect(Collectors.toSet());
            for (Client client : live.clients()) {
                client.access = access.getOrDefault(client.user.id(), Access.READ);
            }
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

    synchronized void removeUser(Room room, long userId) {
        LiveRoom live = open.get(room.id());
        if (live != null) {
            live.clients().stream().filter(c -> c.user.id() == userId).forEach(c -> c.close("You left the room"));
            membersChanged(room);
        }
    }

    synchronized void closeRoom(Room room) {
        LiveRoom live = open.remove(room.id());
        if (live != null) {
            live.clients().forEach(c -> c.close("The host disbanded this room"));
        }
    }

    synchronized void disconnectLogin(String loginId) {
        for (LiveRoom live : open.values()) {
            live.clients().stream().filter(c -> c.loginId.equals(loginId)).forEach(c -> c.close("Logged out"));
        }
    }

    private void saveAll() {
        List<LiveRoom> rooms;
        synchronized (this) {
            rooms = List.copyOf(open.values());
        }
        for (LiveRoom live : rooms) {
            boolean saved = save(live);
            synchronized (this) {
                if (saved && live.isEmpty()) {
                    open.remove(live.roomId, live);
                }
            }
        }
    }

    private boolean save(LiveRoom live) {
        synchronized (live) {
            Document document = live.unsaved();
            if (document == null) {
                return true;
            }
            try {
                store.saveDocument(live.roomId, document);
                live.markSaved(document.version());
                return true;
            } catch (SQLException | RuntimeException e) {
                LOG.log(Level.SEVERE, "Could not save room " + live.roomId, e);
                return false;
            }
        }
    }

    @Override
    public void close() {
        saver.shutdown();
        saveAll();
    }
}
