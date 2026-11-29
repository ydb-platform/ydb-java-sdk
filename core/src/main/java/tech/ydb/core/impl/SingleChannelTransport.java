package tech.ydb.core.impl;

import java.time.Duration;
import java.util.Collections;
import java.util.concurrent.ScheduledExecutorService;

import com.google.common.base.Strings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tech.ydb.core.grpc.GrpcRequestSettings;
import tech.ydb.core.grpc.GrpcTransportBuilder;
import tech.ydb.core.impl.auth.AuthCallOptions;
import tech.ydb.core.impl.pool.GrpcChannel;
import tech.ydb.core.impl.pool.ManagedChannelFactory;

/**
 * @author Aleksandr Gorshenin
 */
public class SingleChannelTransport extends BaseGrpcTransport {
    private static final Logger logger = LoggerFactory.getLogger(SingleChannelTransport.class);

    private final AuthCallOptions callOptions;
    private final GrpcChannel channel;
    private final String database;
    private final Duration channleShutdownTimeout;
    private final ScheduledExecutorService scheduler;

    public SingleChannelTransport(GrpcTransportBuilder builder) {
        super(builder);
        ManagedChannelFactory channelFactory = builder.getManagedChannelFactory();

        logger.info("creating single channel transport with endpoint {}", serverEndpoint);

        this.database = Strings.nullToEmpty(builder.getDatabase());
        this.channleShutdownTimeout = builder.getChannelShutdownTimeout();
        this.channel = new GrpcChannel(serverEndpoint, channelFactory, channleShutdownTimeout);
        this.scheduler = builder.getSchedulerFactory().get();
        this.callOptions = new AuthCallOptions(
                scheduler, Collections.singletonList(serverEndpoint), channelFactory, builder
        );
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
    protected void shutdown() {
        channel.shutdown();
        callOptions.close();
        YdbSchedulerFactory.shutdownScheduler(scheduler, channleShutdownTimeout.plusSeconds(5));
    }

    @Override
    public AuthCallOptions getAuthCallOptions() {
        return callOptions;
    }

    @Override
    protected GrpcChannel getChannel(GrpcRequestSettings settings) {
        return channel;
    }
}
