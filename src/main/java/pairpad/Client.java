package pairpad;

import jakarta.websocket.CloseReason;
import jakarta.websocket.Session;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.UUID;

/** One open browser tab. Messages wait in a queue, so one slow person cannot hold up the room. */
class Client {
    private static final int MAX_QUEUED = 200;

    final String id = UUID.randomUUID().toString();
    final User user;
    final String loginId;
    private final Session socket;
    private final Queue<String> outbox = new ArrayDeque<>();
    private boolean sending;
    private boolean closed;
    volatile Access access;

    Client(Session socket, User user, String loginId, Access access) {
        this.socket = socket;
        this.user = user;
        this.loginId = loginId;
        this.access = access;
    }

    synchronized void send(String message) {
        if (closed) {
            return;
        }
        if (outbox.size() >= MAX_QUEUED) {
            close("Connection too slow");
            return;
        }
        outbox.add(message);
        if (!sending) {
            sendNext();
        }
    }

    private synchronized void sendNext() {
        String next = closed ? null : outbox.poll();
        sending = next != null;
        if (sending) {
            socket.getAsyncRemote().sendText(next, result -> {
                if (result.isOK()) {
                    sendNext();
                } else {
                    close("Could not send");
                }
            });
        }
    }

    synchronized void close(String reason) {
        if (closed) {
            return;
        }
        closed = true;
        outbox.clear();
        // Closing can wait on the network, so it must not run while a room is locked.
        Thread closer = new Thread(() -> {
            try {
                socket.close(new CloseReason(CloseReason.CloseCodes.NORMAL_CLOSURE, reason));
            } catch (IOException ignored) {
                // It is already gone.
            }
        });
        closer.setDaemon(true);
        closer.start();
    }
}
