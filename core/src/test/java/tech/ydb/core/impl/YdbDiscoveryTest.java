package tech.ydb.core.impl;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import com.google.protobuf.ByteString;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import tech.ydb.core.StatusCode;
import tech.ydb.core.UnexpectedResultException;
import tech.ydb.core.grpc.GrpcTransport;
import tech.ydb.core.impl.auth.AuthCallOptions;
import tech.ydb.core.impl.pool.EndpointRecord;
import tech.ydb.core.impl.pool.ManagedChannelFactory;
import tech.ydb.core.impl.pool.Piles;
import tech.ydb.proto.discovery.DiscoveryProtos;
import tech.ydb.proto.discovery.v1.DiscoveryServiceGrpc;


/**
 *
 * @author Aleksandr Gorshenin
 */
public class YdbDiscoveryTest {
    private final MockedClock clock = MockedClock.create(ZoneId.of("UTC"));
    private final MockedScheduler scheduler = new MockedScheduler(clock);
    private final ManagedChannel channel = Mockito.mock(ManagedChannel.class);
    private final ManagedChannelFactory channelFactory = Mockito.mock(ManagedChannelFactory.class);

    @Before
    public void setUp() throws InterruptedException {
        Mockito.when(channel.getState(Mockito.anyBoolean())).thenReturn(ConnectivityState.READY);
        Mockito.when(channel.shutdown()).thenReturn(channel);
        Mockito.when(channel.shutdownNow()).thenReturn(channel);
        Mockito.when(channel.awaitTermination(Mockito.anyLong(), Mockito.any())).thenReturn(true);

        Mockito.when(channelFactory.newManagedChannel(Mockito.any(), Mockito.anyInt(), Mockito.isNull())).thenReturn(channel);
    }

    private <T extends Throwable> T checkFutureException(CompletableFuture<Boolean> f, String message, Class<T> clazz) {
        CompletionException ce = Assert.assertThrows(CompletionException.class, f::join);
        Assert.assertNotNull(ce.getCause());
        Assert.assertTrue(ce.getCause() instanceof IllegalStateException);

        IllegalStateException ex = (IllegalStateException) ce.getCause();
        Assert.assertEquals(message, ex.getMessage());
        if (clazz == null) {
            Assert.assertNull(ex.getCause());
            return null;
        }

        Assert.assertTrue(clazz.isAssignableFrom(ex.getCause().getClass()));
        return clazz.cast(ex.getCause());
    }

    private CompletableFuture<Boolean> createWaitingFuture(YdbDiscovery discovery) {
        return CompletableFuture.supplyAsync(() -> {
            discovery.waitReady(100);
            return Boolean.TRUE;
        });
    }

    private void verifyDiscoveryCount(int times) {
        Mockito.verify(channel, Mockito.times(times)).newCall(
                Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()
        );
    }


    @Test
    public void baseTest() {
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("localhost", 12340)));

        scheduler.hasNoTasks();

        YdbDiscovery discovery = new YdbDiscovery(new TestHandler(), scheduler, "/base", Duration.ofMillis(100));
        discovery.start();

        verifyDiscoveryCount(0);
        scheduler.hasTasksCount(1).runNextTask();
        verifyDiscoveryCount(1);

        discovery.waitReady(-1);
        discovery.stop();

        // stop is idempotent operation
        discovery.stop();
    }

    @Test
    public void baseDiscoveryForcing() {
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("localhost", 12340)))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("localhost", 12340)))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("localhost", 12340)));

        Duration tick = Duration.ofSeconds(5); // == YdbDiscovery.DISCOVERY_PERIOD_MIN_SECONDS
        Duration normal = Duration.ofSeconds(60); // == YdbDiscovery.DISCOVERY_PERIOD_NORMAL_SECONDS

        TestHandler handler = new TestHandler();
        handler.force = false;

        scheduler.hasNoTasks();

        YdbDiscovery discovery = new YdbDiscovery(handler, scheduler, "/forcing", Duration.ofMillis(100));

        discovery.start();
        // first discovery
        verifyDiscoveryCount(0);
        scheduler.hasTasksCount(1).runNextTask();
        verifyDiscoveryCount(1);

        // few next ticks will be dumped
        Instant started = clock.instant();
        Instant lastUpdate = started;

        scheduler.hasTasksCount(1).runNextTask();
        while (!clock.instant().isAfter(started.plus(normal))) {
            verifyDiscoveryCount(1);

            Assert.assertFalse(clock.instant() + " must be after " + lastUpdate.plus(tick),
                    clock.instant().isBefore(lastUpdate.plus(tick)));
            lastUpdate = clock.instant();

            scheduler.hasTasksCount(1).runNextTask();
        }

        // second discovery
        verifyDiscoveryCount(2);
        scheduler.hasTasksCount(1);

        // force discovery
        handler.force = true;

        scheduler.runNextTask();
        verifyDiscoveryCount(3);

        discovery.stop();
    }

    @Test
    public void waitWaitingTest() {
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("localhost", 12340)));

        scheduler.hasNoTasks();

        final YdbDiscovery discovery = new YdbDiscovery(new TestHandler(), scheduler, "/wait", Duration.ofMillis(500));
        discovery.start();

        scheduler.hasTasksCount(1);

        CompletableFuture<Boolean> req1 = createWaitingFuture(discovery);
        CompletableFuture<Boolean> req2 = createWaitingFuture(discovery);
        Assert.assertFalse(req1.isDone());
        Assert.assertFalse(req2.isDone());

        verifyDiscoveryCount(0);
        scheduler.runNextTask();
        verifyDiscoveryCount(1);

        Assert.assertTrue(req1.join());
        Assert.assertTrue(req1.join());

        CompletableFuture<Boolean> req3 = createWaitingFuture(discovery);
        CompletableFuture<Boolean> req4 = createWaitingFuture(discovery);

        Assert.assertTrue(req3.join());
        Assert.assertTrue(req4.join());

        discovery.stop();
    }

    @Test
    public void readyOnlyAfterEndpointsAreHandledTest() throws InterruptedException {
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("localhost", 12340)));

        CountDownLatch handlingStarted = new CountDownLatch(1);
        CountDownLatch handlingAllowed = new CountDownLatch(1);
        TestHandler handler = new TestHandler() {
            @Override
            public CompletableFuture<Boolean> handleEndpoints(List<EndpointRecord> endpoints, Piles piles,
                    String selfLocation) {
                try {
                    handlingStarted.countDown();
                    Assert.assertTrue(handlingAllowed.await(1, TimeUnit.SECONDS));
                    return CompletableFuture.completedFuture(Boolean.TRUE);
                } catch (InterruptedException ex) {
                    throw new AssertionError("interrupted", ex);
                }
            }
        };

        YdbDiscovery discovery = new YdbDiscovery(handler, scheduler, "/ready", Duration.ofMillis(100));
        discovery.start();

        // the first discovery is blocked in the endpoints handling
        CompletableFuture<MockedScheduler> firstDiscovery = CompletableFuture.supplyAsync(scheduler::runNextTask);
        Assert.assertTrue(handlingStarted.await(1, TimeUnit.SECONDS));

        // endpoints are not applied yet, so discovery must not be ready and waiting must not be blocked
        IllegalStateException ex = Assert.assertThrows(IllegalStateException.class, () -> discovery.waitReady(50));
        Assert.assertEquals("Discovery is not ready", ex.getMessage());

        handlingAllowed.countDown();
        firstDiscovery.join();

        discovery.waitReady(100);
        discovery.stop();
    }

    @Test
    public void failedDiscoveryTest() {
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.unavailable())
                .thenReturn(MockedCall.discoveryInternalError())
                .thenReturn(MockedCall.discovery("self")) // Empty discovery is an error too
                .thenThrow(new RuntimeException("Test io problem"));

        TestHandler handler = new TestHandler();
        handler.force = true;

        scheduler.hasNoTasks();

        YdbDiscovery discovery = new YdbDiscovery(handler, scheduler, "/failed", Duration.ofMillis(100));
        discovery.start();

        // test not ready error
        CompletableFuture<Boolean> req1 = createWaitingFuture(discovery);
        scheduler.hasTasksCount(1);
        Assert.assertFalse(req1.isDone());
        Assert.assertNull(checkFutureException(req1, "Discovery is not ready", null));

        // test discovery status
        CompletableFuture<Boolean> req2 = createWaitingFuture(discovery);
        Assert.assertFalse(req2.isDone());

        scheduler.hasTasksCount(1).runNextTask();
        verifyDiscoveryCount(1);

        UnexpectedResultException ex2 = checkFutureException(req2, "Discovery failed", UnexpectedResultException.class);
        Assert.assertEquals(StatusCode.TRANSPORT_UNAVAILABLE, ex2.getStatus().getCode());

        // test discovery other status
        CompletableFuture<Boolean> req3 = createWaitingFuture(discovery);
        Assert.assertFalse(req3.isDone());

        scheduler.hasTasksCount(1).runNextTask();
        verifyDiscoveryCount(2);

        UnexpectedResultException ex3 = checkFutureException(req3, "Discovery failed", UnexpectedResultException.class);
        Assert.assertEquals(StatusCode.INTERNAL_ERROR, ex3.getStatus().getCode());

        // test empty discovery
        CompletableFuture<Boolean> req4 = createWaitingFuture(discovery);
        Assert.assertFalse(req4.isDone());

        scheduler.hasTasksCount(1).runNextTask();
        verifyDiscoveryCount(3);

        UnexpectedResultException ex4 = checkFutureException(req4, "Discovery failed", UnexpectedResultException.class);
        Assert.assertEquals(StatusCode.CLIENT_DISCOVERY_FAILED, ex4.getStatus().getCode());

        // test discovery throwable
        CompletableFuture<Boolean> req5 = createWaitingFuture(discovery);
        Assert.assertFalse(req5.isDone());

        scheduler.hasTasksCount(1).runNextTask();
        verifyDiscoveryCount(4);

        UnexpectedResultException ex5 = checkFutureException(req5, "Discovery failed", UnexpectedResultException.class);
        Assert.assertEquals(StatusCode.CLIENT_INTERNAL_ERROR, ex5.getStatus().getCode());
        Assert.assertEquals("Test io problem, code: CLIENT_INTERNAL_ERROR", ex5.getMessage());

        discovery.stop();
    }

    private static ByteString sentHash(MockedCall<DiscoveryProtos.ListEndpointsRequest, ?> call) {
        Assert.assertNotNull("discovery request must be sent", call.getLastMessage());
        return call.getLastMessage().getSnapshotHash();
    }

    @Test
    public void longPollingTest() {
        ByteString h1 = ByteString.copyFromUtf8("h1");
        ByteString h2 = ByteString.copyFromUtf8("h2");
        EndpointRecord e1 = new EndpointRecord("localhost", 12340);
        EndpointRecord e2 = new EndpointRecord("localhost", 12341);

        MockedCall.DiscoveryCall first = MockedCall.discovery(h1, "self", e1);
        MockedCall.DiscoveryCall changed = MockedCall.discovery(h2, "self", e1, e2);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> unchanged
                = MockedCall.deadlineExceeded();
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> stillPolling
                = MockedCall.deadlineExceeded();
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> lastPoll
                = MockedCall.deadlineExceeded();
        MockedCall.DiscoveryCall regular = MockedCall.discovery(h1, "self", e1);
        MockedCall.DiscoveryCall forcedPoll = MockedCall.discovery(h2, "self", e1);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> hashlessForced
                = MockedCall.neverAnswer();

        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(first, changed, unchanged, stillPolling, lastPoll, regular, forcedPoll, hashlessForced);

        List<Integer> applied = new ArrayList<>();
        TestHandler handler = new TestHandler() {
            @Override
            public CompletableFuture<Boolean> handleEndpoints(List<EndpointRecord> list, Piles piles, String self) {
                applied.add(list.size());
                return super.handleEndpoints(list, piles, self);
            }
        };
        YdbDiscovery discovery = new YdbDiscovery(handler, scheduler, "/long", Duration.ofMillis(100));
        discovery.start();

        // the first discovery is hashless and returns a hash: polling starts, 250 ms apart
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(first));
        verifyDiscoveryCount(1);
        Instant lastHashless = clock.instant();

        // (a) hash echo, a changed topology is applied at once, the next poll is queued 250 ms later
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h1, sentHash(changed));
        verifyDiscoveryCount(2);
        scheduler.hasTasksCount(1);

        // (b) DEADLINE_EXCEEDED keeps the same hash for the next poll
        scheduler.runNextTask();
        Assert.assertEquals(h2, sentHash(unchanged));
        scheduler.runNextTask();
        Assert.assertEquals(h2, sentHash(stillPolling));
        verifyDiscoveryCount(4);

        // (c) more than 60 seconds since the last hashless discovery forces the next request to be hashless
        clock.goToFuture(lastHashless.plusSeconds(61));
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h2, sentHash(lastPoll));
        Assert.assertEquals(ByteString.EMPTY, sentHash(regular));
        Assert.assertEquals(Arrays.asList(1, 2, 1), applied);
        verifyDiscoveryCount(6);

        // (d) a forced discovery while polling also makes the next request hashless
        handler.force = true;
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h1, sentHash(forcedPoll));
        Assert.assertEquals(ByteString.EMPTY, sentHash(hashlessForced));
        Assert.assertEquals(Arrays.asList(1, 2, 1, 1), applied);
        verifyDiscoveryCount(8);
        scheduler.hasNoTasks();

        discovery.stop();
        scheduler.hasNoTasks();
    }

    @Test
    public void longPollingBackoffTest() {
        // the first failed poll recovers fast: the hash of the next hashless discovery is used right away;
        // a repeated failed poll backs off: the next hashless discovery's hash is ignored for 60 seconds
        ByteString h1 = ByteString.copyFromUtf8("h1");
        ByteString h3 = ByteString.copyFromUtf8("h3");
        ByteString h4 = ByteString.copyFromUtf8("h4");
        ByteString h5 = ByteString.copyFromUtf8("h5");
        EndpointRecord e1 = new EndpointRecord("localhost", 12340);
        EndpointRecord e2 = new EndpointRecord("localhost", 12341);

        MockedCall.DiscoveryCall first = MockedCall.discovery(h1, "self", e1);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> firstFailure
                = MockedCall.unavailable();
        MockedCall.DiscoveryCall recovery = MockedCall.discovery(h3, "self", e2);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> secondFailure
                = MockedCall.unavailable();
        MockedCall.DiscoveryCall ignored = MockedCall.discovery(h4, "self", e1);
        MockedCall.DiscoveryCall resumed = MockedCall.discovery(h5, "self", e1, e2);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> resumedPoll
                = MockedCall.neverAnswer();

        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(first, firstFailure, recovery, secondFailure, ignored, resumed, resumedPoll);

        YdbDiscovery discovery = new YdbDiscovery(new TestHandler(), scheduler, "/backoff", Duration.ofMillis(100));
        discovery.start();

        scheduler.hasTasksCount(1).runNextTask(); // hashless discovery, returns h1, starts polling
        Assert.assertEquals(ByteString.EMPTY, sentHash(first));

        scheduler.hasTasksCount(1).runNextTask(); // the first poll fails
        Assert.assertEquals(h1, sentHash(firstFailure));

        // the next tick runs a hashless discovery and its hash is adopted at once
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(recovery));

        // the poll with the adopted hash fails again: this is a repeated failure
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h3, sentHash(secondFailure));
        Instant failureTime = clock.instant();

        // a hashless discovery's hash is ignored until 60 s have passed since the repeated failure
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(ignored));
        scheduler.hasTasksCount(1);

        clock.goToFuture(failureTime.plusSeconds(66));
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(resumed));

        // polling resumes using the adopted hash
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h5, sentHash(resumedPoll));

        discovery.stop();
    }

    @Test
    public void longPollingFailureResetTest() {
        // a successful poll between two failures resets the failure state: the second failure is a "first" one again
        ByteString h1 = ByteString.copyFromUtf8("h1");
        ByteString h3 = ByteString.copyFromUtf8("h3");
        ByteString h4 = ByteString.copyFromUtf8("h4");
        EndpointRecord e1 = new EndpointRecord("localhost", 12340);

        MockedCall.DiscoveryCall first = MockedCall.discovery(h1, "self", e1);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> firstFailure
                = MockedCall.unavailable();
        MockedCall.DiscoveryCall recovery = MockedCall.discovery(h3, "self", e1);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> unchanged
                = MockedCall.deadlineExceeded();
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> secondFailure
                = MockedCall.unavailable();
        MockedCall.DiscoveryCall adopted = MockedCall.discovery(h4, "self", e1);
        MockedCall<DiscoveryProtos.ListEndpointsRequest, DiscoveryProtos.ListEndpointsResponse> lastPoll
                = MockedCall.neverAnswer();

        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(first, firstFailure, recovery, unchanged, secondFailure, adopted, lastPoll);

        YdbDiscovery discovery = new YdbDiscovery(new TestHandler(), scheduler, "/reset", Duration.ofMillis(100));
        discovery.start();

        scheduler.hasTasksCount(1).runNextTask(); // hashless discovery
        scheduler.hasTasksCount(1).runNextTask(); // the first poll fails
        Assert.assertEquals(h1, sentHash(firstFailure));
        scheduler.hasTasksCount(1).runNextTask(); // recovery discovery, hash h3 is adopted
        Assert.assertEquals(ByteString.EMPTY, sentHash(recovery));
        scheduler.hasTasksCount(1).runNextTask(); // the poll finishes without changes
        Assert.assertEquals(h3, sentHash(unchanged));
        scheduler.hasTasksCount(1).runNextTask(); // the next poll fails, but it is a first failure again
        Assert.assertEquals(h3, sentHash(secondFailure));

        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(adopted));
        scheduler.hasTasksCount(1).runNextTask(); // the hash is used right away
        Assert.assertEquals(h4, sentHash(lastPoll));

        discovery.stop();
    }

    @Test
    public void stopWhileHandlingEndpointsTest() {
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("localhost", 12340)));

        CompletableFuture<Boolean> handled = new CompletableFuture<>();
        TestHandler handler = new TestHandler() {
            @Override
            public CompletableFuture<Boolean> handleEndpoints(List<EndpointRecord> list, Piles piles, String self) {
                return handled;
            }
        };

        YdbDiscovery discovery = new YdbDiscovery(handler, scheduler, "/stop3", Duration.ofMillis(100));
        discovery.start();
        scheduler.hasTasksCount(1).runNextTask();
        verifyDiscoveryCount(1);
        scheduler.hasNoTasks(); // waiting for the endpoints handling

        discovery.stop();
        handled.complete(Boolean.TRUE);
        scheduler.hasNoTasks(); // the next tick is not scheduled after stop()
    }

    @Test
    public void transportCreationFailureTest() {
        RuntimeException problem = new RuntimeException("Test transport problem");
        TestHandler handler = new TestHandler() {
            @Override
            public GrpcTransport createDiscoveryTransport() {
                throw problem;
            }
        };

        YdbDiscovery discovery = new YdbDiscovery(handler, scheduler, "/transport", Duration.ofMillis(100));
        discovery.start();
        scheduler.hasTasksCount(1).runNextTask();

        RuntimeException cause = checkFutureException(createWaitingFuture(discovery), "Discovery failed",
                RuntimeException.class);
        Assert.assertSame(problem, cause);
        verifyDiscoveryCount(0);
        scheduler.hasTasksCount(1); // the next tick is scheduled

        discovery.stop();
    }

    @Test
    public void longPollingStopTest() {
        ByteString h1 = ByteString.copyFromUtf8("h1");
        EndpointRecord e1 = new EndpointRecord("localhost", 12340);

        // (f.1) stop() cancels a poll that is already queued but not yet sent
        MockedCall.DiscoveryCall first = MockedCall.discovery(h1, "self", e1);
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(first);

        YdbDiscovery queuedPoll = new YdbDiscovery(new TestHandler(), scheduler, "/stop1", Duration.ofMillis(100));
        queuedPoll.start();
        scheduler.hasTasksCount(1).runNextTask(); // hashless discovery, queues a poll in 250 ms
        scheduler.hasTasksCount(1);

        queuedPoll.stop();
        scheduler.hasNoTasks(); // the queued poll was cancelled, it never runs
        verifyDiscoveryCount(1);

        // (f.2) a response that arrives after stop() is ignored: no endpoints are applied, nothing is scheduled
        AtomicReference<Runnable> deferred = new AtomicReference<>();
        MockedCall.DiscoveryCall late = MockedCall.discovery(deferred::set, "self", e1);
        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(late);

        YdbDiscovery lateResult = new YdbDiscovery(new TestHandler(), scheduler, "/stop2", Duration.ofMillis(100));
        lateResult.start();
        scheduler.hasTasksCount(1).runNextTask(); // sends the discovery request, the response is deferred
        Assert.assertNotNull(deferred.get());
        verifyDiscoveryCount(2);

        lateResult.stop();
        scheduler.hasNoTasks();

        deferred.get().run(); // the late result arrives after stop()
        scheduler.hasNoTasks(); // ignored: nothing new is scheduled
        verifyDiscoveryCount(2); // and no new call is made
    }

    private class TestHandler implements YdbDiscovery.Handler {
        private volatile boolean force = false;
        private List<EndpointRecord> endpoints;

        @Override
        public Instant instant() {
            return clock.instant();
        }

        @Override
        public GrpcTransport createDiscoveryTransport() {
            EndpointRecord discovery = new EndpointRecord("unknown", 1234);
            AuthCallOptions options = new AuthCallOptions();
            return new FixedCallOptionsTransport(scheduler, options, "/test", "test_sdk",  Duration.ofSeconds(1),
                    discovery, channelFactory);
        }

        @Override
        public boolean needToForceDiscovery() {
            return force;
        }

        @Override
        public CompletableFuture<Boolean> handleEndpoints(List<EndpointRecord> endpoints, Piles piles, String selfLoc) {
            this.endpoints = endpoints;
            return CompletableFuture.completedFuture(Boolean.TRUE);
        }
    }
}
