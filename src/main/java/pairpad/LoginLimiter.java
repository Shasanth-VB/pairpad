package pairpad;

import java.util.concurrent.ConcurrentHashMap;

/** Slows down password guessing: five wrong tries lock that name and address for a minute. */
public class LoginLimiter {
    private static final int MAX_FAILURES = 5;
    private static final long LOCK_MILLIS = 60_000;
    private static final int MAX_ENTRIES = 10_000;

    private record Failures(int count, long lastAt) {
    }

    private final ConcurrentHashMap<String, Failures> failures = new ConcurrentHashMap<>();

    public void check(String key) {
        Failures f = failures.get(key);
        if (f != null && f.count >= MAX_FAILURES && !expired(f)) {
            throw new ApiException(429, "Too many wrong tries. Wait a minute and try again.");
        }
    }

    public void failed(String key) {
        if (failures.size() > MAX_ENTRIES) {
            failures.values().removeIf(LoginLimiter::expired);
        }
        failures.compute(key, (k, f) ->
                new Failures(f == null || expired(f) ? 1 : f.count + 1, System.currentTimeMillis()));
    }

    public void succeeded(String key) {
        failures.remove(key);
    }

    private static boolean expired(Failures f) {
        return System.currentTimeMillis() - f.lastAt > LOCK_MILLIS;
    }
}
