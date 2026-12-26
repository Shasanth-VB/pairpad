package pairpad;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Stops one person from flooding the code runner: at most 10 runs a minute for each user.
 * Counts are kept on this server only, so with two servers someone could get up to twice as many.
 */
public class RunLimiter {
    private static final int MAX_ENTRIES = 10_000;

    private record Window(int count, long startedAt) {
    }

    private final int maxRuns;
    private final long windowMillis;
    private final ConcurrentHashMap<Long, Window> windows = new ConcurrentHashMap<>();

    public RunLimiter() {
        this(10, 60_000);
    }

    RunLimiter(int maxRuns, long windowMillis) {
        this.maxRuns = maxRuns;
        this.windowMillis = windowMillis;
    }

    /** Counts one run, or refuses it if this user has used up their runs for now. */
    public void take(long userId) {
        if (windows.size() > MAX_ENTRIES) {
            windows.values().removeIf(this::expired);
        }
        // compute runs as one step for this user, so two clicks at once cannot both read the old count.
        Window window = windows.compute(userId, (id, w) ->
                w == null || expired(w) ? new Window(1, System.currentTimeMillis()) : new Window(w.count + 1, w.startedAt));
        if (window.count > maxRuns) {
            throw new ApiException(429, "You are running code too often. Wait a minute and try again.");
        }
    }

    private boolean expired(Window w) {
        return System.currentTimeMillis() - w.startedAt > windowMillis;
    }
}
