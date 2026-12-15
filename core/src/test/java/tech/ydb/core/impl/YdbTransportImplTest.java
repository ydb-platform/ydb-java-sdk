package tech.ydb.core.impl;

import java.time.Duration;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import io.grpc.ConnectivityState;
import io.grpc.ManagedChannel;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import tech.ydb.core.Result;
import tech.ydb.core.StatusCode;
import tech.ydb.core.UnexpectedResultException;
import tech.ydb.core.grpc.GrpcRequestSettings;
import tech.ydb.core.grpc.GrpcTransport;
import tech.ydb.core.grpc.GrpcTransportBuilder;
import tech.ydb.core.grpc.YdbHeaders;
import tech.ydb.core.impl.pool.EndpointRecord;
import tech.ydb.core.impl.pool.ManagedChannelFactory;
import tech.ydb.core.operation.OperationBinder;
import tech.ydb.core.tracing.NoopTracer;
import tech.ydb.core.tracing.Span;
import tech.ydb.core.tracing.SpanKind;
import tech.ydb.core.tracing.Tracer;
import tech.ydb.core.utils.Version;
import tech.ydb.proto.discovery.DiscoveryProtos;
import tech.ydb.proto.discovery.v1.DiscoveryServiceGrpc;

/**
 *
 * @author Aleksandr Gorshenin
 */
public class YdbTransportImplTest {
    private final ScheduledExecutorService testScheduler = Executors.newSingleThreadScheduledExecutor();
    private final ManagedChannel discoveryChannel = Mockito.mock(ManagedChannel.class);
    private final ManagedChannel transportChannel = Mockito.mock(ManagedChannel.class);
    private final ManagedChannelFactory channelFactory = Mockito.mock(ManagedChannelFactory.class);

    @Before
    public void setUp() throws InterruptedException {
        Mockito.when(discoveryChannel.getState(Mockito.anyBoolean())).thenReturn(ConnectivityState.READY);
        Mockito.when(discoveryChannel.shutdown()).thenReturn(discoveryChannel);
        Mockito.when(discoveryChannel.shutdownNow()).thenReturn(discoveryChannel);
        Mockito.when(discoveryChannel.awaitTermination(Mockito.anyLong(), Mockito.any())).thenReturn(true);

        Mockito.when(transportChannel.getState(Mockito.anyBoolean())).thenReturn(ConnectivityState.READY);
        Mockito.when(transportChannel.shutdown()).thenReturn(transportChannel);
        Mockito.when(transportChannel.shutdownNow()).thenReturn(transportChannel);
        Mockito.when(transportChannel.awaitTermination(Mockito.anyLong(), Mockito.any())).thenReturn(true);

        Mockito.when(channelFactory.newManagedChannel(Mockito.eq("mocked"), Mockito.eq(2136), Mockito.isNull()))
                .thenReturn(discoveryChannel);
        Mockito.when(channelFactory.newManagedChannel(Mockito.eq("node"), Mockito.eq(2136), Mockito.isNull()))
                .thenReturn(transportChannel);
    }

    @After
    public void shutdown() {
        testScheduler.shutdown();
        Observability.reset();
    }

    private CompletableFuture<Result<DiscoveryProtos.WhoAmIResult>> whoAmI(GrpcTransport transport) {
        return whoAmI(transport, GrpcRequestSettings.newBuilder().build());
    }

    private CompletableFuture<Result<DiscoveryProtos.WhoAmIResult>> whoAmI(
            GrpcTransport transport, GrpcRequestSettings settings) {
        DiscoveryProtos.WhoAmIRequest request = DiscoveryProtos.WhoAmIRequest.newBuilder().build();
        return transport.unaryCall(DiscoveryServiceGrpc.getWhoAmIMethod(), settings, request)
                .thenApply(OperationBinder.bindSync(
                        DiscoveryProtos.WhoAmIResponse::getOperation,
                        DiscoveryProtos.WhoAmIResult.class
                ));
    }

    @Test
    public void defaultBuildGoodTest() {
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery(testScheduler, "self", new EndpointRecord("node", 2136)));

        Mockito.when(transportChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getWhoAmIMethod()), Mockito.any()))
                .thenReturn(MockedCall.whoAmICall(testScheduler, "i am node"));

        GrpcTransport transport = GrpcTransport.forConnectionString("grpc://mocked:2136/local")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .build();

        Result<DiscoveryProtos.WhoAmIResult> result = whoAmI(transport).join();
        Assert.assertTrue(result.isSuccess());
        Assert.assertEquals("i am node", result.getValue().getUser());

        transport.close();
    }

    @Test(timeout = 5000)
    public void defaultBuildReportsAlreadyFailedDiscovery() {
        MockedScheduler scheduler = Mockito.spy(new MockedScheduler(MockedClock.create(ZoneOffset.UTC)));
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.unavailable());

        GrpcTransportBuilder transportBuilder = GrpcTransport.forConnectionString("grpc://mocked:2136/local")
                .withScheduler(scheduler)
                .withDiscoveryTimeout(Duration.ofMinutes(1))
                .withChannelFactoryBuilder(settings -> channelFactory);
        // The scheduler runs nested submissions inline, so discovery fails before build starts waiting.
        CompletableFuture<IllegalStateException> failure = CompletableFuture.supplyAsync(
                () -> Assert.assertThrows(IllegalStateException.class, transportBuilder::build), scheduler
        );
        scheduler.runNextTask();

        IllegalStateException illegalStateException = failure.join();
        Assert.assertEquals("Discovery failed", illegalStateException.getMessage());
        Assert.assertTrue(illegalStateException.getCause() instanceof UnexpectedResultException);

        UnexpectedResultException unexpected = (UnexpectedResultException) illegalStateException.getCause();
        Assert.assertEquals(StatusCode.TRANSPORT_UNAVAILABLE, unexpected.getStatus().getCode());
        // A retry could replace the first failure before the builder observes it.
        Mockito.verify(scheduler, Mockito.never()).schedule(Mockito.any(Runnable.class),
                Mockito.longThat(delay -> delay > 0), Mockito.any(TimeUnit.class));
        scheduler.hasNoTasks();
    }

    @Test
    public void closeCancelsQueuedInitialDiscovery() {
        MockedScheduler scheduler = new MockedScheduler(MockedClock.create(ZoneOffset.UTC));

        try (GrpcTransport ignored = GrpcTransport.forConnectionString("grpc://mocked:2136/local")
                .withInitMode(GrpcTransportBuilder.InitMode.ASYNC)
                .withScheduler(scheduler)
                .withChannelFactoryBuilder(builder -> channelFactory)
                .build()
        ) {
            scheduler.hasTasksCount(1);
        }

        scheduler.hasNoTasks();
    }

    @Test
    public void defaultBuildNotReadyTest() {
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.neverAnswer(testScheduler));

        IllegalStateException ex = Assert.assertThrows(IllegalStateException.class,
                () -> GrpcTransport.forConnectionString("grpc://mocked:2136/local")
                        .withDiscoveryTimeout(Duration.ofMillis(200))
                        .withChannelFactoryBuilder(builder -> channelFactory)
                        .build()
        );

        Assert.assertEquals("Discovery is not ready", ex.getMessage());
        Assert.assertNull(ex.getCause());
    }

    @Test(timeout = 10000)
    public void asyncWaitingForReadyTest() throws Exception {
        CountDownLatch discoveryLatch = new CountDownLatch(1);
        Queue<Runnable> lazyTasks = new ConcurrentLinkedQueue<>();
        Executor lazyExecutor = (Runnable r) -> {
            lazyTasks.add(r);
            discoveryLatch.countDown();
        };

        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery(lazyExecutor, "self", new EndpointRecord("node", 2136)));
        Mockito.when(transportChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getWhoAmIMethod()), Mockito.any()))
                .thenReturn(MockedCall.whoAmICall("i am node"));

        Duration discoveryTimeout = Duration.ofSeconds(5);
        Duration callTimeout = Duration.ofMillis(50);

        Assert.assertEquals(0, lazyTasks.size());
        try (GrpcTransport transport = GrpcTransport.forConnectionString("grpc://mocked:2136/local")
                .withInitMode(GrpcTransportBuilder.InitMode.ASYNC)
                .withDiscoveryTimeout(discoveryTimeout)
                .withChannelFactoryBuilder(builder -> channelFactory)
                .build()
        ) {
            Assert.assertTrue(discoveryLatch.await(1, TimeUnit.SECONDS));
            Assert.assertEquals(1, lazyTasks.size()); // a discovery call

            FutureTask<Result<DiscoveryProtos.WhoAmIResult>> interrupted = new FutureTask<>(() -> whoAmI(transport).join());
            FutureTask<Result<DiscoveryProtos.WhoAmIResult>> waiting = new FutureTask<>(() -> whoAmI(transport).join());
            Thread toInterrupt = startWaitingThread(interrupted);
            startWaitingThread(waiting);
            toInterrupt.interrupt();

            Result<DiscoveryProtos.WhoAmIResult> interruption = interrupted.get();
            Assert.assertEquals(StatusCode.CLIENT_INTERNAL_ERROR, interruption.getStatus().getCode());
            Throwable cause = interruption.getStatus().getCause();
            Assert.assertTrue(cause instanceof IllegalStateException);
            Assert.assertEquals("Discovery waiting interrupted", cause.getMessage());
            Assert.assertTrue(cause.getCause() instanceof InterruptedException);

            // Discovery is still pending. The next caller should see only its own timeout.
            long startedAt = System.nanoTime();
            Result<DiscoveryProtos.WhoAmIResult> timedOut = whoAmI(transport,
                    GrpcRequestSettings.newBuilder().withDeadline(callTimeout).build()).join();
            long elapsed = System.nanoTime() - startedAt;
            Assert.assertTrue(elapsed >= callTimeout.minusMillis(1).toNanos()); // waitReady rounds down to millis
            Assert.assertTrue(elapsed < discoveryTimeout.toNanos());
            Assert.assertEquals(StatusCode.CLIENT_INTERNAL_ERROR, timedOut.getStatus().getCode());
            Throwable timeoutCause = timedOut.getStatus().getCause();
            Assert.assertTrue(timeoutCause instanceof IllegalStateException);
            Assert.assertEquals("Discovery is not ready", timeoutCause.getMessage());
            Assert.assertNull(timeoutCause.getCause());
            Assert.assertEquals(1, lazyTasks.size()); // a new call wasn't executed

            Assert.assertFalse(waiting.isDone());
            lazyTasks.remove().run(); // complete discovery
            Assert.assertTrue(waiting.get().isSuccess());
        }
    }

    @Test
    public void failFastOnMissingPort() {
        String endpoint = "127.1.2.3";
        try {
            GrpcTransport.forEndpoint(endpoint, "test").build().close();
            Assert.fail("Exception expected");
        } catch (IllegalArgumentException e) {
            Assert.assertEquals("Can't create discovery rpc, port is not specified for endpoint 127.1.2.3", e.getMessage());
        }
    }

    @Test
    public void defaultSchedulerFactoryTest() {
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("node", 2136)));

        GrpcTransport transport = GrpcTransport.forEndpoint("grpc://mocked:2136", "/local")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .build();

        ScheduledExecutorService scheduler = transport.getScheduler();
        Assert.assertNotNull(scheduler);
        Assert.assertFalse(scheduler.isShutdown());
        Assert.assertFalse(scheduler.isTerminated());

        transport.close();

        Assert.assertSame(scheduler, transport.getScheduler());
        Assert.assertTrue(scheduler.isShutdown());
        Assert.assertTrue(scheduler.isTerminated());
    }

    @Test
    public void customSchedulerTest() {
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("node", 2136)));

        ScheduledExecutorService custom = Executors.newSingleThreadScheduledExecutor();

        GrpcTransport transport = GrpcTransport.forEndpoint("grpc://mocked:2136", "/local")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .withScheduler(custom)
                .build();

        ScheduledExecutorService scheduler = transport.getScheduler();
        Assert.assertNotNull(scheduler);
        Assert.assertFalse(scheduler.isShutdown());
        Assert.assertFalse(scheduler.isTerminated());

        transport.close();

        Assert.assertSame(scheduler, transport.getScheduler());
        Assert.assertFalse(scheduler.isShutdown());
        Assert.assertFalse(scheduler.isTerminated());

        YdbSchedulerFactory.shutdownScheduler(custom, Duration.ofSeconds(1));
    }

    @Test
    public void buildInfoTest() {
        Observability.reset();
        Observability.reportTracingUsage((String spanName, SpanKind spanKind) -> Span.NOOP);

        MockedCall.DiscoveryCall discoveryCall = MockedCall.discovery("self", new EndpointRecord("node", 2136));
        MockedCall.WhoAmICall whoAmICall = MockedCall.whoAmICall("i am node");

        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(discoveryCall);
        Mockito.when(transportChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getWhoAmIMethod()), Mockito.any()))
                .thenReturn(whoAmICall);

        GrpcTransport transport = GrpcTransport.forEndpoint("grpc://mocked:2136", "/Root")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .withExtraBuildInfo("driver/1.0.0")
                .withExtraBuildInfo("test-app/1.0.0")
                .build();

        String sdk = "ydb-java-sdk/" + Version.getVersion().get();
        String custom = sdk + ";driver/1.0.0;test-app/1.0.0";
        String traced = custom + ";ydb-sdk-tracing/0.1.0";

        Result<DiscoveryProtos.WhoAmIResult> call = whoAmI(transport).join();

        Assert.assertTrue(call.isSuccess());
        Assert.assertNotNull(discoveryCall.getLastCallMetadata());
        Assert.assertNotNull(whoAmICall.getLastCallMetadata());

        // Only discovery calls use traced build info
        Assert.assertEquals(traced, discoveryCall.getLastCallMetadata().get(YdbHeaders.BUILD_INFO));
        Assert.assertEquals(custom, whoAmICall.getLastCallMetadata().get(YdbHeaders.BUILD_INFO));

        transport.close();
    }

    @Test
    public void defaultTracerFactoryTest() {
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("node", 2136)));

        GrpcTransport transport = GrpcTransport.forEndpoint("grpc://mocked:2136", "/local")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .build();

        Tracer tracer = transport.getTracer();
        Assert.assertNotNull(tracer);
        Assert.assertSame(NoopTracer.getInstance(), tracer);

        transport.close();

        Assert.assertSame(tracer, transport.getTracer());
    }

    @Test
    public void customTracerTest() {
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", new EndpointRecord("node", 2136)));

        Tracer customTracer = Mockito.mock(Tracer.class);
        GrpcTransport transport = GrpcTransport.forEndpoint("grpc://mocked:2136", "/local")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .withTracer(customTracer)
                .build();

        Assert.assertSame(customTracer, transport.getTracer());

        transport.close();

        Assert.assertSame(customTracer, transport.getTracer());
    }

    @Test
    public void spanAttributesAndTraceparentAreSetInMetadata() {
        EndpointRecord endpoint = new EndpointRecord("node", 2136, 42, "dc-a");
        MockedCall.WhoAmICall whoAmICall = MockedCall.whoAmICall("i am node");

        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", endpoint));
        Mockito.when(transportChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getWhoAmIMethod()), Mockito.any()))
                .thenReturn(whoAmICall);

        GrpcTransport transport = GrpcTransport.forConnectionString("grpc://mocked:2136/local")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .build();

        RecordingSpan span = new RecordingSpan("00-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-bbbbbbbbbbbbbbbb-01");
        GrpcRequestSettings settings = GrpcRequestSettings.newBuilder()
                .withTraceId("test-trace-id")
                .withSpan(span)
                .build();

        transport.unaryCall(
                DiscoveryServiceGrpc.getWhoAmIMethod(),
                settings,
                DiscoveryProtos.WhoAmIRequest.newBuilder().build()
        ).join();

        Assert.assertEquals("ydb", span.stringAttrs.get("db.system.name"));
        Assert.assertEquals("/local", span.stringAttrs.get("db.namespace"));
        Assert.assertEquals("mocked", span.stringAttrs.get("server.address"));
        Assert.assertEquals(Long.valueOf(2136), span.longAttrs.get("server.port"));
        Assert.assertEquals("node", span.stringAttrs.get("network.peer.address"));
        Assert.assertEquals(Long.valueOf(2136), span.longAttrs.get("network.peer.port"));
        Assert.assertEquals(Long.valueOf(42), span.longAttrs.get("ydb.node.id"));
        Assert.assertEquals("dc-a", span.stringAttrs.get("ydb.node.dc"));

        Assert.assertNotNull(whoAmICall.getLastCallMetadata());
        Assert.assertEquals(span.id, whoAmICall.getLastCallMetadata().get(YdbHeaders.TRACEPARENT));

        transport.close();
    }

    @Test
    public void noSpanDoesNotSetTraceparentHeader() {
        EndpointRecord endpoint = new EndpointRecord("node", 2136, 42, "dc-a");
        MockedCall.WhoAmICall whoAmICall = MockedCall.whoAmICall("i am node");
        Mockito.when(discoveryChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getListEndpointsMethod()), Mockito.any()))
                .thenReturn(MockedCall.discovery("self", endpoint));

        Mockito.when(transportChannel.newCall(Mockito.eq(DiscoveryServiceGrpc.getWhoAmIMethod()), Mockito.any()))
                .thenReturn(whoAmICall);

        GrpcTransport transport = GrpcTransport.forConnectionString("grpc://mocked:2136/local")
                .withChannelFactoryBuilder(builder -> channelFactory)
                .build();

        GrpcRequestSettings settings = GrpcRequestSettings.newBuilder()
                .withTraceId("test-trace-id-without-span")
                .build();

        transport.unaryCall(
                DiscoveryServiceGrpc.getWhoAmIMethod(),
                settings,
                DiscoveryProtos.WhoAmIRequest.newBuilder().build()
        ).join();

        Assert.assertNotNull(whoAmICall.getLastCallMetadata());
        Assert.assertNull(whoAmICall.getLastCallMetadata().get(YdbHeaders.TRACEPARENT));
        Assert.assertEquals("test-trace-id-without-span", whoAmICall.getLastCallMetadata().get(YdbHeaders.TRACE_ID));

        transport.close();
    }

    @SuppressWarnings("SleepWhileInLoop")
    private static Thread startWaitingThread(FutureTask<?> call) throws InterruptedException {
        Thread thread = new Thread(call);
        thread.start();

        while (thread.getState() != Thread.State.TIMED_WAITING) {
            Assert.assertFalse("Request completed before waiting for discovery", call.isDone());
            Thread.sleep(1);
        }

        return thread;
    }

    private static final class RecordingSpan implements Span {
        private final String id;
        private final Map<String, String> stringAttrs = new HashMap<>();
        private final Map<String, Long> longAttrs = new HashMap<>();

        private RecordingSpan(String id) {
            this.id = id;
        }

        @Override
        public String getId() {
            return id;
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        public void setAttribute(String key, String value) {
            stringAttrs.put(key, value);
        }

        @Override
        public void setAttribute(String key, long value) {
            longAttrs.put(key, value);
        }

        @Override
        public void end() {
            // not needed in this test
        }
    }
}
