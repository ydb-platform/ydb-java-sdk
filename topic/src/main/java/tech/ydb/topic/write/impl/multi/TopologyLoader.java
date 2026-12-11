package tech.ydb.topic.write.impl.multi;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import javax.annotation.Nullable;

import tech.ydb.core.Result;
import tech.ydb.core.utils.FutureTools;
import tech.ydb.topic.TopicClient;
import tech.ydb.topic.description.TopicDescription;
import tech.ydb.topic.settings.AutoPartitioningStrategy;
import tech.ydb.topic.settings.DescribeTopicSettings;

final class TopologyLoader {
    private static final int DESCRIBE_ATTEMPTS = 4;
    private static final long RETRY_DELAY_MS = 250;
    private static final DescribeTopicSettings DESCRIBE_SETTINGS = DescribeTopicSettings.newBuilder()
            .withRequestTimeout(Duration.ofSeconds(30))
            .build();

    private final TopicClient client;
    private final String path;
    private final ScheduledExecutorService scheduler;

    TopologyLoader(TopicClient client, String path, ScheduledExecutorService scheduler) {
        this.client = client;
        this.path = path;
        this.scheduler = scheduler;
    }

    CompletableFuture<Topology> load(RoutingMode mode, @Nullable Topology previous) {
        CompletableFuture<Topology> result = new CompletableFuture<>();
        describe(result, DESCRIBE_ATTEMPTS, snapshot -> {
            AutoPartitioningStrategy strategy = snapshot.getPartitioningSettings().getAutoPartitioningStrategy();
            return previous == null ? new Topology(snapshot.getPartitions(), mode, strategy)
                    : Topology.refresh(previous, snapshot.getPartitions(), mode, strategy);
        });
        return result;
    }

    private void describe(CompletableFuture<Topology> result, int attempts,
            Function<TopicDescription, Topology> build) {
        if (result.isDone()) {
            return;
        }
        CompletableFuture<Topology> described;
        try {
            described = client.describeTopic(path, DESCRIBE_SETTINGS).thenApply(Result::getValue).thenApply(build);
        } catch (RuntimeException error) {
            result.completeExceptionally(error);
            return;
        }
        described.whenComplete((topology, error) -> {
            if (error == null) {
                result.complete(topology);
                return;
            }
            Throwable cause = FutureTools.unwrapCompletionException(error);
            if (!(cause instanceof IncompleteTopologyException) || attempts == 1) {
                result.completeExceptionally(cause);
            } else if (!result.isDone()) {
                try {
                    scheduler.schedule(() -> describe(result, attempts - 1, build), RETRY_DELAY_MS,
                            TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException rejected) {
                    result.completeExceptionally(rejected);
                }
            }
        });
    }
}
