package se.fysiksektionen.keycloak;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.jboss.logging.Logger;

final class SheetsSyncScheduler implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(SheetsSyncScheduler.class);
    private final ScheduledExecutorService executor;
    private final Runnable sync;
    private final Duration interval;
    private boolean queued;
    private boolean pending;
    private boolean closed;

    SheetsSyncScheduler(Runnable sync, Duration interval) {
        this.sync = sync;
        this.interval = interval;
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread thread = new Thread(r, "sheets-sync");
            thread.setDaemon(true);
            return thread;
        });
    }

    void start() {
        executor.scheduleAtFixedRate(this::requestSync, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    synchronized void requestSync() {
        if (closed) {
            LOG.warn("Google Sheets sync request ignored during shutdown");
            return;
        }
        pending = true;
        if (!queued) {
            queued = true;
            try {
                executor.execute(this::drain);
            } catch (RejectedExecutionException e) {
                queued = false;
                LOG.error("Could not schedule Google Sheets sync");
            }
        }
    }

    private void drain() {
        for (;;) {
            synchronized (this) {
                if (!pending || closed) {
                    queued = false;
                    return;
                }
                pending = false;
            }
            try {
                sync.run();
            } catch (RuntimeException e) {
                LOG.errorf("Google Sheets sync worker failed (%s)", e.getClass().getSimpleName());
            }
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        executor.shutdownNow();
    }
}
