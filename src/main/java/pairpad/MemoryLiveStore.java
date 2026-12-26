package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import pairpad.RoomStore.Document;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/** For a single server. The lock makes "check the version, then change it" one step. */
class MemoryLiveStore implements LiveStore {
    private final Map<String, Document> documents = new HashMap<>();
    private final Map<String, Map<String, Long>> online = new HashMap<>();
    private Consumer<JsonNode> onEvent;

    @Override
    public void start(Consumer<JsonNode> onEvent, Runnable onReconnect) {
        this.onEvent = onEvent;
    }

    @Override
    public synchronized Document open(String roomCode, Document saved) {
        return documents.computeIfAbsent(roomCode, id -> saved);
    }

    @Override
    public synchronized EditResult edit(String roomCode, long baseVersion, String content, String clientId, String username) {
        Document current = documents.get(roomCode);
        if (current == null) {
            return EditResult.MISSING;
        }
        if (current.version() != baseVersion) {
            return EditResult.STALE;
        }
        documents.put(roomCode, new Document(content, baseVersion + 1));
        // Sent while still locked, so everyone sees edits in the order they were accepted.
        onEvent.accept(Json.parse(Json.write(LiveStore.codeEvent(roomCode, baseVersion + 1, content, clientId, username))));
        return EditResult.ACCEPTED;
    }

    @Override
    public void publish(Map<String, Object> event) {
        // There are no other servers.
    }

    @Override
    public synchronized void online(String roomCode, String clientId, long userId) {
        online.computeIfAbsent(roomCode, id -> new HashMap<>()).put(clientId, userId);
    }

    @Override
    public synchronized void offline(String roomCode, String clientId) {
        online.getOrDefault(roomCode, new HashMap<>()).remove(clientId);
    }

    @Override
    public synchronized Set<Long> onlineUsers(String roomCode) {
        return new HashSet<>(online.getOrDefault(roomCode, Map.of()).values());
    }

    @Override
    public synchronized void release(String roomCode) {
        delete(roomCode);
    }

    @Override
    public synchronized void delete(String roomCode) {
        documents.remove(roomCode);
        online.remove(roomCode);
    }

    @Override
    public void close() {
        // Nothing to close.
    }
}
