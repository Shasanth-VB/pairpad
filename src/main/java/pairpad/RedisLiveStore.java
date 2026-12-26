package pairpad;

import com.fasterxml.jackson.databind.JsonNode;
import pairpad.RoomStore.Document;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.JedisPubSub;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * For several servers. Redis holds the official code, and Redis pub/sub carries news between servers.
 *
 * Redis runs one script at a time, so EDIT below cannot be interrupted between checking the version
 * and changing it, even when the two edits come from different servers.
 */
class RedisLiveStore implements LiveStore {
    private static final Logger LOG = Logger.getLogger(RedisLiveStore.class.getName());
    private static final String CHANNEL = "pairpad:events";
    private static final String KEEP_SECONDS = "86400";
    private static final long ONLINE_MILLIS = 10_000;

    private static final String OPEN = """
            if redis.call('EXISTS', KEYS[1]) == 0 then
              redis.call('HSET', KEYS[1], 'content', ARGV[1], 'version', ARGV[2])
            end
            redis.call('EXPIRE', KEYS[1], ARGV[3])
            return {redis.call('HGET', KEYS[1], 'content'), redis.call('HGET', KEYS[1], 'version')}
            """;

    private static final String EDIT = """
            local version = redis.call('HGET', KEYS[1], 'version')
            if not version then return 'MISSING' end
            if version ~= ARGV[1] then return 'STALE' end
            redis.call('HSET', KEYS[1], 'content', ARGV[2], 'version', ARGV[3])
            redis.call('EXPIRE', KEYS[1], ARGV[4])
            redis.call('PUBLISH', ARGV[5], ARGV[6])
            return 'ACCEPTED'
            """;

    private final String serverId = UUID.randomUUID().toString();
    private final JedisPooled redis;
    private final CountDownLatch listening = new CountDownLatch(1);
    private volatile boolean closed;
    private volatile Listener listener;

    RedisLiveStore(String url) {
        redis = new JedisPooled(url);
    }

    @Override
    public void start(Consumer<JsonNode> onEvent, Runnable onReconnect) {
        Thread thread = new Thread(() -> listen(onEvent, onReconnect), "redis-events");
        thread.setDaemon(true);
        thread.start();
        try {
            if (!listening.await(10, TimeUnit.SECONDS)) {
                close();
                throw new IllegalStateException("Could not connect to Redis. Check REDIS_URL.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Listens until the server stops. If Redis goes away, it keeps trying to come back. */
    private void listen(Consumer<JsonNode> onEvent, Runnable onReconnect) {
        while (!closed) {
            try {
                listener = new Listener(onEvent, onReconnect);
                redis.subscribe(listener, CHANNEL);
            } catch (RuntimeException e) {
                if (!closed) {
                    LOG.log(Level.WARNING, "Lost Redis, trying again: {0}", e.getMessage());
                }
            }
            try {
                TimeUnit.SECONDS.sleep(closed ? 0 : 1);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private class Listener extends JedisPubSub {
        private final Consumer<JsonNode> onEvent;
        private final Runnable onReconnect;

        Listener(Consumer<JsonNode> onEvent, Runnable onReconnect) {
            this.onEvent = onEvent;
            this.onReconnect = onReconnect;
        }

        @Override
        public void onSubscribe(String channel, int count) {
            boolean first = listening.getCount() > 0;
            listening.countDown();
            if (!first) {
                // News sent while we were away is gone, so fetch the current code of every open room.
                guard(onReconnect);
            }
        }

        @Override
        public void onMessage(String channel, String message) {
            guard(() -> {
                JsonNode event = Json.parse(message);
                if (!event.path("server").asText().equals(serverId)) {
                    onEvent.accept(event);
                }
            });
        }

        /** One bad message must not stop the listener. */
        private void guard(Runnable action) {
            try {
                action.run();
            } catch (RuntimeException e) {
                LOG.log(Level.SEVERE, "Could not handle a Redis event", e);
            }
        }
    }

    @Override
    public Document open(String roomCode, Document saved) {
        List<?> result = (List<?>) redis.eval(OPEN, List.of(codeKey(roomCode)),
                List.of(saved.content(), Long.toString(saved.version()), KEEP_SECONDS));
        return new Document((String) result.get(0), Long.parseLong((String) result.get(1)));
    }

    @Override
    public EditResult edit(String roomCode, long baseVersion, String content, String clientId, String username) {
        String event = Json.write(LiveStore.codeEvent(roomCode, baseVersion + 1, content, clientId, username));
        return EditResult.valueOf((String) redis.eval(EDIT, List.of(codeKey(roomCode)),
                List.of(Long.toString(baseVersion), content, Long.toString(baseVersion + 1),
                        KEEP_SECONDS, CHANNEL, event)));
    }

    @Override
    public void publish(Map<String, Object> event) {
        Map<String, Object> signed = new HashMap<>(event);
        signed.put("server", serverId);
        redis.publish(CHANNEL, Json.write(signed));
    }

    /** Each open tab is listed with the time it was last seen, so a crashed server's people drop off. */
    @Override
    public void online(String roomCode, String clientId, long userId) {
        redis.zadd(onlineKey(roomCode), System.currentTimeMillis(), clientId + ":" + userId);
        redis.expire(onlineKey(roomCode), 60);
    }

    @Override
    public void offline(String roomCode, String clientId) {
        for (String entry : redis.zrange(onlineKey(roomCode), 0, -1)) {
            if (entry.startsWith(clientId + ":")) {
                redis.zrem(onlineKey(roomCode), entry);
            }
        }
    }

    @Override
    public Set<Long> onlineUsers(String roomCode) {
        Set<Long> users = new HashSet<>();
        for (String entry : redis.zrangeByScore(onlineKey(roomCode),
                System.currentTimeMillis() - ONLINE_MILLIS, Double.MAX_VALUE)) {
            users.add(Long.parseLong(entry.substring(entry.indexOf(':') + 1)));
        }
        return users;
    }

    @Override
    public void release(String roomCode) {
        // Another server may still have it open. Redis forgets it after a day without edits.
    }

    @Override
    public void delete(String roomCode) {
        redis.del(codeKey(roomCode));
        redis.del(onlineKey(roomCode));
    }

    @Override
    public void close() {
        closed = true;
        try {
            if (listener != null && listener.isSubscribed()) {
                listener.unsubscribe();
            }
        } catch (RuntimeException e) {
            LOG.log(Level.FINE, "Already disconnected", e);
        }
        redis.close();
    }

    private static String codeKey(String roomCode) {
        return "pairpad:room:" + roomCode;
    }

    private static String onlineKey(String roomCode) {
        return "pairpad:online:" + roomCode;
    }
}
