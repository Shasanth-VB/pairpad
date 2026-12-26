package pairpad;

import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RunLimiterTest {

    @Test
    void refusesRunsOverTheLimit() {
        RunLimiter limiter = new RunLimiter(3, 60_000);
        for (int i = 0; i < 3; i++) {
            limiter.take(1);
        }
        assertEquals(429, assertThrows(ApiException.class, () -> limiter.take(1)).status);
        assertDoesNotThrow(() -> limiter.take(2), "other people are not affected");
    }

    @Test
    void allowsRunsAgainAfterTheWindow() throws Exception {
        RunLimiter limiter = new RunLimiter(1, 50);
        limiter.take(1);
        assertThrows(ApiException.class, () -> limiter.take(1));
        Thread.sleep(80);
        assertDoesNotThrow(() -> limiter.take(1));
    }

    @Test
    void clicksAtTheSameMomentCannotGetPastTheLimit() throws Exception {
        RunLimiter limiter = new RunLimiter(10, 60_000);
        AtomicInteger allowed = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(8);
        for (int i = 0; i < 200; i++) {
            pool.submit(() -> {
                try {
                    limiter.take(1);
                    allowed.incrementAndGet();
                } catch (ApiException refused) {
                    // expected after the first 10
                }
            });
        }
        pool.shutdown();
        pool.awaitTermination(5, TimeUnit.SECONDS);
        assertEquals(10, allowed.get());
    }
}
