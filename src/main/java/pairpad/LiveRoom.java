package pairpad;

import pairpad.RoomStore.Document;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The people on this server who have one room open, and the newest code this server has seen for it. */
class LiveRoom {
    final long roomId;
    final String code;
    private final Set<Client> clients = new LinkedHashSet<>();
    private Document latest;
    private long savedVersion;

    LiveRoom(Room room, Document saved) {
        this.roomId = room.id();
        this.code = room.code();
        this.latest = saved;
        this.savedVersion = saved.version();
    }

    synchronized void add(Client client) {
        clients.add(client);
    }

    synchronized boolean remove(Client client) {
        clients.remove(client);
        return clients.isEmpty();
    }

    synchronized boolean isEmpty() {
        return clients.isEmpty();
    }

    synchronized List<Client> clients() {
        return List.copyOf(clients);
    }

    synchronized void broadcast(Object message) {
        String json = Json.write(message);
        clients.forEach(client -> client.send(json));
    }

    /** An edit was accepted. Its author only needs the new version number; everyone else needs the code. */
    synchronized void deliver(Document document, String authorClientId, String by) {
        remember(document);
        String update = Json.write(Map.of("type", "code", "code", document.content(),
                "version", document.version(), "by", by));
        for (Client client : clients) {
            client.send(client.id.equals(authorClientId)
                    ? Json.write(Map.of("type", "accepted", "version", document.version())) : update);
        }
    }

    synchronized void remember(Document document) {
        if (document.version() > latest.version()) {
            latest = document;
        }
    }

    synchronized Document latest() {
        return latest;
    }

    /** The newest code if it has not been saved yet, otherwise null. */
    synchronized Document unsaved() {
        return latest.version() > savedVersion ? latest : null;
    }

    synchronized void markSaved(long version) {
        savedVersion = version;
    }
}
