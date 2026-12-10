package tech.ydb.core.impl;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.google.common.base.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tech.ydb.core.grpc.BalancingSettings;
import tech.ydb.core.grpc.GrpcRequestSettings;
import tech.ydb.core.grpc.GrpcTransport;
import tech.ydb.core.grpc.GrpcTransportBuilder;
import tech.ydb.core.impl.auth.AuthCallOptions;
import tech.ydb.core.impl.pool.EndpointPool;
import tech.ydb.core.impl.pool.EndpointRecord;
import tech.ydb.core.impl.pool.GrpcChannel;
import tech.ydb.core.impl.pool.GrpcChannelPool;
import tech.ydb.core.impl.pool.ManagedChannelFactory;
import tech.ydb.core.impl.pool.Piles;
import tech.ydb.core.tracing.Tracer;

/**
 * @author Nikolay Perfilov
 */
public class YdbTransportImpl extends BaseGrpcTransport {
    private static final Logger logger = LoggerFactory.getLogger(YdbTransportImpl.class);

    private final String database;
    private final ScheduledExecutorService scheduler;
    private final ManagedChannelFactory channelFactory;
    private final AuthCallOptions callOptions;
    private final EndpointPool endpointPool;
    private final GrpcChannelPool channelPool;
    private final Duration channelShutdownTimeout;
    private final YdbDiscovery discovery;
    private final Tracer tracer;

    public YdbTransportImpl(GrpcTransportBuilder builder) {
        super(builder);
        BalancingSettings balancingSettings = builder.getBalancingSettings();
        Duration discoveryTimeout = Duration.ofMillis(builder.getDiscoveryTimeoutMillis());

        this.database = Strings.nullToEmpty(builder.getDatabase());
        this.tracer = builder.getTracer();
        Observability.reportTracingUsage(this.tracer);

        logger.info("Create YDB transport with endpoint {} and {}", serverEndpoint, balancingSettings);

        this.channelFactory = builder.getManagedChannelFactory();
        this.scheduler = builder.getSchedulerFactory().get();
        this.callOptions = new AuthCallOptions(scheduler, Collections.singletonList(serverEndpoint),
                channelFactory, builder);
        this.channelPool = new GrpcChannelPool(channelFactory, scheduler, builder.getChannelShutdownTimeout());
        this.endpointPool = new EndpointPool(balancingSettings);
        this.channelShutdownTimeout = builder.getChannelShutdownTimeout();

        DiscoveryHandler handler = new DiscoveryHandler(builder.getBuildInfo());
        this.discovery = new YdbDiscovery(handler, scheduler, database, discoveryTimeout);
    }

    public void start(GrpcTransportBuilder.InitMode mode) {
        if (mode == GrpcTransportBuilder.InitMode.ASYNC_FALLBACK) {
            endpointPool.setNewState(null, Piles.EMPTY, Collections.singletonList(serverEndpoint));
        }

        discovery.start();

        if (mode == GrpcTransportBuilder.InitMode.SYNC) {
            discovery.waitReady(-1);
        }
    }

    @Override
    public String toString() {
        return "YdbTransport{endpoint=" + serverEndpoint + ", database=" + database + "}";
    }

    @Override
    protected void shutdown() {
        discovery.stop();
        channelPool.shutdown();
        callOptions.close();

        YdbSchedulerFactory.shutdownScheduler(scheduler, channelShutdownTimeout.plusSeconds(5));
    }

    @Override
    public ScheduledExecutorService getScheduler() {
        return scheduler;
    }

    @Override
    public String getDatabase() {
        return database;
    }

    @Override
    public Tracer getTracer() {
        return tracer;
    }

    @Override
    public AuthCallOptions getAuthCallOptions() {
        return callOptions;
    }

    @Override
    protected GrpcChannel getChannel(GrpcRequestSettings settings) {
        EndpointRecord endpoint = endpointPool.getEndpoint(channelPool.getReadyEndpoints(), settings);
        if (endpoint == null) {
            // negative value tells waitReady to use the default discovery timeout
            long timeoutMs = -1;
            if (settings.getDeadlineAfter() != 0) {
                long leftNanos = settings.getDeadlineAfter() - System.nanoTime();
                // an already expired deadline must not fall back to the default timeout
                timeoutMs = Math.max(TimeUnit.NANOSECONDS.toMillis(leftNanos), 1);
            }
            discovery.waitReady(timeoutMs);
            endpoint = endpointPool.getEndpoint(Collections.emptySet(), settings);
        }
        return channelPool.getChannel(endpoint);
    }

    @Override
    protected void pessimizeEndpoint(EndpointRecord endpoint, String reason) {
        endpointPool.pessimizeEndpoint(endpoint, reason);

        if (discovery.isLongPolling() && endpointPool.needToRunDiscovery()) {
            endpointPool.resetPessimization();
        }
    }

    private class DiscoveryHandler implements YdbDiscovery.Handler {
        private final String baseBuildInfo;

        DiscoveryHandler(String buildInfo) {
            this.baseBuildInfo = buildInfo;
        }

        @Override
        public Instant instant() {
            return Instant.now();
        }

        @Override
        public boolean needToForceDiscovery() {
            return endpointPool.needToRunDiscovery();
        }

        @Override
        public void resetPessimization() {
            endpointPool.resetPessimization();
        }

        @Override
        public CompletableFuture<Boolean> handleEndpoints(List<EndpointRecord> endpoints, Piles piles, String selfLoc) {
            List<EndpointRecord> removed = endpointPool.setNewState(selfLoc, piles, endpoints);
            return channelPool.removeChannels(removed);
        }

        @Override
        public GrpcTransport createDiscoveryTransport() {
            String buildInfo = Observability.getDiscoveryBuildInfo(baseBuildInfo);
            return new FixedCallOptionsTransport(
                    scheduler,
                    callOptions,
                    database,
                    buildInfo,
                    Duration.ofSeconds(1), // discovery transport must not use long-life calls
                    serverEndpoint,
                    channelFactory
            );
        }
    }
}
