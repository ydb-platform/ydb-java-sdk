package tech.ydb.query.impl;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.Assert;
import org.junit.ClassRule;
import org.junit.Test;

import tech.ydb.core.Result;
import tech.ydb.core.StatusCode;
import tech.ydb.query.QueryClient;
import tech.ydb.query.QuerySession;
import tech.ydb.table.SessionPoolStats;
import tech.ydb.test.junit4.GrpcTransportRule;

public class QueryClientSessionPoolWaiterTest {
    private static final Duration LONG_ACQUIRE_TIMEOUT = Duration.ofMinutes(1);
    private static final Duration SHORT_ACQUIRE_TIMEOUT = Duration.ofSeconds(3);
    private static final long ASYNC_ASSERTION_TIMEOUT_SECONDS = 10;
    private static final int MAX_QUEUE_FILL_ATTEMPTS = 100;

    @ClassRule
    public static final GrpcTransportRule YDB = new GrpcTransportRule();

    @Test
    public void cancelledPublicWaiterReleasesSaturatedQueueSlotAndPreservesFifo() throws Exception {
        try (QueryClient client = newClient()) {
            QuerySession held = awaitSession(client.createSession(LONG_ACQUIRE_TIMEOUT));
            List<CompletableFuture<Result<QuerySession>>> waiters = new ArrayList<>();
            fillWaitingQueue(client, waiters);

            int cancelledIndex = waiters.size() / 2;
            CompletableFuture<Result<QuerySession>> cancelled = waiters.get(cancelledIndex);
            Assert.assertTrue("The selected waiting acquire should be cancelable", cancelled.cancel(true));

            CompletableFuture<Result<QuerySession>> replacement =
                    acquirePendingWhenQueueHasSlot(client, LONG_ACQUIRE_TIMEOUT);
            List<CompletableFuture<Result<QuerySession>>> liveWaiters = without(waiters, cancelledIndex);
            liveWaiters.add(replacement);

            assertOnlyHeldSession(client);
            Assert.assertNotNull(replacement);
            Assert.assertFalse("The replacement must wait while the only session is held", replacement.isDone());
            drainInFifoOrder(client, held, liveWaiters);
        }
    }

    @Test
    public void timedOutPublicWaiterReleasesSaturatedQueueSlot() throws Exception {
        try (QueryClient client = newClient()) {
            List<CompletableFuture<Result<QuerySession>>> waiters = new ArrayList<>();
            CompletableFuture<Result<QuerySession>> replacement = null;

            try (QuerySession held = awaitSession(client.createSession(LONG_ACQUIRE_TIMEOUT))) {
                try {
                    // Put the timeout acquire into the queue before filling the remaining slots.
                    waiters.add(client.createSession(LONG_ACQUIRE_TIMEOUT));
                    CompletableFuture<Result<QuerySession>> timedOut =
                            client.createSession(SHORT_ACQUIRE_TIMEOUT);
                    waiters.add(timedOut);

                    fillWaitingQueue(client, waiters);
                    Assert.assertFalse("The queue should be observed full before the timed acquire expires", timedOut.isDone());

                    Result<QuerySession> timeoutResult =
                            timedOut.get(ASYNC_ASSERTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    Assert.assertEquals(StatusCode.CLIENT_DEADLINE_EXPIRED, timeoutResult.getStatus().getCode());

                    // The timeout completes the public future before its cancellation callback is
                    // necessarily observed by this thread. Retry only the expected full-queue rejection
                    // until the public API admits a new waiter.
                    replacement = acquirePendingWhenQueueHasSlot(client, LONG_ACQUIRE_TIMEOUT);
                    Assert.assertNotNull(replacement);
                    Assert.assertFalse("The replacement must wait while the only session is held", replacement.isDone());
                    assertOnlyHeldSession(client);
                } finally {
                    for (CompletableFuture<Result<QuerySession>> waiter : waiters) {
                        waiter.cancel(true);
                    }
                    if (replacement != null) {
                        replacement.cancel(true);
                    }
                }
            }
        }
    }

    private static QueryClient newClient() {
        return QueryClient.newClient(YDB)
                .sessionPoolMaxSize(1)
                .build();
    }

    private static QuerySession awaitSession(CompletableFuture<Result<QuerySession>> future) throws Exception {
        Result<QuerySession> result = future.get(ASYNC_ASSERTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Assert.assertTrue("Session creation should succeed: " + result.getStatus(), result.isSuccess());
        return result.getValue();
    }

    private static void fillWaitingQueue(
            QueryClient client, List<CompletableFuture<Result<QuerySession>>> waiters) {
        for (int attempt = 0; attempt < MAX_QUEUE_FILL_ATTEMPTS; attempt += 1) {
            CompletableFuture<Result<QuerySession>> waiter = client.createSession(LONG_ACQUIRE_TIMEOUT);
            if (!waiter.isDone()) {
                waiters.add(waiter);
                continue;
            }

            Result<QuerySession> overflow = waiter.join();
            Assert.assertEquals(
                    "The queue should reject the first acquire beyond its waiting limit",
                    StatusCode.CLIENT_RESOURCE_EXHAUSTED,
                    overflow.getStatus().getCode()
            );
            Assert.assertFalse("The queue should admit at least one waiter", waiters.isEmpty());
            return;
        }

        Assert.fail("The bounded session-pool waiting queue did not reject an overflow acquire");
    }

    private static CompletableFuture<Result<QuerySession>> acquirePendingWhenQueueHasSlot(
            QueryClient client, Duration timeout) throws InterruptedException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(ASYNC_ASSERTION_TIMEOUT_SECONDS);
        while (System.nanoTime() < deadlineNanos) {
            CompletableFuture<Result<QuerySession>> candidate = client.createSession(timeout);
            if (!candidate.isDone()) {
                return candidate;
            }

            Result<QuerySession> result = candidate.join();
            Assert.assertEquals(
                    "A saturated queue may reject only with CLIENT_RESOURCE_EXHAUSTED",
                    StatusCode.CLIENT_RESOURCE_EXHAUSTED,
                    result.getStatus().getCode()
            );
            Thread.sleep(5);
        }

        Assert.fail("No new acquire was admitted after a waiting acquire became terminal");
        return null;
    }

    private static List<CompletableFuture<Result<QuerySession>>> without(
            List<CompletableFuture<Result<QuerySession>>> futures, int excludedIndex) {
        List<CompletableFuture<Result<QuerySession>>> result = new ArrayList<>(futures.size() - 1);
        for (int i = 0; i < futures.size(); i += 1) {
            if (i != excludedIndex) {
                result.add(futures.get(i));
            }
        }
        return result;
    }

    private static void assertOnlyHeldSession(QueryClient client) {
        SessionPoolStats stats = client.getSessionPoolStats();
        Assert.assertEquals("The only session remains acquired", 1, stats.getAcquiredCount());
        Assert.assertEquals("No session should be idle while the held session is open", 0, stats.getIdleCount());
    }

    private static void drainInFifoOrder(
            QueryClient client,
            QuerySession held,
            List<CompletableFuture<Result<QuerySession>>> waiters) throws Exception {
        String heldId = held.getId();
        QuerySession current = held;
        for (int i = 0; i < waiters.size(); i += 1) {
            current.close();

            Result<QuerySession> result = waiters.get(i).get(ASYNC_ASSERTION_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            Assert.assertTrue("The next live waiter should receive the released session", result.isSuccess());
            QuerySession next = result.getValue();
            Assert.assertEquals("The pool should hand off the same session in FIFO order", heldId, next.getId());

            for (int j = i + 1; j < waiters.size(); j += 1) {
                Assert.assertFalse("A later waiter must remain pending", waiters.get(j).isDone());
            }
            current = next;
        }

        current.close();
        Assert.assertEquals(0, client.getSessionPoolStats().getAcquiredCount());
        Assert.assertEquals(1, client.getSessionPoolStats().getIdleCount());
    }
}
