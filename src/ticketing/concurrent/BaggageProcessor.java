package ticketing.concurrent;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import ticketing.model.Baggage;
import ticketing.repository.BookingRepository;

/**
 * Producer-consumer between CHECK-IN and LOADING.
 *
 *   producers : booking threads call submit(bag) after a booking is saved (bag status CHECKED_IN)
 *   queue     : BoundedBuffer<Baggage>
 *   consumers : several daemon "baggage-loader-N" threads take bags and mark them LOADED in the repository
 *
 * awaitIdle() is another guarded block: callers wait() until every submitted bag has been processed.
 */
public class BaggageProcessor {
    private static final long SHUTDOWN_WAIT_MILLIS = 5000;
    private static final Baggage POISON_PILL = new Baggage();   // tells the consumer to stop

    private final BoundedBuffer<Baggage> buffer;
    private final BookingRepository repository;
    private final long delayMillis;
    private final boolean verbose;
    private final List<Thread> loaders = new ArrayList<>();

    private final Object idleLock = new Object();
    private int pending = 0;                                      // guarded by idleLock
    private final AtomicInteger loadedCount = new AtomicInteger();
    private final AtomicInteger skippedCount = new AtomicInteger();

    public BaggageProcessor(BookingRepository repository, int queueCapacity, int loaderThreads,
                            long delayMillis, boolean verbose) {
        this.repository = repository;
        this.buffer = new BoundedBuffer<>(queueCapacity);
        this.delayMillis = delayMillis;
        this.verbose = verbose;
        for (int i = 1; i <= loaderThreads; i++) {
            Thread t = new Thread(this::consumeLoop, "baggage-loader-" + i);
            t.setDaemon(true);                  // a forgotten shutdown() can never keep the JVM alive
            loaders.add(t);
            t.start();
        }
    }

    /** Producer side. Blocks (inside BoundedBuffer.put) if the queue is full. */
    public void submit(Baggage bag) {
        synchronized (idleLock) {
            pending++;
        }
        try {
            buffer.put(bag);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finished();
        }
    }

    private void consumeLoop() {
        try {
            while (true) {
                Baggage bag = buffer.take();
                if (bag == POISON_PILL) {
                    break;
                }
                try {
                    if (delayMillis > 0) {
                        Thread.sleep(delayMillis);               // simulate physical loading time
                    }
                    if (repository.markLoaded(bag.getId())) {
                        loadedCount.incrementAndGet();
                        if (verbose) {
                            System.out.println("   [loader] tag " + bag.getTagNo() + " loaded onto aircraft");
                        }
                    } else {
                        skippedCount.incrementAndGet();          // cancelled before it was loaded
                    }
                } catch (RuntimeException e) {
                    System.err.println("[loader] failed for bag " + bag.getId() + ": " + e.getMessage());
                } finally {
                    finished();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void finished() {
        synchronized (idleLock) {
            pending--;
            idleLock.notifyAll();
        }
    }

    /** Blocks until all submitted bags have been processed. */
    public void awaitIdle() {
        synchronized (idleLock) {
            while (pending > 0) {
                try {
                    idleLock.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public int pendingCount() {
        synchronized (idleLock) {
            return pending;
        }
    }

    public int queueSize() {
        return buffer.size();
    }

    public int getLoadedCount() {
        return loadedCount.get();
    }

    public int getSkippedCount() {
        return skippedCount.get();
    }

    /**
     * Graceful shutdown: one poison pill per loader (queued bags are still processed first), then join().
     * A loader that has not finished after the timeout is interrupt()ed.
     */
    public void shutdown() {
        try {
            for (int i = 0; i < loaders.size(); i++) {
                buffer.put(POISON_PILL);
            }
            for (Thread t : loaders) {
                t.join(SHUTDOWN_WAIT_MILLIS);
                if (t.isAlive()) {
                    t.interrupt();
                    t.join(1000);
                }
            }
        } catch (InterruptedException e) {
            loaders.forEach(Thread::interrupt);
            Thread.currentThread().interrupt();
        }
    }
}
