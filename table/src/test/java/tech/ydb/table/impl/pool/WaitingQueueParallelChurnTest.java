package tech.ydb.table.impl.pool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;

import org.junit.Assert;
import org.junit.Test;

public class WaitingQueueParallelChurnTest {
    private static final int TIMEOUT_SECONDS = 10;
    private static final int PREFIX_WAITERS = 3;
    private static final int WORKER_COUNT = 8;
    private static final int CHURN_ITERATIONS = 128;
    private static final int WAITING_LIMIT = PREFIX_WAITERS + WORKER_COUNT;

    @Test
    public void admitsParallelCancelAndReplaceChurnAndPreservesFifo() throws Exception {
        CompletableFuture<Object> resourceCreation = new CompletableFuture<>();
        WaitingQueue.Handler<Object> handler = new WaitingQueue.Handler<Object>() {
            @Override
            public CompletableFuture<Object> create() {
                return resourceCreation;
            }

            @Override
            public void destroy(Object object) {
                // The queue owns one resource for this test.
            }
        };

        WaitingQueue<Object> queue = new WaitingQueue<>(handler, 1, WAITING_LIMIT);
        ExecutorService workers = Executors.newFixedThreadPool(WORKER_COUNT);
        CountDownLatch workersReady = new CountDownLatch(WORKER_COUNT);
        CountDownLatch startWorkers = new CountDownLatch(1);
        AtomicReferenceArray<CompletableFuture<Object>> workerWaiters =
                new AtomicReferenceArray<>(WORKER_COUNT);
        AtomicInteger maximumObservedWaitingCount = new AtomicInteger();
        Future<?>[] workerTasks = new Future<?>[WORKER_COUNT];
        Object resource = new Object();

        try {
            CompletableFuture<Object> heldAcquire = new CompletableFuture<>();
            queue.acquire(heldAcquire);
            Assert.assertTrue("Resource creation should complete", resourceCreation.complete(resource));
            Assert.assertSame("The only resource remains checked out", resource,
                    heldAcquire.get(TIMEOUT_SECONDS, TimeUnit.SECONDS));

            List<CompletableFuture<Object>> prefix = new ArrayList<>();
            for (int i = 0; i < PREFIX_WAITERS; i++) {
                CompletableFuture<Object> waiter = enqueue(queue);
                assertWaiting(waiter, "Prefix waiter should be admitted");
                prefix.add(waiter);
                recordBoundedWaitingCount(queue, maximumObservedWaitingCount);
            }

            for (int workerId = 0; workerId < WORKER_COUNT; workerId++) {
                CompletableFuture<Object> initialWaiter = enqueue(queue);
                assertWaiting(initialWaiter, "Worker's initial waiter should be admitted");
                workerWaiters.set(workerId, initialWaiter);
                recordBoundedWaitingCount(queue, maximumObservedWaitingCount);

                final int id = workerId;
                workerTasks[workerId] = workers.submit(() -> {
                    workersReady.countDown();
                    if (!startWorkers.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                        throw new AssertionError("Timed out waiting for the churn start latch");
                    }

                    CompletableFuture<Object> current = workerWaiters.get(id);
                    for (int i = 0; i < CHURN_ITERATIONS; i++) {
                        Assert.assertTrue("Canceling the worker's active waiter should succeed",
                                current.cancel(false));

                        CompletableFuture<Object> replacement = new CompletableFuture<>();
                        queue.acquire(replacement);
                        assertWaiting(replacement, "Replacement waiter should be admitted");
                        recordBoundedWaitingCount(queue, maximumObservedWaitingCount);

                        current = replacement;
                        workerWaiters.set(id, current);
                    }
                    return null;
                });
            }

            Assert.assertEquals("The prefix and workers should fill all waiting slots",
                    WAITING_LIMIT, queue.getWaitingCount());
            Assert.assertTrue("Workers did not reach the start latch",
                    workersReady.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));
            startWorkers.countDown();
            awaitAll(workerTasks);

            Assert.assertEquals("Every worker should retain one final active waiter",
                    WAITING_LIMIT, queue.getWaitingCount());
            Assert.assertEquals("The observed waiting count should reach but not exceed the limit",
                    WAITING_LIMIT, maximumObservedWaitingCount.get());

            List<CompletableFuture<Object>> replacements = new ArrayList<>();
            for (int i = 0; i < WORKER_COUNT; i++) {
                CompletableFuture<Object> replacement = workerWaiters.get(i);
                assertWaiting(replacement, "Final replacement should remain queued");
                replacements.add(replacement);
            }

            Object currentResource = resource;
            for (int i = 0; i < prefix.size(); i++) {
                queue.release(currentResource);
                currentResource = prefix.get(i).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                Assert.assertSame("Untouched prefix waiters should receive the resource FIFO",
                        resource, currentResource);

                for (int later = i + 1; later < prefix.size(); later++) {
                    Assert.assertFalse("Later prefix waiter must not overtake the current waiter",
                            prefix.get(later).isDone());
                }
                for (CompletableFuture<Object> replacement : replacements) {
                    Assert.assertFalse("Worker replacements must remain behind the untouched prefix",
                            replacement.isDone());
                }
            }

            boolean[] served = new boolean[replacements.size()];
            for (int count = 0; count < replacements.size(); count++) {
                queue.release(currentResource);

                int newlyServed = -1;
                for (int i = 0; i < replacements.size(); i++) {
                    if (!served[i] && replacements.get(i).isDone()) {
                        Assert.assertEquals("One release should serve one replacement", -1, newlyServed);
                        newlyServed = i;
                    }
                }

                Assert.assertNotEquals("Each release should serve a worker replacement", -1, newlyServed);
                currentResource = replacements.get(newlyServed).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                Assert.assertSame("Each replacement should receive the released resource",
                        resource, currentResource);
                served[newlyServed] = true;
            }
            Assert.assertEquals("All worker replacements should have received the resource",
                    WORKER_COUNT, countServed(served));
        } finally {
            startWorkers.countDown();
            for (Future<?> workerTask : workerTasks) {
                if (workerTask != null && !workerTask.isDone()) {
                    workerTask.cancel(true);
                }
            }
            workers.shutdownNow();
            boolean workersTerminated = workers.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);

            queue.close();
            if (queue.getUsedCount() > 0) {
                queue.release(resource);
            }
            Assert.assertTrue("Churn workers did not terminate", workersTerminated);
        }
    }

    private static CompletableFuture<Object> enqueue(WaitingQueue<Object> queue) {
        CompletableFuture<Object> acquire = new CompletableFuture<>();
        queue.acquire(acquire);
        return acquire;
    }

    private static void assertWaiting(CompletableFuture<?> future, String message) {
        Assert.assertFalse(message + ": result completed exceptionally", future.isCompletedExceptionally());
        Assert.assertFalse(message + ": result completed before a resource was released", future.isDone());
    }

    private static void recordBoundedWaitingCount(WaitingQueue<?> queue, AtomicInteger maximumObserved) {
        int waitingCount = queue.getWaitingCount();
        Assert.assertTrue("Waiting count should stay between zero and the configured limit",
                waitingCount >= 0 && waitingCount <= WAITING_LIMIT);
        maximumObserved.accumulateAndGet(waitingCount, Math::max);
    }

    private static void awaitAll(Future<?>[] tasks) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        for (Future<?> task : tasks) {
            long remaining = deadline - System.nanoTime();
            Assert.assertTrue("Timed out while joining churn workers", remaining > 0);
            task.get(remaining, TimeUnit.NANOSECONDS);
        }
    }

    private static int countServed(boolean[] served) {
        int count = 0;
        for (boolean value : served) {
            if (value) {
                count++;
            }
        }
        return count;
    }
}
