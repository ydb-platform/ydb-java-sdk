package tech.ydb.table.impl.pool;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.junit.Assert;
import org.junit.Test;

/**
 *
 * @author Aleksandr Gorshenin
 */
public class WaitingQueueTest extends FutureHelper {
    private final static String LIMIT_EXCEEDED = "Objects limit exceeded, code: CLIENT_RESOURCE_EXHAUSTED";
    private final static String QUEUE_IS_CLOSED = "Queue is already closed";

    public static class Resource {
        private final int id;

        Resource(int id) {
            this.id = id;
        }

        public int getId() {
            return id;
        }
    }

    private static class ResourceHandler implements WaitingQueue.Handler<Resource> {
        private final AtomicInteger idGenerator = new AtomicInteger();
        private final Queue<CompletableFuture<Resource>> futures = new ConcurrentLinkedQueue<>();
        private final Set<Resource> active = new HashSet<>();

        @Override
        public CompletableFuture<Resource> create() {
            CompletableFuture<Resource> next = new CompletableFuture<>();
            futures.offer(next);
            return next;
        }

        @Override
        public void destroy(Resource object) {
            active.remove(object);
        }

        ResourceHandler completeNext() {
            CompletableFuture<Resource> next = futures.poll();
            if (next != null) {
                Resource resource = new Resource(idGenerator.incrementAndGet());
                active.add(resource);
                next.complete(resource);
            }
            return this;
        }

        ResourceHandler completeNextWithException(Exception ex) {
            CompletableFuture<Resource> next = futures.poll();
            if (next != null) {
                next.completeExceptionally(ex);
            }
            return this;
        }
    }

    private static class QueueChecker {
        private final WaitingQueue<Resource> queue;

        private QueueChecker(WaitingQueue<Resource> queue) {
            this.queue = queue;
        }

        QueueChecker queueSize(int size) {
            Assert.assertEquals("Check queue size", size, queue.getTotalCount());
            return this;
        }

        QueueChecker idleSize(int size) {
            Assert.assertEquals("Check idle size", size, queue.getIdleCount());
            return this;
        }

        QueueChecker waitingsCount(int size) {
            Assert.assertEquals("Check waitings size", size, queue.getWaitingCount());
            return this;
        }
    }

    private static class ResourceHandlerChecker {
        private final ResourceHandler handler;

        public ResourceHandlerChecker(ResourceHandler handler) {
            this.handler = handler;
        }

        ResourceHandlerChecker requestsCount(int size) {
            Assert.assertEquals("Check pending resources count", size, handler.futures.size());
            return this;
        }

        ResourceHandlerChecker activeCount(int size) {
            Assert.assertEquals("Check active resources count", size, handler.active.size());
            return this;
        }
    }



    private QueueChecker check(WaitingQueue<Resource> queue) {
        return new QueueChecker(queue);
    }

    private ResourceHandlerChecker check(ResourceHandler rs) {
        return new ResourceHandlerChecker(rs);
    }

    private Resource pendingIsReady(CompletableFuture<Resource> future) {
        Assert.assertTrue("Pending future is done", future.isDone());
        Assert.assertFalse("Pending future is valid", future.isCompletedExceptionally());
        return future.join();
    }

    private<T> Supplier<CompletableFuture<T>> acquire(WaitingQueue<T> queue) {
        return () ->  {
            CompletableFuture<T> future = new CompletableFuture<>();
            queue.acquire(future);
            return future;
        };
    }

    @Test
    public void simpleWithoutWaitingTest() {
        ResourceHandler rs = new ResourceHandler();
        // Queue with size = 1
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);
        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        check(queue).queueSize(1).idleSize(0);
        // second acquire is rejected
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        check(rs).requestsCount(1).activeCount(0);
        rs.completeNext();
        check(rs).requestsCount(0).activeCount(1);
        check(queue).queueSize(1).idleSize(0);

        Resource r1 = pendingIsReady(first);
        // next acquire already will be rejected
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        queue.release(r1);
        check(queue).queueSize(1).idleSize(1);

        // after release next acquire will be returned immediately
        Resource r2 = readyFuture(acquire(queue));
        check(queue).queueSize(1).idleSize(0);
        // but next acquire will be rejected
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        Assert.assertEquals("Pool returned the same resource", r1, r2);

        check(rs).requestsCount(0).activeCount(1);
        check(queue).queueSize(1).idleSize(0);
        queue.delete(r2);
        check(rs).requestsCount(0).activeCount(0);

        // after deleting resource pool is empty
        CompletableFuture<Resource> second = pendingFuture(acquire(queue));
        // next acquire is rejected
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        check(queue).queueSize(1).idleSize(0);
        check(rs).requestsCount(1).activeCount(0);
        rs.completeNext();
        check(queue).queueSize(1).idleSize(0);
        check(rs).requestsCount(0).activeCount(1);

        Resource r3 = pendingIsReady(second);
        Assert.assertNotEquals("Pool returned different resource", r1, r3);

        queue.release(r3);
        check(queue).queueSize(1).idleSize(1);

        queue.close();

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void canceledPendingTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));

        check(queue).queueSize(1).idleSize(0);

        // After cancellation future resource will go to idle
        first.cancel(true);
        rs.completeNext();
        check(queue).queueSize(1).idleSize(1);

        // And resource can be acquired from idle immediately
        Resource r1 = readyFuture(acquire(queue));
        check(queue).queueSize(1).idleSize(0);

        queue.delete(r1);
        check(queue).queueSize(0).idleSize(0);

        queue.close();

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void doubleReleaseTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();
        Resource one = pendingIsReady(first);

        // Double release don't break queue
        queue.release(one);
        queue.release(one);

        Resource two = readyFuture(acquire(queue));
        Assert.assertEquals("Pool returned the same resource", one, two);

        queue.release(one);
        queue.close();

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void doubleDeleteTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();

        Resource one = pendingIsReady(first);

        // Double release don't break queue
        queue.delete(one);
        queue.delete(one);

        CompletableFuture<Resource> second = pendingFuture(acquire(queue));
        rs.completeNext();

        Resource two = pendingIsReady(second);
        Assert.assertNotEquals("Pool returned the different resources", one, two);

        queue.delete(two);
        queue.close();

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void deleteReleasedTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();

        Resource one = pendingIsReady(first);

        queue.release(one);
        // Delete after releasing will be ignored
        queue.delete(one);

        Resource two = readyFuture(acquire(queue));
        Assert.assertEquals("Pool returned the same resource", one, two);

        queue.release(two);
        queue.close();

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void releaseDeletedTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();

        Resource one = pendingIsReady(first);
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        queue.delete(one);
        // Delete after releasing will be ignored
        queue.delete(one);

        CompletableFuture<Resource> second = pendingFuture(acquire(queue));
        rs.completeNext();

        Resource two = pendingIsReady(second);
        Assert.assertNotEquals("Pool returned the different resources", one, two);

        queue.delete(two);
        queue.close();

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void releaseAfterCloseTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();

        Resource one = pendingIsReady(first);
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        check(queue).queueSize(1).idleSize(0);
        check(rs).requestsCount(0).activeCount(1);

        // Closing of queue doesn't affect to active objects
        queue.close();

        // But new acquires will be rejected
        exceptionallyFuture(acquire(queue), QUEUE_IS_CLOSED);
        check(queue).queueSize(1).idleSize(0);
        check(rs).requestsCount(0).activeCount(1);

        // After object releasing it will be cleaned
        queue.release(one);

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void deleteAfterCloseTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        check(rs).requestsCount(1).activeCount(0);
        rs.completeNext();
        check(rs).requestsCount(0).activeCount(1);

        Resource one = pendingIsReady(first);
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);
        check(rs).requestsCount(0).activeCount(1);

        // Closing of queue doesn't affect to active objects
        queue.close();
        check(rs).requestsCount(0).activeCount(1);
        check(queue).queueSize(1).idleSize(0);

        // But new acquires will be rejected
        exceptionallyFuture(acquire(queue), QUEUE_IS_CLOSED);

        // After object deleting it will be cleaned
        queue.delete(one);

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void pendingAfterCloseTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        check(rs).requestsCount(1).activeCount(0);
        check(queue).queueSize(1).idleSize(0);

        // Closing of queue doesn't affect to active objects, but clean queue stats
        queue.close();
        check(rs).requestsCount(1).activeCount(0);
        check(queue).queueSize(0).idleSize(0);

        futureIsPending(first);

        // After complete object to closed queue
        // object will be released and future will be canceled
        rs.completeNext();
        futureIsCanceled(first, QUEUE_IS_CLOSED);

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void exceptionallyResources() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 5, 0);
        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);

        CompletableFuture<Resource> f1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f2 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f3 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f4 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f5 = pendingFuture(acquire(queue));

        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        check(queue).queueSize(5).idleSize(0);
        check(rs).requestsCount(5).activeCount(0);

        rs.completeNextWithException(new Exception("trouble 1"));
        rs.completeNext();
        rs.completeNextWithException(new Exception("trouble 2"));
        rs.completeNext();
        rs.completeNextWithException(new Exception("trouble 3"));

        futureIsExceptionally(f1, "trouble 1");
        futureIsExceptionally(f3, "trouble 2");
        futureIsExceptionally(f5, "trouble 3");

        Resource r2 = pendingIsReady(f2);
        Resource r4 = pendingIsReady(f4);
        Assert.assertNotEquals("Get different resources", r2, r4);

        check(queue).queueSize(2).idleSize(0);
        check(rs).requestsCount(0).activeCount(2);

        queue.release(r2);
        queue.release(r4);

        check(queue).queueSize(2).idleSize(2);
        check(rs).requestsCount(0).activeCount(2);

        queue.close();
        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void exceptionallyPendingAfterCloseTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 0);

        // first acquire is pending
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        check(rs).requestsCount(1).activeCount(0);
        check(queue).queueSize(1).idleSize(0);

        // Closing of queue doesn't affect to active objects, but clean queue stats
        queue.close();
        check(rs).requestsCount(1).activeCount(0);
        check(queue).queueSize(0).idleSize(0);

        futureIsPending(first);

        // After complete object to closed queue
        // object will be released and future will be canceled
        rs.completeNextWithException(new RuntimeException("big problem"));
        futureIsCanceled(first, QUEUE_IS_CLOSED);

        check(queue).queueSize(0).idleSize(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void simpleWaitingRequests() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1);

        Assert.assertEquals("Validate queue limit", 1, queue.getTotalLimit());
        Assert.assertEquals("Validate waitings limit", WaitingQueue.WAITINGS_LIMIT_FACTOR, queue.getWaitingLimit());

        check(rs).requestsCount(0).activeCount(0);
        check(queue).queueSize(0).idleSize(0).waitingsCount(0);

        // Make first request and get pending future
        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        check(queue).queueSize(1).idleSize(0).waitingsCount(0);

        // Make few requests for fill waiting queue
        Deque<CompletableFuture<Resource>> waitings = new ArrayDeque<>(queue.getWaitingLimit());
        for (int idx = 0; idx < queue.getWaitingLimit(); idx += 1) {
            waitings.offer(pendingFuture(acquire(queue)));
        }

        check(rs).requestsCount(1).activeCount(0);
        check(queue).queueSize(1).idleSize(0).waitingsCount(WaitingQueue.WAITINGS_LIMIT_FACTOR);

        // When wainting queue is filled - next poll must be rejected
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        // Complete first pending resource
        rs.completeNext();
        check(rs).requestsCount(0).activeCount(1);
        check(queue).queueSize(1).idleSize(0).waitingsCount(WaitingQueue.WAITINGS_LIMIT_FACTOR);

        Resource r1 = pendingIsReady(first);
        Resource next = r1;
        while (!waitings.isEmpty()) {
            // After release resource must be moved to next waiting future
            queue.release(next);
            CompletableFuture<Resource> waiting = waitings.poll();
            Assert.assertNotNull(waiting);
            next = pendingIsReady(waiting);

            Assert.assertEquals("All waitings got single resource ", r1, next);
            check(rs).requestsCount(0).activeCount(1);
        }

        queue.delete(next);

        queue.close();

        check(queue).queueSize(0).idleSize(0).waitingsCount(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void canceledWaitingTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 3);

        CompletableFuture<Resource> f1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w2 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w3 = pendingFuture(acquire(queue));

        check(queue).queueSize(1).idleSize(0).waitingsCount(3);
        rs.completeNext();

        Resource r1 = pendingIsReady(f1);
        queue.release(r1);

        check(queue).queueSize(1).idleSize(0).waitingsCount(2);

        Resource r2 = pendingIsReady(w1);
        Assert.assertEquals("Next waiting got same resource ", r1, r2);

        // Cancellation immediately removes the waiter and frees a waiting slot.
        Assert.assertTrue(w2.cancel(true));
        check(queue).queueSize(1).idleSize(0).waitingsCount(1);

        // The next released resource goes directly to the remaining waiter.
        queue.release(r2);

        check(queue).queueSize(1).idleSize(0).waitingsCount(0);
        Resource r3 = pendingIsReady(w3);
        Assert.assertEquals("Next waiting got same resource ", r1, r3);

        queue.delete(r3);
        queue.close();

        check(queue).queueSize(0).idleSize(0).waitingsCount(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void cancelledWaitingFreesFullQueueSlotTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 2);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();
        Resource resource = pendingIsReady(first);

        CompletableFuture<Resource> cancelled = pendingFuture(acquire(queue));
        CompletableFuture<Resource> remaining = pendingFuture(acquire(queue));
        check(queue).waitingsCount(2);
        exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

        Assert.assertTrue(cancelled.cancel(true));
        check(queue).waitingsCount(1);
        CompletableFuture<Resource> replacement = pendingFuture(acquire(queue));
        check(queue).waitingsCount(2);

        queue.release(resource);
        Resource next = pendingIsReady(remaining);
        Assert.assertSame(resource, next);
        queue.release(next);
        Resource last = pendingIsReady(replacement);
        Assert.assertSame(resource, last);

        queue.delete(last);
        queue.close();
        check(queue).queueSize(0).waitingsCount(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void cancelDuplicatedWaitingAcquireRemovesBothReservationsTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 2);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();
        Resource resource = pendingIsReady(first);

        CompletableFuture<Resource> duplicated = new CompletableFuture<>();
        queue.acquire(duplicated);
        queue.acquire(duplicated);
        check(queue).waitingsCount(2);

        Assert.assertTrue(duplicated.cancel(true));
        check(queue).queueSize(1).idleSize(0).waitingsCount(0);

        queue.release(resource);
        check(queue).queueSize(1).idleSize(1).waitingsCount(0);

        queue.close();
        check(queue).queueSize(0).idleSize(0).waitingsCount(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void completedWaitingIsRemovedImmediatelyTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 2);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        CompletableFuture<Resource> waiting = pendingFuture(acquire(queue));
        check(queue).waitingsCount(1);

        waiting.completeExceptionally(new RuntimeException("caller stopped waiting"));
        check(queue).waitingsCount(0);

        rs.completeNext();
        Resource resource = pendingIsReady(first);
        queue.release(resource);
        check(queue).queueSize(1).idleSize(1).waitingsCount(0);

        queue.close();
    }

    @Test
    public void canceledWaitingAfterRequeueDoesNotConsumeReleasedResourceTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 2, 1);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        CompletableFuture<Resource> second = pendingFuture(acquire(queue));
        rs.completeNext().completeNext();
        Resource firstResource = pendingIsReady(first);
        Resource secondResource = pendingIsReady(second);

        CompletableFuture<Resource> waiting = pendingFuture(acquire(queue));
        check(queue).waitingsCount(1);

        // Reducing the limit polls and requeues the waiter because both resources are in use.
        queue.updateLimits(1, 1);
        check(queue).waitingsCount(1);

        waiting.cancel(true);
        check(queue).waitingsCount(0);

        queue.release(firstResource);
        queue.release(secondResource);
        check(queue).queueSize(1).idleSize(1).waitingsCount(0);

        queue.close();
    }

    @Test
    public void cancellationWhileResizeHasDequeuedWaiterFreesSlot() throws Exception {
        ResourceHandler rs = new ResourceHandler();
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 1)) {
            CompletableFuture<Resource> first = pendingFuture(acquire(queue));
            rs.completeNext();
            Resource held = pendingIsReady(first);

            AtomicReference<Thread> resizeThread = new AtomicReference<>();
            CompletableFuture<Void> detached = new CompletableFuture<>();
            CountDownLatch resumeResize = new CountDownLatch(1);
            CompletableFuture<Resource> waiting = new CompletableFuture<Resource>() {
                @Override
                public boolean isDone() {
                    // This is the first check after updateLimits has detached the oldest waiter.
                    if (Thread.currentThread() == resizeThread.get() && detached.complete(null)) {
                        try {
                            Assert.assertTrue("Resize did not resume", resumeResize.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException ex) {
                            Thread.currentThread().interrupt();
                            throw new AssertionError(ex);
                        }
                    }
                    return super.isDone();
                }
            };
            queue.acquire(waiting);
            exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);

            Future<?> resize = worker.submit(() -> {
                resizeThread.set(Thread.currentThread());
                queue.updateLimits(1, 1);
            });
            CompletableFuture<Resource> replacement;
            try {
                detached.get(5, TimeUnit.SECONDS);
                Assert.assertTrue(waiting.cancel(false));
                replacement = new CompletableFuture<>();
                queue.acquire(replacement);
                Assert.assertFalse("The replacement should wait for the checked-out resource: " + replacement,
                        replacement.isDone());
                exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);
            } finally {
                resumeResize.countDown();
            }
            resize.get(5, TimeUnit.SECONDS);

            queue.release(held);
            Assert.assertSame(held, pendingIsReady(replacement));
            check(queue).waitingsCount(0);
            queue.delete(held);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    public void updateLimitsDequeuesOldestWaiterAtFrontTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 2, 2);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        CompletableFuture<Resource> second = pendingFuture(acquire(queue));
        rs.completeNext().completeNext();
        Resource firstResource = pendingIsReady(first);
        Resource secondResource = pendingIsReady(second);

        CompletableFuture<Resource> oldestWaiting = pendingFuture(acquire(queue));
        CompletableFuture<Resource> laterWaiting = pendingFuture(acquire(queue));
        check(queue).waitingsCount(2);

        // With both resources in use, the oldest waiter cannot reserve a new resource.
        // It must remain ahead of the later waiter when it is returned to the queue.
        queue.updateLimits(1, 2);
        check(queue).waitingsCount(2);

        queue.release(firstResource);
        Assert.assertSame(firstResource, pendingIsReady(oldestWaiting));
        futureIsPending(laterWaiting);

        queue.release(secondResource);
        Assert.assertSame(secondResource, pendingIsReady(laterWaiting));

        queue.delete(firstResource);
        queue.delete(secondResource);
        queue.close();
        check(queue).queueSize(0).idleSize(0).waitingsCount(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void closeRemovesWaitingCountImmediatelyTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 3);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        CompletableFuture<Resource> firstWaiting = pendingFuture(acquire(queue));
        CompletableFuture<Resource> middleWaiting = pendingFuture(acquire(queue));
        CompletableFuture<Resource> lastWaiting = pendingFuture(acquire(queue));
        check(queue).waitingsCount(3);

        queue.close();
        futureIsCanceled(firstWaiting, QUEUE_IS_CLOSED);
        futureIsCanceled(middleWaiting, QUEUE_IS_CLOSED);
        futureIsCanceled(lastWaiting, QUEUE_IS_CLOSED);
        check(queue).queueSize(0).waitingsCount(0);

        rs.completeNext();
        futureIsCanceled(first, QUEUE_IS_CLOSED);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void concurrentCancelAndCloseRemovesAllWaitingAcquiresTest() throws InterruptedException {
        final int waitingCount = 64;
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, waitingCount);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        rs.completeNext();
        Resource resource = pendingIsReady(first);

        List<CompletableFuture<Resource>> waitings = new ArrayList<>();
        for (int idx = 0; idx < waitingCount; idx++) {
            CompletableFuture<Resource> waiting = new CompletableFuture<>();
            queue.acquire(waiting);
            waitings.add(waiting);
        }
        check(queue).waitingsCount(waitingCount);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicReference<Throwable> workerFailure = new AtomicReference<>();

        Thread cancellation = new Thread(() -> {
            ready.countDown();
            try {
                Assert.assertTrue("Cancellation worker did not start", start.await(5, TimeUnit.SECONDS));
                for (CompletableFuture<Resource> waiting : waitings) {
                    waiting.cancel(true);
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                workerFailure.compareAndSet(null, ex);
            } catch (Throwable th) {
                workerFailure.compareAndSet(null, th);
            }
        }, "waiting-queue-cancellation-test");
        Thread closing = new Thread(() -> {
            ready.countDown();
            try {
                Assert.assertTrue("Close worker did not start", start.await(5, TimeUnit.SECONDS));
                queue.close();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                workerFailure.compareAndSet(null, ex);
            } catch (Throwable th) {
                workerFailure.compareAndSet(null, th);
            }
        }, "waiting-queue-close-test");
        cancellation.setDaemon(true);
        closing.setDaemon(true);
        cancellation.start();
        closing.start();

        boolean workersReady = ready.await(5, TimeUnit.SECONDS);
        start.countDown();
        cancellation.join(5000);
        closing.join(5000);

        Assert.assertTrue("Workers did not become ready", workersReady);
        Assert.assertFalse("Cancellation worker did not finish", cancellation.isAlive());
        Assert.assertFalse("Close worker did not finish", closing.isAlive());
        Assert.assertNull("Concurrent worker failed", workerFailure.get());
        check(queue).queueSize(1).idleSize(0).waitingsCount(0);
        for (CompletableFuture<Resource> waiting : waitings) {
            Assert.assertTrue("Waiting future is terminal", waiting.isDone());
        }

        queue.release(resource);
        check(queue).queueSize(0).idleSize(0).waitingsCount(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void cancellationRacingWithReleasePreservesWaitingCapacity() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        try {
            for (int attempt = 0; attempt < 32; attempt++) {
                checkCancellationRacingWithRelease(workers);
            }
        } finally {
            workers.shutdownNow();
        }
    }

    private void checkCancellationRacingWithRelease(ExecutorService workers) throws Exception {
        ResourceHandler handler = new ResourceHandler();
        try (WaitingQueue<Resource> queue = new WaitingQueue<>(handler, 1, 2)) {
            CompletableFuture<Resource> first = pendingFuture(acquire(queue));
            handler.completeNext();
            Resource held = pendingIsReady(first);
            CompletableFuture<Resource> contested = pendingFuture(acquire(queue));
            CompletableFuture<Resource> surviving = pendingFuture(acquire(queue));

            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch start = new CountDownLatch(1);
            Future<Boolean> cancelled = workers.submit(() -> {
                ready.countDown();
                Assert.assertTrue(start.await(5, TimeUnit.SECONDS));
                return contested.cancel(false);
            });
            Future<?> released = workers.submit(() -> {
                ready.countDown();
                Assert.assertTrue(start.await(5, TimeUnit.SECONDS));
                queue.release(held);
                return null;
            });
            boolean bothReady = ready.await(5, TimeUnit.SECONDS);
            start.countDown();
            Assert.assertTrue("Both workers should be ready", bothReady);
            released.get(5, TimeUnit.SECONDS);
            if (cancelled.get(5, TimeUnit.SECONDS)) {
                Assert.assertTrue(contested.isCancelled());
            } else {
                Assert.assertSame(held, pendingIsReady(contested));
                queue.release(held);
            }
            Assert.assertSame(held, pendingIsReady(surviving));

            CompletableFuture<Resource> next = pendingFuture(acquire(queue));
            CompletableFuture<Resource> last = pendingFuture(acquire(queue));
            exceptionallyFuture(acquire(queue), LIMIT_EXCEEDED);
            queue.release(held);
            Assert.assertSame(held, pendingIsReady(next));
            queue.release(held);
            Assert.assertSame(held, pendingIsReady(last));
            queue.release(held);
        }
    }

    @Test
    public void immediatellyCompletedWaitingsTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 9999);

        @SuppressWarnings("unchecked")
        CompletableFuture<Resource>[] wa = (CompletableFuture<Resource>[]) new CompletableFuture<?>[10000];
        for (int idx = 0; idx < 10000; idx++) {
            wa[idx] = new CompletableFuture<>();
            queue.acquire(wa[idx]);
            wa[idx].thenAccept(queue::release);
        }

        check(queue).queueSize(1).idleSize(0).waitingsCount(9999);
        rs.completeNext(); // all 10000 acquires must be completed immediatelly
        check(queue).queueSize(1).idleSize(1).waitingsCount(0);

        queue.close();
        check(queue).queueSize(0).idleSize(0).waitingsCount(0);
        check(rs).requestsCount(0).activeCount(0);
    }

    @Test
    public void immediatellyCompletedOtherTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 2, 3);

        CompletableFuture<Resource> r1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> r2 = pendingFuture(acquire(queue));
        check(queue).queueSize(2).idleSize(0).waitingsCount(0);

        rs.completeNext().completeNext();
        Resource a = pendingIsReady(r1);
        Resource b = pendingIsReady(r2);
        check(queue).queueSize(2).idleSize(0).waitingsCount(0);

        CompletableFuture<Resource> w1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w2 = pendingFuture(acquire(queue));
        w1.thenAccept(ignored -> queue.release(b));
        check(queue).queueSize(2).idleSize(0).waitingsCount(2);

        queue.release(a);

        Assert.assertSame(a, pendingIsReady(w1));
        Assert.assertSame(b, pendingIsReady(w2));
        check(queue).queueSize(2).idleSize(0).waitingsCount(0);
    }

    @Test
    public void currentReleaseBeforeOtherMustNotBeLost() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 2, 3);

        CompletableFuture<Resource> first = pendingFuture(acquire(queue));
        CompletableFuture<Resource> second = pendingFuture(acquire(queue));
        rs.completeNext().completeNext();
        Resource a = pendingIsReady(first);
        Resource b = pendingIsReady(second);

        CompletableFuture<Resource> waiting = pendingFuture(acquire(queue));
        waiting.thenAccept(ignored -> {
            queue.release(a);
            queue.release(b);
        });

        queue.release(a);

        Assert.assertSame(a, pendingIsReady(waiting));
        check(queue).queueSize(2).idleSize(2).waitingsCount(0);
    }

    @Test
    public void checkWaitingAfterDeleteTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 5);

        CompletableFuture<Resource> f1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w2 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w3 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w4 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w5 = pendingFuture(acquire(queue));

        check(queue).queueSize(1).idleSize(0).waitingsCount(5);
        rs.completeNext();
        check(rs).requestsCount(0).activeCount(1);

        Resource r1 = pendingIsReady(f1);

        // After deleting current resource queue must create new pending to complete waiting
        queue.delete(r1);

        check(rs).requestsCount(1).activeCount(0);
        check(queue).queueSize(1).idleSize(0).waitingsCount(4);
        futureIsPending(w1);
        futureIsPending(w2);
        futureIsPending(w3);
        futureIsPending(w4);

        rs.completeNext();
        check(rs).requestsCount(0).activeCount(1);
        check(queue).queueSize(1).idleSize(0).waitingsCount(4);

        Resource r2 = pendingIsReady(w1);
        futureIsPending(w2);
        futureIsPending(w3);
        w3.cancel(true);

        Assert.assertNotEquals("After deleting waiting got different resource ", r1, r2);

        queue.delete(r2);
        check(rs).requestsCount(1).activeCount(0);

        // If pending completed with exception - next waiting got that trouble
        rs.completeNextWithException(new RuntimeException("Trouble"));
        futureIsExceptionally(w2, "Trouble");

        check(rs).requestsCount(1).activeCount(0);

        rs.completeNext();

        Resource r4 = pendingIsReady(w4);
        futureIsPending(w5);

        Assert.assertNotEquals("After deleting waiting got different resource ", r2, r4);
        check(rs).requestsCount(0).activeCount(1);
        check(queue).queueSize(1).idleSize(0).waitingsCount(1);

        queue.delete(r4);

        // After canceling of pending waiting queue will move resource to idle
        check(rs).requestsCount(1).activeCount(0);
        w5.cancel(true);
        rs.completeNext();

        check(rs).requestsCount(0).activeCount(1);
        check(queue).queueSize(1).idleSize(1).waitingsCount(0);

        queue.close();
    }

    @Test
    public void cleanWaitingAfterClosingTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 1, 2);

        CompletableFuture<Resource> f1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> w1 = pendingFuture(acquire(queue));

        rs.completeNext();
        Resource r1 = pendingIsReady(f1);

        // After closing all waitings will be canceled
        queue.close();

        check(rs).requestsCount(0).activeCount(1);

        futureIsCanceled(w1, QUEUE_IS_CLOSED);

        queue.release(r1);
    }

    @Test
    public void validateQueueArguments() {
        IllegalArgumentException ex1 = Assert.assertThrows("Invalid max size expected", IllegalArgumentException.class,
                () -> new WaitingQueue<>(new ResourceHandler(), 0, 3)
        );
        Assert.assertEquals("WaitingQueue max size (0) must be positive", ex1.getMessage());

        IllegalArgumentException ex2 = Assert.assertThrows("Invalid handler expected", IllegalArgumentException.class,
                () -> new WaitingQueue<>(null, 1, 3)
        );
        Assert.assertEquals("WaitingQueue handler must be not null", ex2.getMessage());
    }

    @Test
    public void testColdIterator() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 5);

        CompletableFuture<Resource> f1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f2 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f3 = pendingFuture(acquire(queue));

        rs.completeNext().completeNext().completeNext();

        Resource r1 = pendingIsReady(f1);
        Resource r2 = pendingIsReady(f2);
        Resource r3 = pendingIsReady(f3);

        Iterator<Resource> cold = queue.coldIterator();
        Assert.assertFalse("All of resources in use, nothing is cold", cold.hasNext());

        queue.release(r1);
        queue.release(r3);
        queue.release(r2);

        cold = queue.coldIterator();

        Assert.assertTrue("There is next cold resource", cold.hasNext());
        Assert.assertEquals("Next cold resource is r1", r1, cold.next());
        Assert.assertTrue("There is next cold resource", cold.hasNext());
        Assert.assertEquals("Next cold resource is r3", r3, cold.next());
        Assert.assertTrue("There is next cold resource", cold.hasNext());
        Assert.assertEquals("Next cold resource is r2", r2, cold.next());

        Assert.assertFalse("There isn't cold resource", cold.hasNext());

        queue.close();
    }

    @Test
    public void testRemoveColdResources() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 5);

        CompletableFuture<Resource> f1 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f2 = pendingFuture(acquire(queue));
        CompletableFuture<Resource> f3 = pendingFuture(acquire(queue));

        rs.completeNext().completeNext().completeNext();
        check(rs).activeCount(3);

        check(queue).queueSize(3).idleSize(0);
        Resource r1 = pendingIsReady(f1);
        Resource r2 = pendingIsReady(f2);
        Resource r3 = pendingIsReady(f3);

        Iterator<Resource> cold = queue.coldIterator();
        Assert.assertFalse("All of resources in use, nothing is cold", cold.hasNext());
        // remove without next() do nothing
        cold.remove();

        queue.release(r1);

        check(queue).queueSize(3).idleSize(1);
        cold = queue.coldIterator();
        Assert.assertTrue("There is next cold resource", cold.hasNext());
        Assert.assertEquals("Next cold resource is r1", r1, cold.next());
        cold.remove();

        check(rs).activeCount(2);
        check(queue).queueSize(2).idleSize(0);
        Assert.assertFalse("There isn't cold resource", cold.hasNext());

        queue.release(r2);
        queue.release(r3);

        check(queue).queueSize(2).idleSize(2);
        cold = queue.coldIterator();

        Assert.assertTrue("There is next cold resource", cold.hasNext());
        Assert.assertEquals("Next cold resource is r2", r2, cold.next());
        Assert.assertTrue("There is next cold resource", cold.hasNext());
        Assert.assertEquals("Next cold resource is r3", r3, cold.next());

        check(queue).queueSize(2).idleSize(2);
        // acquire the hottest resource r3
        Resource r4 = readyFuture(acquire(queue));
        check(queue).queueSize(2).idleSize(1);

        // try to remove already used resource - nothing is changed
        cold.remove();
        check(rs).activeCount(2);
        check(queue).queueSize(2).idleSize(1);

        queue.delete(r4);

        queue.close();
    }

    @Test
    public void alreadyCompletedFutureTest() {
        ResourceHandler rs = new ResourceHandler();
        WaitingQueue<Resource> queue = new WaitingQueue<>(rs, 2, 5);

        CompletableFuture<Resource> f1 = pendingFuture(acquire(queue));
        rs.completeNext();
        Resource r1 = pendingIsReady(f1);

        queue.release(r1);

        check(queue).queueSize(1).idleSize(1);

        CompletableFuture<Resource> doneFuture1 = new CompletableFuture<>();
        doneFuture1.completeExceptionally(new RuntimeException("pre-completed"));

        queue.acquire(doneFuture1);

        // safeAcquireObject fails on pre-completed future, nothing is changed
        check(queue).queueSize(1).idleSize(1);

        Assert.assertTrue("Pre-completed future remains done", doneFuture1.isDone());

        // Acquire the idle resources normally
        Resource r2 = readyFuture(acquire(queue));
        Assert.assertSame(r1, r2);

        CompletableFuture<Resource> doneFuture2 = new CompletableFuture<>();
        queue.acquire(doneFuture2);
        // doneFuture2 is not done yet, so pool creates pending request
        check(queue).queueSize(2).idleSize(0);

        doneFuture2.completeExceptionally(new RuntimeException("pre-completed2"));

        // dontFuture2 is already done, so just moves a new resource to idle
        rs.completeNext();
        check(queue).queueSize(2).idleSize(1);

        queue.delete(r2);
        queue.close();
    }
}
