package tech.ydb.core.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

import com.google.protobuf.ByteString;
import io.grpc.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tech.ydb.core.Issue;
import tech.ydb.core.Result;
import tech.ydb.core.Status;
import tech.ydb.core.StatusCode;
import tech.ydb.core.UnexpectedResultException;
import tech.ydb.core.grpc.GrpcRequestSettings;
import tech.ydb.core.grpc.GrpcTransport;
import tech.ydb.core.impl.pool.EndpointRecord;
import tech.ydb.core.impl.pool.Piles;
import tech.ydb.core.operation.OperationBinder;
import tech.ydb.core.utils.FutureTools;
import tech.ydb.proto.discovery.DiscoveryProtos;
import tech.ydb.proto.discovery.DiscoveryProtos.EndpointInfo;
import tech.ydb.proto.discovery.v1.DiscoveryServiceGrpc;

/**
 * @author Nikolay Perfilov
 * @author Aleksandr Gorshenin
 */
public class YdbDiscovery {
    private static final Status EMPTY_DISCOVERY = Status.of(StatusCode.CLIENT_DISCOVERY_FAILED)
            .withIssues(Issue.of("Discovery return empty list of endpoints", Issue.Severity.ERROR));

    // Interval between discovery requests when everything is ok
    private static final long DISCOVERY_PERIOD_NORMAL_SECONDS = 60;
    // Interval between discovery requests when pessimization threshold is exceeded
    private static final long DISCOVERY_PERIOD_MIN_SECONDS = 5;
    // Deadline of the long polling request, it is cancelled by the regular discovery anyway
    private static final Duration LONG_POLL_TIMEOUT = Duration.ofSeconds(DISCOVERY_PERIOD_NORMAL_SECONDS);
    // Minimal interval between long polling requests
    private static final long LONG_POLL_MIN_INTERVAL_MS = 250;

    private static final Logger logger = LoggerFactory.getLogger(YdbDiscovery.class);

    public interface Handler {
        Instant instant();
        GrpcTransport createDiscoveryTransport();
        boolean needToForceDiscovery();
        CompletableFuture<Boolean> handleEndpoints(List<EndpointRecord> endpoints, Piles piles, String selfLocation);
    }

    private final Handler handler;
    private final ScheduledExecutorService scheduler;
    private final String discoveryDatabase;
    private final Duration discoveryTimeout;
    private final boolean longPolling;
    private final ReentrantLock readyLock = new ReentrantLock();
    private final Condition readyCondition = readyLock.newCondition();
    private final AtomicReference<Context.CancellableContext> longPoll = new AtomicReference<>();

    private volatile Instant lastUpdateTime;
    private volatile Future<?> currentSchedule = null;
    private volatile boolean isStarted = false;
    private volatile boolean isStopped = false;
    private volatile Throwable lastException = null;
    private volatile boolean longPollFailed = false;

    public YdbDiscovery(Handler handler, ScheduledExecutorService scheduler, String database, Duration timeout,
            boolean longPolling) {
        this.handler = handler;
        this.scheduler = scheduler;
        this.lastUpdateTime = handler.instant();
        this.discoveryDatabase = database;
        this.discoveryTimeout = timeout;
        this.longPolling = longPolling;
    }

    public void start() {
        logger.debug("start periodic discovery task");
        currentSchedule = scheduler.submit(() -> {
            logger.info("Waiting for init discovery...");
            runDiscovery();
        });
    }

    public void stop() {
        logger.debug("stopping PeriodicDiscoveryTask");
        isStopped = true;
        if (currentSchedule != null) {
            currentSchedule.cancel(false);
            currentSchedule = null;
        }
        cancelLongPoll();
    }

    public void waitReady(long millis) throws IllegalStateException {
        if (isStarted) {
            return;
        }

        readyLock.lock();

        try {
            if (isStarted) {
                return;
            }

            long timeout = millis > 0 ? millis : discoveryTimeout.toMillis();
            readyCondition.await(timeout, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            lastException = new IllegalStateException("Discovery waiting interrupted", ex);
        } finally {
            readyLock.unlock();
        }

        if (!isStarted) {
            if (lastException != null) {
                throw new IllegalStateException("Discovery failed", lastException);
            } else {
                throw new IllegalStateException("Discovery is not ready");
            }
        }
    }

    private void scheduleNextTick() {
        if (!isStopped) {
            logger.trace("schedule next discovery in {} seconds", DISCOVERY_PERIOD_MIN_SECONDS);
            currentSchedule = scheduler.schedule(this::tick, DISCOVERY_PERIOD_MIN_SECONDS, TimeUnit.SECONDS);
        }
    }

    private void tick() {
        if (isStopped) {
            return;
        }

        if (handler.needToForceDiscovery()) {
            logger.debug("launching discovery by endpoint pessimization");
            runDiscovery();
        } else {
            if (handler.instant().isAfter(lastUpdateTime.plusSeconds(DISCOVERY_PERIOD_NORMAL_SECONDS))) {
                logger.debug("launching discovery in normal mode");
                runDiscovery();
            } else {
                logger.trace("no need to run discovery yet");
                scheduleNextTick();
            }
        }
    }

    private void runDiscovery() {
        cancelLongPoll();
        lastUpdateTime = handler.instant();
        // Execute discovery call outside current context to avoid span propogation
        listEndpoints(Context.ROOT.fork(), ByteString.EMPTY, discoveryTimeout, this::handleDiscoveryResult);
    }

    private void startLongPoll(ByteString snapshotHash) {
        if (!longPolling || snapshotHash.isEmpty() || isStopped) {
            return;
        }
        if (longPollFailed) {
            // after a failed long polling request use the periodic discovery until the next regular update
            longPollFailed = false;
            return;
        }

        Context.CancellableContext ctx = Context.ROOT.withCancellation();
        Context.CancellableContext previous = longPoll.getAndSet(ctx);
        if (previous != null) {
            previous.cancel(null);
        }
        if (isStopped) {
            cancelLongPoll();
            return;
        }

        logger.trace("schedule discovery long polling in {} ms", LONG_POLL_MIN_INTERVAL_MS);
        scheduler.schedule(() -> {
            if (!ctx.isCancelled()) {
                listEndpoints(ctx, snapshotHash, LONG_POLL_TIMEOUT,
                        (res, th) -> handleLongPollResult(ctx, snapshotHash, res, th));
            }
        }, LONG_POLL_MIN_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void cancelLongPoll() {
        Context.CancellableContext ctx = longPoll.getAndSet(null);
        if (ctx != null) {
            logger.debug("cancel discovery long polling");
            ctx.cancel(null);
        }
    }

    private void listEndpoints(Context ctx, ByteString snapshotHash, Duration timeout,
            BiConsumer<Result<DiscoveryProtos.ListEndpointsResult>, Throwable> callback) {
        try {
            Context previous = ctx.attach();
            final GrpcTransport transport = handler.createDiscoveryTransport();
            try {
                logger.debug("execute list endpoints on {} with timeout {}{}", transport, timeout,
                        snapshotHash.isEmpty() ? "" : " and long polling");
                DiscoveryProtos.ListEndpointsRequest request = DiscoveryProtos.ListEndpointsRequest.newBuilder()
                        .setDatabase(discoveryDatabase)
                        .setSnapshotHash(snapshotHash)
                        .build();

                GrpcRequestSettings grpcSettings = GrpcRequestSettings.newBuilder()
                        .withDeadline(timeout)
                        .build();

                transport.unaryCall(DiscoveryServiceGrpc.getListEndpointsMethod(), grpcSettings, request)
                        .whenComplete((res, ex) -> transport.close()) // close transport for any result
                        .thenApply(OperationBinder.bindSync(
                                DiscoveryProtos.ListEndpointsResponse::getOperation,
                                DiscoveryProtos.ListEndpointsResult.class
                        ))
                        .whenComplete(callback);
            } catch (Throwable th) {
                transport.close();
                throw th;
            } finally {
                ctx.detach(previous);
            }
        } catch (Throwable th) {
            callback.accept(null, th);
        }
    }

    private void handleLongPollResult(Context.CancellableContext ctx, ByteString sentHash,
            Result<DiscoveryProtos.ListEndpointsResult> response, Throwable th) {
        if (!longPoll.compareAndSet(ctx, null)) {
            return; // long polling was cancelled
        }

        if (th == null && response.getStatus().getCode() == StatusCode.CLIENT_DEADLINE_EXCEEDED) {
            logger.debug("discovery long polling finished without changes");
            return; // the next regular discovery will be executed by tick
        }

        if (th != null || !response.isSuccess() || response.getValue().getEndpointsList().isEmpty()) {
            logger.warn("discovery long polling failed {}", th != null ? th : response.getStatus());
            longPollFailed = true;
            lastUpdateTime = Instant.MIN; // force the regular discovery on the next tick
            return;
        }

        DiscoveryProtos.ListEndpointsResult result = response.getValue();
        lastUpdateTime = handler.instant();
        handleEndpoints(result).whenComplete((res, ex) -> {
            // the same hash means that the server didn't wait for changes, use the periodic discovery
            if (!sentHash.equals(result.getSnapshotHash())) {
                startLongPoll(result.getSnapshotHash());
            }
        });
    }

    private void handleThrowable(Throwable th) {
        readyLock.lock();
        try {
            lastException = th;
            scheduleNextTick();
            readyCondition.signalAll();
        } finally {
            readyLock.unlock();
        }
    }

    private void handleOk(DiscoveryProtos.ListEndpointsResult result) {
        CompletableFuture<Boolean> handled = handleEndpoints(result);

        readyLock.lock();
        try {
            isStarted = true;
            lastException = null;
            readyCondition.signalAll();
        } finally {
            readyLock.unlock();
        }

        handled.whenComplete((res, th) -> {
            scheduleNextTick();
            startLongPoll(result.getSnapshotHash());
        });
    }

    private CompletableFuture<Boolean> handleEndpoints(DiscoveryProtos.ListEndpointsResult result) {
        Piles piles = new Piles(result.getPileStatesList());
        List<EndpointRecord> records = new ArrayList<>(result.getEndpointsCount());
        for (EndpointInfo e: result.getEndpointsList()) {
            String addr = getAddress(e);
            logger.debug("address {} will be used to connect to node {}", addr, e.getAddress());
            records.add(new EndpointRecord(addr, e.getPort(), e.getNodeId(), e.getLocation(), e.getBridgePileName(),
                    e.getSslTargetNameOverride()));
        }

        logger.debug("successfully received ListEndpoints result with {} endpoints", records.size());
        return handler.handleEndpoints(records, piles, result.getSelfLocation());
    }

    private static String getAddress(EndpointInfo e) {
        if (e.getIpV6Count() > 0 && e.getIpV6(0) != null && !e.getIpV6(0).isEmpty()) {
            return e.getIpV6(0);
        }
        if (e.getIpV4Count() > 0 && e.getIpV4(0) != null && !e.getIpV4(0).isEmpty()) {
            return e.getIpV4(0);
        }
        return e.getAddress();
    }

    private void handleDiscoveryResult(Result<DiscoveryProtos.ListEndpointsResult> response, Throwable th) {
        if (th != null) {
            Throwable cause = FutureTools.unwrapCompletionException(th);
            logger.warn("couldn't perform discovery with exception", cause);
            handleThrowable(cause);
            return;
        }

        try {
            DiscoveryProtos.ListEndpointsResult result = response.getValue();
            if (result.getEndpointsList().isEmpty()) {
                logger.error("discovery return empty list of endpoints");
                handleThrowable(new UnexpectedResultException("Discovery list is empty", EMPTY_DISCOVERY));
                return;
            }

            handleOk(result);
        } catch (UnexpectedResultException ex) {
            logger.warn("discovery fail {}", response);
            handleThrowable(ex);
        }
    }
}
