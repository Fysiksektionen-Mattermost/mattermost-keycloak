package se.fysiksektionen.keycloak;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

class SheetsSyncSchedulerTest {
    @Test
    void creationsDuringRefreshAreCoalescedAndNeverOverlap() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondFinished = new CountDownLatch(1);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maxRunning = new AtomicInteger();
        AtomicInteger calls = new AtomicInteger();
        try (SheetsSyncScheduler scheduler = new SheetsSyncScheduler(() -> {
            maxRunning.accumulateAndGet(running.incrementAndGet(), Math::max);
            int call = calls.incrementAndGet();
            try {
                if (call == 1) {
                    firstStarted.countDown();
                    if (!release.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("test timed out");
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            } finally {
                running.decrementAndGet();
                if (call == 2) {
                    secondFinished.countDown();
                }
            }
        }, Duration.ofHours(1))) {
            scheduler.start();
            scheduler.requestSync();
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 10; i++) {
                scheduler.requestSync();
            }
            release.countDown();
            assertTrue(secondFinished.await(5, TimeUnit.SECONDS));
            assertEquals(2, calls.get());
            assertEquals(1, maxRunning.get());
        } finally {
            release.countDown();
        }
    }

    @Test
    void periodicRefreshContinuesAfterFailure() throws Exception {
        CountDownLatch recovered = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        try (SheetsSyncScheduler scheduler = new SheetsSyncScheduler(() -> {
            if (calls.incrementAndGet() == 1) {
                throw new IllegalStateException("simulated failure");
            }
            recovered.countDown();
        }, Duration.ofMillis(30))) {
            scheduler.start();
            assertTrue(recovered.await(5, TimeUnit.SECONDS));
            assertTrue(calls.get() >= 2);
        }
    }
}
