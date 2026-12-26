package pairpad;

import pairpad.RoomStore.Document;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A room that someone has open right now. The server holds the one true copy of the code.
 *
 * Every edit says which version it was based on. If that is still the current version, the edit is
 * accepted and the version goes up by one. If not, someone else got in first: the edit is refused,
 * and the sender's browser merges its change into the newer code and tries again.
 *
 * All methods lock the room, so everyone receives changes in the same order.
 */
class LiveRoom {
    static final int MAX_CODE_LENGTH = 200_000;

    final long roomId;
    private final Set<Client> clients = new LinkedHashSet<>();
    private String content;
    private long version;
    private long savedVersion;

    LiveRoom(long roomId, Document document) {
        this.roomId = roomId;
        this.content = document.content();
        this.version = document.version();
        this.savedVersion = version;
    }

    synchronized void add(Client client, List<?> chat) {
        clients.add(client);
        client.send(Json.write(Map.of("type", "welcome", "userId", client.user.id(),
                "code", content, "version", version, "chat", chat)));
    }

    synchronized boolean remove(Client client) {
        clients.remove(client);
        return clients.isEmpty();
    }

    synchronized boolean isEmpty() {
        return clients.isEmpty();
    }

    synchronized void edit(Client author, long baseVersion, String newContent) {
        if (!author.access.canEdit()) {
            author.send(Json.write(Map.of("type", "denied", "code", content, "version", version)));
            return;
        }
        if (newContent.length() > MAX_CODE_LENGTH) {
            author.send(Json.write(Map.of("type", "error", "message", "This file is too long to share.")));
            return;
        }
        if (baseVersion != version) {
            author.send(Json.write(Map.of("type", "stale")));
            return;
        }
        content = newContent;
        version++;
        author.send(Json.write(Map.of("type", "accepted", "version", version)));
        String update = Json.write(Map.of("type", "code", "code", content, "version", version,
                "by", author.user.username()));
        for (Client client : clients) {
            if (client != author) {
                client.send(update);
            }
        }
    }

    synchronized void broadcast(Object message) {
        String json = Json.write(message);
        clients.forEach(client -> client.send(json));
    }

    synchronized List<Client> clients() {
        return List.copyOf(clients);
    }

    /** The current code if it has changed since the last save, otherwise null. */
    synchronized Document unsaved() {
        return version == savedVersion ? null : new Document(content, version);
    }

    synchronized void markSaved(long version) {
        savedVersion = version;
    }
}
