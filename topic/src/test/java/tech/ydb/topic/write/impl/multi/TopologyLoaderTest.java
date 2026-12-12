package tech.ydb.topic.write.impl.multi;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.google.protobuf.ByteString;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import tech.ydb.core.Result;
import tech.ydb.proto.topic.YdbTopic;
import tech.ydb.topic.TopicRpc;
import tech.ydb.topic.impl.TopicClientImpl;

public class TopologyLoaderTest {
    private static final String TOPIC_PATH = "/topic";

    private final TopicRpc rpc = Mockito.mock(TopicRpc.class);
    private final ScheduledExecutorService scheduler = Mockito.mock(ScheduledExecutorService.class);
    private final TopologyLoader loader =
            new TopologyLoader(TopicClientImpl.newClient(rpc).build(), TOPIC_PATH, scheduler);
    private final Deque<YdbTopic.DescribeTopicResult> snapshots = new ArrayDeque<>();
    private final Deque<Runnable> retries = new ArrayDeque<>();

    @Before
    public void setUp() {
        Mockito.when(rpc.describeTopic(
                Mockito.argThat(request -> TOPIC_PATH.equals(request.getPath())), Mockito.any())).thenAnswer(call ->
                CompletableFuture.completedFuture(Result.success(snapshots.removeFirst())));
        Mockito.when(scheduler.schedule(Mockito.any(Runnable.class), Mockito.anyLong(), Mockito.any(TimeUnit.class)))
                .thenAnswer(call -> {
                    retries.addLast(call.getArgument(0));
                    return null;
                });
    }

    @Test
    public void startsAfterEmptySnapshotAndIncompleteKeySpace() {
        YdbTopic.DescribeTopicResult.PartitionInfo left = partition(1, "", "m");
        YdbTopic.DescribeTopicResult.PartitionInfo right = partition(2, "m", "");
        snapshots.add(snapshot());
        snapshots.add(snapshot(right));
        snapshots.add(snapshot(left, right));

        CompletableFuture<Topology> loaded = loader.load(RoutingMode.AUTO, null);
        Assert.assertFalse(loaded.isDone());
        retries.removeFirst().run();
        Assert.assertFalse(loaded.isDone());
        retries.removeFirst().run();

        Assert.assertTrue(loaded.isDone());
        Assert.assertEquals(1, loaded.join().route("a", null).getPartitionId());
        Assert.assertEquals(2, loaded.join().route("resume", null).getPartitionId());
    }

    @Test
    public void startsWithBoundRoutingWhenTheAutoSplittingTopicHasNoInitialRange() {
        snapshots.add(snapshot(YdbTopic.DescribeTopicResult.PartitionInfo.newBuilder()
                .setPartitionId(0).setActive(true).build()));

        Topology.Route route = loader.load(RoutingMode.AUTO, null).join().route("resume", null);

        Assert.assertEquals(0, route.getPartitionId());
        Assert.assertNotNull(route.getPartitionKey());
    }

    @Test
    public void routesToTheRequestedPartitionWhenExplicitRoutingIsSelected() {
        snapshots.add(snapshot(partition(0, "", "m"), partition(1, "m", "")));

        Topology.Route route = loader.load(RoutingMode.EXPLICIT, null).join().route("a", 1L);

        Assert.assertEquals(1, route.getPartitionId());
        Assert.assertNull(route.getPartitionKey());
    }

    @Test
    public void waitsForParentLinksBeforeRoutingToSplitChildren() {
        snapshots.add(snapshot(partition(0, "", "")));
        CompletableFuture<Topology> started = loader.load(RoutingMode.AUTO, null);
        Assert.assertTrue(started.isDone());
        Topology previous = started.join();
        YdbTopic.DescribeTopicResult.PartitionInfo left = partition(1, "", "m");
        YdbTopic.DescribeTopicResult.PartitionInfo right = partition(2, "m", "");
        snapshots.add(snapshot(left, right));
        snapshots.add(snapshot(left.toBuilder().addParentPartitionIds(0).build(),
                right.toBuilder().addParentPartitionIds(0).build()));

        CompletableFuture<Topology> loaded = loader.load(RoutingMode.AUTO, previous);

        Assert.assertFalse(loaded.isDone());
        Assert.assertEquals(0, previous.route("a", null).getPartitionId());
        retries.removeFirst().run();
        Assert.assertTrue(loaded.isDone());
        Assert.assertEquals(1, loaded.join().route("a", null).getPartitionId());
        Assert.assertEquals(2, loaded.join().route("resume", null).getPartitionId());
    }

    @Test
    public void givesUpAfterFourIncompleteDescriptions() {
        for (int attempt = 0; attempt < 4; attempt++) {
            snapshots.add(snapshot());
        }

        CompletableFuture<Topology> loaded = loader.load(RoutingMode.AUTO, null);
        for (int attempt = 0; attempt < 3; attempt++) {
            Assert.assertFalse(loaded.isDone());
            retries.removeFirst().run();
        }

        Assert.assertTrue(loaded.isCompletedExceptionally());
        Assert.assertTrue(Assert.assertThrows(CompletionException.class, loaded::join).getCause()
                instanceof IncompleteTopologyException);
        runPendingRetries();
        Mockito.verify(rpc, Mockito.times(4)).describeTopic(Mockito.any(), Mockito.any());
    }

    @Test
    public void doesNotRetryOverlappingRanges() {
        snapshots.add(snapshot(partition(1, "", "z"), partition(2, "m", "")));

        CompletableFuture<Topology> loaded = loader.load(RoutingMode.AUTO, null);

        Assert.assertTrue(loaded.isCompletedExceptionally());
        Assert.assertEquals(IllegalArgumentException.class,
                Assert.assertThrows(CompletionException.class, loaded::join).getCause().getClass());
        runPendingRetries();
        Mockito.verify(rpc).describeTopic(Mockito.any(), Mockito.any());
    }

    @Test
    public void cancellationPreventsTheNextDescribe() {
        snapshots.add(snapshot());
        snapshots.add(snapshot(partition(0, "", "")));

        CompletableFuture<Topology> loaded = loader.load(RoutingMode.AUTO, null);
        loaded.cancel(false);
        retries.removeFirst().run();

        Assert.assertTrue(loaded.isCancelled());
        Assert.assertEquals(1, snapshots.size());
    }

    private void runPendingRetries() {
        while (!retries.isEmpty()) {
            retries.removeFirst().run();
        }
    }

    private static YdbTopic.DescribeTopicResult snapshot(YdbTopic.DescribeTopicResult.PartitionInfo... partitions) {
        YdbTopic.DescribeTopicResult.Builder result = YdbTopic.DescribeTopicResult.newBuilder()
                .setPartitioningSettings(YdbTopic.PartitioningSettings.newBuilder()
                        .setAutoPartitioningSettings(YdbTopic.AutoPartitioningSettings.newBuilder()
                                .setStrategy(YdbTopic.AutoPartitioningStrategy.AUTO_PARTITIONING_STRATEGY_SCALE_UP)));
        for (YdbTopic.DescribeTopicResult.PartitionInfo partition : partitions) {
            result.addPartitions(partition);
        }
        return result.build();
    }

    private static YdbTopic.DescribeTopicResult.PartitionInfo partition(long id, String from, String to) {
        return YdbTopic.DescribeTopicResult.PartitionInfo.newBuilder()
                .setPartitionId(id)
                .setActive(true)
                .setKeyRange(YdbTopic.PartitionKeyRange.newBuilder()
                        .setFromBound(ByteString.copyFromUtf8(from))
                        .setToBound(ByteString.copyFromUtf8(to)))
                .build();
    }
}
