package tech.ydb.core.impl.auth;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;

import tech.ydb.core.grpc.GrpcTransport;
import tech.ydb.core.impl.FixedCallOptionsTransport;
import tech.ydb.core.impl.pool.EndpointRecord;
import tech.ydb.core.impl.pool.ManagedChannelFactory;

/**
 *
 * @author Aleksandr Gorshenin
 */
public class GrpcAuthRpc {
    private final List<EndpointRecord> endpoints;
    private final ScheduledExecutorService scheduler;
    private final String database;
    private final String buildInfo;
    private final ManagedChannelFactory channelFactory;
    private final AtomicInteger endpointIdx = new AtomicInteger();

    public GrpcAuthRpc(
            List<EndpointRecord> endpoints,
            ScheduledExecutorService scheduler,
            String database,
            String buildInfo,
            ManagedChannelFactory channelFactory) {
        if (endpoints == null || endpoints.isEmpty()) {
            throw new IllegalStateException("Empty endpoints list for auth rpc");
        }
        this.endpoints = endpoints;
        this.scheduler = scheduler;
        this.database = database;
        this.buildInfo = buildInfo;
        this.channelFactory = channelFactory;
    }

    public ExecutorService getExecutor() {
        return scheduler;
    }

    public String getDatabase() {
        return database;
    }

    public void changeEndpoint() {
        while (true) {
            int cur = endpointIdx.get();
            int next = (cur + 1) % endpoints.size();

            if (endpointIdx.compareAndSet(cur, next)) {
                break;
            }
        }
    }

    public GrpcTransport createTransport() {
        // For auth provider we use transport without auth (with default CallOptions)
        return new FixedCallOptionsTransport(
                scheduler,
                new AuthCallOptions(),
                database,
                buildInfo,
                Duration.ofSeconds(1), // auth provider transport must not use long-life calls
                endpoints.get(endpointIdx.get()),
                channelFactory
        );
    }

}
