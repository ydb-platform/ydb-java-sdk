package tech.ydb.core.impl;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.Any;
import com.google.protobuf.ByteString;
import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import tech.ydb.core.StatusCode;
import tech.ydb.core.UnexpectedResultException;
import tech.ydb.core.grpc.GrpcTransport;
import tech.ydb.core.impl.auth.AuthCallOptions;
import tech.ydb.core.impl.pool.EndpointRecord;
import tech.ydb.core.impl.pool.ManagedChannelFactory;
import tech.ydb.core.impl.pool.Piles;
import tech.ydb.proto.OperationProtos;
import tech.ydb.proto.StatusCodesProtos;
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

    private static MockedCall.DiscoveryCall discovery(ByteString hash, EndpointRecord... endpoints) {
        DiscoveryProtos.ListEndpointsResult.Builder result = DiscoveryProtos.ListEndpointsResult.newBuilder()
                .setSnapshotHash(hash);
        for (EndpointRecord e : endpoints) {
            result.addEndpoints(DiscoveryProtos.EndpointInfo.newBuilder().setAddress(e.getHost()).setPort(e.getPort()));
        }
        OperationProtos.Operation operation = OperationProtos.Operation.newBuilder()
                .setReady(true)
                .setStatus(StatusCodesProtos.StatusIds.StatusCode.SUCCESS)
                .setResult(Any.pack(result.build()))
                .build();
        return reply(Status.OK, DiscoveryProtos.ListEndpointsResponse.newBuilder().setOperation(operation).build());
    }

    private static MockedCall.DiscoveryCall reply(Status status, DiscoveryProtos.ListEndpointsResponse response) {
        return new MockedCall.DiscoveryCall(Runnable::run) {
            @Override
            protected void complete(Listener<DiscoveryProtos.ListEndpointsResponse> listener) {
                if (response != null) {
                    listener.onMessage(response);
                }
                listener.onClose(status, null);
            }
        };
    }

    private static ByteString sentHash(MockedCall<DiscoveryProtos.ListEndpointsRequest, ?> call) {
        ArgumentCaptor<DiscoveryProtos.ListEndpointsRequest> request =
                ArgumentCaptor.forClass(DiscoveryProtos.ListEndpointsRequest.class);
        Mockito.verify(call).sendMessage(request.capture());
        return request.getValue().getSnapshotHash();
    }

    @Test
    public void longPollingTest() {
        ByteString h1 = ByteString.copyFromUtf8("h1");
        ByteString h2 = ByteString.copyFromUtf8("h2");
        EndpointRecord e1 = new EndpointRecord("localhost", 12340);
        EndpointRecord e2 = new EndpointRecord("localhost", 12341);

        MockedCall.DiscoveryCall timeout = reply(Status.DEADLINE_EXCEEDED, null);
        MockedCall.DiscoveryCall first = Mockito.spy(discovery(h1, e1));
        MockedCall.DiscoveryCall unchanged = Mockito.spy(reply(Status.DEADLINE_EXCEEDED, null));
        MockedCall.DiscoveryCall changed = Mockito.spy(discovery(h2, e1, e2));
        MockedCall.DiscoveryCall failed = Mockito.spy(reply(Status.UNAVAILABLE, null));
        MockedCall.DiscoveryCall pessimized = Mockito.spy(discovery(h1, e1));
        MockedCall.DiscoveryCall reset = Mockito.spy(discovery(h1, e1));
        MockedCall.DiscoveryCall repeated = Mockito.spy(discovery(h1, e1));
        MockedCall.DiscoveryCall periodic = Mockito.spy(discovery(h1, e1));

        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(timeout, first, unchanged, changed, failed, pessimized, reset, repeated, periodic);

        TestHandler handler = new TestHandler();
        YdbDiscovery discovery = new YdbDiscovery(handler, scheduler, "/long", Duration.ofMillis(100));
        discovery.start();

        CompletableFuture<Boolean> init = createWaitingFuture(discovery);
        scheduler.hasTasksCount(1).runNextTask();
        checkFutureException(init, "Discovery failed", UnexpectedResultException.class);

        clock.goToFuture(clock.instant().plusSeconds(61));
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(first));

        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h1, sentHash(unchanged));
        verifyDiscoveryCount(3);

        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h1, sentHash(changed));
        Assert.assertEquals(2, handler.endpoints.size());

        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h2, sentHash(failed));

        handler.force = true;
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(pessimized));
        handler.force = false;

        discovery.resetSnapshotHash();
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h1, sentHash(reset));

        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h1, sentHash(repeated));

        clock.goToFuture(clock.instant().plusSeconds(61));
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(ByteString.EMPTY, sentHash(periodic));
        verifyDiscoveryCount(9);

        discovery.stop();
    }

    @Test
    public void longPollingAbortedTest() {
        ByteString h1 = ByteString.copyFromUtf8("h1");
        EndpointRecord e1 = new EndpointRecord("localhost", 12340);
        OperationProtos.Operation abortedOperation = OperationProtos.Operation.newBuilder()
                .setReady(true)
                .setStatus(StatusCodesProtos.StatusIds.StatusCode.ABORTED)
                .build();

        MockedCall.DiscoveryCall aborted = Mockito.spy(reply(Status.OK,
                DiscoveryProtos.ListEndpointsResponse.newBuilder().setOperation(abortedOperation).build()));
        MockedCall.DiscoveryCall repeated = Mockito.spy(discovery(h1, e1));

        Mockito.when(channel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(discovery(h1, e1), aborted, repeated);

        YdbDiscovery discovery = new YdbDiscovery(new TestHandler(), scheduler, "/aborted", Duration.ofMillis(100));
        discovery.start();

        scheduler.hasTasksCount(1).runNextTask();
        // pessimization resets the snapshot hash while the long poll is still waiting
        discovery.resetSnapshotHash();
        scheduler.hasTasksCount(1).runNextTask();
        Assert.assertEquals(h1, sentHash(aborted));
        // TriggerRediscovery: the full discovery is repeated without waiting for the next tick
        Assert.assertEquals(ByteString.EMPTY, sentHash(repeated));
        verifyDiscoveryCount(3);

        discovery.stop();
        scheduler.hasNoTasks();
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
