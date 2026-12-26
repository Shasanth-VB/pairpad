package pairpad;

import pairpad.RoomStore.Document;

import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * Holds the official copy of the code in every open room.
 *
 * There are two versions. MemoryLiveStore keeps it in this server, which is enough for one server.
 * RedisLiveStore keeps it in Redis, so that people in one room can be on different servers.
 */
interface LiveStore extends AutoCloseable {
    enum EditResult { ACCEPTED, STALE, MISSING }

    /** What to do with news from this store, and how to catch up after losing the connection. */
    void start(Consumer<JsonNode> onEvent, Runnable onReconnect);

    /** The current code. If nobody has the room open yet, it starts from the saved copy. */
    Document open(String roomCode, Document saved);

    /**
     * Replaces the code only if it is still at baseVersion. That check and the change happen as one
     * step, so two people can never both win. An accepted edit reaches every server as a "code" event.
     */
    EditResult edit(String roomCode, long baseVersion, String content, String clientId, String username);

    /** Tells the other servers something. This server is not told again. */
    void publish(Map<String, Object> event);

    void online(String roomCode, String clientId, long userId);

    void offline(String roomCode, String clientId);

    Set<Long> onlineUsers(String roomCode);

    /** This server has nobody left in the room, and its code is saved. */
    void release(String roomCode);

    /** The room was disbanded. */
    void delete(String roomCode);

    @Override
    void close();

    static Map<String, Object> codeEvent(String roomCode, long version, String content, String clientId, String username) {
        return Map.of("type", "code", "roomCode", roomCode, "version", version, "code", content,
                "clientId", clientId, "by", username);
    }
}
