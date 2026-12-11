package tech.ydb.topic.write.impl.multi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import com.google.protobuf.ByteString;
import org.junit.Assert;
import org.junit.Test;
import org.junit.function.ThrowingRunnable;

import tech.ydb.proto.topic.YdbTopic;
import tech.ydb.topic.description.PartitionInfo;
import tech.ydb.topic.settings.AutoPartitioningStrategy;
import tech.ydb.topic.write.impl.multi.Topology.Route;

public class MultiWriterRoutingTest {
    @Test
    public void hashesMatchReferenceVectors() {
        // Columns: raw input hex, Murmur2Hash32(seed 0x9747b28c), Murmur2Hash64A(seed
        // 0).
        String[][] vectors = {
                { "", "106e08d9", "0000000000000000" },
                { "61", "a2d0b27c", "071717d2d36b6b11" },
                { "6162", "12d8262a", "62be85b2fe53d1f8" },
                { "616263", "1c94221b", "9cc9c33498a95efb" },
                { "61626364", "b11ab5f4", "ec1044c45cc5097a" },
                { "6162636465", "1b897edd", "1182974836d6dbb7" },
                { "616263646566", "6f7fdafc", "b78e3425fc996779" },
                { "61626364656667", "eb595499", "241aa52b0a62005d" },
                { "6162636465666768", "c70d55dd", "afdb0257ff41aa98" },
                { "616263646566676869", "db106fbe", "c9b9d84356146ac2" },
                { "68656c6c6f", "7f1ddbbd", "1e68d17c457bf117" },
                { "726573756d65", "e9bd9132", "9af1db2d8aa0f1b0" },
                { "f09f9a80", "2d67d1c1", "1670199edc5ecaa3" },
                { "610062", "fed14e49", "f24435ae2d6f1cac" },
                { "80ff007f", "fcb12a3c", "da44aab3968cfbbe" },
                { "70726f64756365722d707265666978", "15dc366d", "4f45737d1188fc48" }
        };
        for (String[] vector : vectors) {
            byte[] input = hex(vector[0]);
            Assert.assertEquals(vector[0], Integer.parseUnsignedInt(vector[1], 16), KeyHash.murmur32(input));
            Assert.assertEquals(vector[0], Long.parseUnsignedLong(vector[2], 16), KeyHash.murmur64(input));
        }
    }

    @Test
    public void stringKeysUseUtf8AndNetworkByteOrder() {
        Assert.assertArrayEquals(hex("9af1db2d8aa0f1b0"), KeyHash.boundKey("resume"));
        Assert.assertArrayEquals(hex("1670199edc5ecaa3"), KeyHash.boundKey("\uD83D\uDE80"));
        Assert.assertArrayEquals(hex("f24435ae2d6f1cac"), KeyHash.boundKey("a\0b"));
        Assert.assertArrayEquals(new byte[8], KeyHash.boundKey(""));
        Assert.assertEquals(0x7ed14e49, KeyHash.kafkaHash("a\0b"));
    }

    @Test
    public void kafkaRoutingSortsPartitionIdsAndMasksSignBit() {
        Topology topology = fixed(RoutingMode.HASH, plain(90), plain(2), plain(30));
        Route route = topology.route("a", null);
        Assert.assertEquals(30, route.getPartitionId());
        Assert.assertNull(route.getPartitionKey());
        Assert.assertEquals(2, topology.route("", null).getPartitionId());
        Assert.assertEquals(2, topology.route("abc", null).getPartitionId());
        Assert.assertEquals(90, topology.route("resume-key", null).getPartitionId());
        Assert.assertThrows(IllegalArgumentException.class, () -> topology.route("a", 2L));
        Assert.assertThrows(NullPointerException.class, () -> topology.route(null, null));
    }

    @Test
    public void boundRoutingUsesUnsignedInclusiveLowerExclusiveUpper() {
        Topology topology = split();
        Assert.assertEquals(1, topology.routeBound(hex("7fffffffffffffff")));
        Assert.assertEquals(2, topology.routeBound(hex("8000000000000000")));
        Assert.assertEquals(2, topology.routeBound(hex("ffffffffffffffff")));
    }

    @Test
    public void boundRoutesStringKeysBelowAndAtTheSplitBoundary() {
        String boundary = "9af1db2d8aa0f1b0";
        Topology topology = fixed(RoutingMode.BOUND, bounded(1, "", boundary), bounded(2, boundary, ""));
        Route lower = topology.route("a", null);
        Route upper = topology.route("resume", null);
        Route empty = topology.route("", null);

        Assert.assertEquals(1, lower.getPartitionId());
        Assert.assertArrayEquals(hex("071717d2d36b6b11"), lower.getPartitionKey());
        Assert.assertEquals(2, upper.getPartitionId());
        Assert.assertArrayEquals(hex(boundary), upper.getPartitionKey());
        Assert.assertEquals(1, empty.getPartitionId());
        Assert.assertArrayEquals(hex("0000000000000000"), empty.getPartitionKey());
        Assert.assertThrows(NullPointerException.class, () -> topology.route(null, null));
        Assert.assertThrows(IllegalArgumentException.class, () -> topology.route("a", 2L));
    }

    @Test
    public void explicitRefreshIgnoresRangeChanges() {
        Topology previous = fixed(RoutingMode.EXPLICIT, bounded(7, "", ""));

        for (PartitionInfo row : Arrays.asList(plain(7), bounded(7, "80", ""), bounded(7, "", ""))) {
            Topology updated = Topology.refresh(previous, Collections.singletonList(row),
                    RoutingMode.EXPLICIT, AutoPartitioningStrategy.DISABLED);

            Route route = updated.route(null, 7L);
            Assert.assertEquals(7, route.getPartitionId());
            Assert.assertNull(route.getPartitionKey());
            previous = updated;
        }
    }

    @Test
    public void explicitRoutesWithOverlappingChildRanges() {
        PartitionInfo parent = node(0, false, "", "", longs(), longs(1, 2));
        PartitionInfo left = node(1, true, "", "c0", longs(0), longs());
        PartitionInfo right = node(2, true, "80", "", longs(0), longs());

        Topology topology = fixed(RoutingMode.EXPLICIT, parent, left, right);

        Assert.assertEquals(1, topology.route(null, 1L).getPartitionId());
        Assert.assertEquals(2, topology.route(null, 2L).getPartitionId());
    }

    @Test
    public void autoUsesTopicStrategyAndExplicitRanges() {
        PartitionInfo unranged = plain(0);
        Assert.assertNull(fixed(RoutingMode.AUTO, unranged).route("resume", null).getPartitionKey());
        Assert.assertArrayEquals(hex("9af1db2d8aa0f1b0"),
                fixed(RoutingMode.AUTO, bounded(0, "", "")).route("resume", null).getPartitionKey());
        for (AutoPartitioningStrategy strategy : Arrays.asList(AutoPartitioningStrategy.SCALE_UP,
                AutoPartitioningStrategy.SCALE_UP_AND_DOWN, AutoPartitioningStrategy.PAUSED)) {
            Topology initial = new Topology(Collections.singletonList(unranged), RoutingMode.AUTO, strategy);
            Route route = initial.route("resume", null);
            Assert.assertEquals(strategy.name(), 0, route.getPartitionId());
            Assert.assertArrayEquals(strategy.name(), hex("9af1db2d8aa0f1b0"), route.getPartitionKey());
        }
        Assert.assertThrows(IllegalArgumentException.class,
                () -> fixed(RoutingMode.HASH, bounded(0, "", "")));
    }

    @Test
    public void autoUsesHashForMissingStrategyWithoutRanges() {
        Topology topology = new Topology(Arrays.asList(plain(90), plain(2)), RoutingMode.AUTO, null);

        Route route = topology.route("a", null);
        Assert.assertEquals(2, route.getPartitionId());
        Assert.assertNull(route.getPartitionKey());
        Assert.assertEquals(90, topology.route("abc", null).getPartitionId());
    }

    @Test
    public void autoUsesBoundForMissingStrategyWithRanges() {
        Topology topology = new Topology(Arrays.asList(bounded(0, "", "80"), bounded(1, "80", "")),
                RoutingMode.AUTO, null);

        Assert.assertEquals(0, topology.route("a", null).getPartitionId());
        Route route = topology.route("resume", null);
        Assert.assertEquals(1, route.getPartitionId());
        Assert.assertArrayEquals(hex("9af1db2d8aa0f1b0"), route.getPartitionKey());
    }

    @Test
    public void boundRoutesByRangeWhenPartitionIdsAndRowsAreOutOfOrder() {
        PartitionInfo root = node(0, false, "", "", longs(), longs(2, 90));
        PartitionInfo left = node(90, true, "", "80", longs(0), longs());
        PartitionInfo right = node(2, true, "80", "", longs(0), longs());
        List<PartitionInfo> rows = Arrays.asList(right, root, left);
        Topology topology = new Topology(rows, RoutingMode.BOUND, AutoPartitioningStrategy.DISABLED);

        Assert.assertEquals(90, topology.routeBound(hex("7fffffffffffffff")));
        Assert.assertEquals(2, topology.routeBound(hex("8000000000000000")));
    }

    @Test
    public void autoRoutesBeforeAndAfterTheFirstSplitWithOrWithoutRootBounds() {
        Topology initial = auto(plain(0));
        Topology describedWithRange = auto(bounded(0, "", ""));
        Topology refreshedWithRange = Topology.refresh(initial, Collections.singletonList(bounded(0, "", "")),
                RoutingMode.AUTO, AutoPartitioningStrategy.SCALE_UP);
        Topology refreshedWithoutRange = Topology.refresh(describedWithRange, Collections.singletonList(plain(0)),
                RoutingMode.AUTO, null);
        for (Topology whole : Arrays.asList(initial, describedWithRange, refreshedWithRange, refreshedWithoutRange)) {
            Route route = whole.route("resume", null);
            Assert.assertEquals(0, route.getPartitionId());
            Assert.assertArrayEquals(hex("9af1db2d8aa0f1b0"), route.getPartitionKey());
        }
        PartitionInfo left = node(1, true, "", "8000000000000000", longs(0), longs());
        PartitionInfo right = node(2, true, "8000000000000000", "", longs(0), longs());
        for (PartitionInfo root : Arrays.asList(node(0, false, null, null, longs(), longs(1, 2)),
                node(0, false, "", "", longs(), longs(1, 2)))) {
            Route before = initial.route("resume", null);
            Topology successor = Topology.refresh(initial, Arrays.asList(root, left, right),
                    RoutingMode.AUTO, null);
            Route after = successor.route("resume", null);

            Assert.assertEquals(0, before.getPartitionId());
            Assert.assertEquals(2, after.getPartitionId());
            Assert.assertArrayEquals(before.getPartitionKey(), after.getPartitionKey());
            Assert.assertEquals(1, successor.route("a", null).getPartitionId());
        }
    }

    @Test
    public void boundRequiresRangesWithMultipleRows() {
        PartitionInfo root = node(0, false, null, null, longs(), longs(1, 2));
        PartitionInfo left = node(1, true, "", "80", longs(0), longs());
        assertPermanent(() -> auto(
                root, left, node(2, true, null, null, longs(0), longs())));
        assertPermanent(() -> auto(plain(0), plain(1)));
        assertPermanent(() -> fixed(RoutingMode.BOUND, root, plain(1)));
    }

    @Test
    public void explicitPartitionDoesNotGuessChildAfterSplit() {
        Topology previous = fixed(RoutingMode.EXPLICIT, plain(0));
        Assert.assertEquals(0, previous.route("", 0L).getPartitionId());
        Topology topology = Topology.refresh(previous, Arrays.asList(splitRows()), RoutingMode.EXPLICIT,
                AutoPartitioningStrategy.SCALE_UP);
        Route route = topology.route("", 2L);
        Assert.assertEquals(2, route.getPartitionId());
        Assert.assertNull(route.getPartitionKey());
        Assert.assertThrows(IllegalArgumentException.class, () -> topology.route("", 0L));
        Assert.assertThrows(IllegalArgumentException.class, () -> topology.route("", 3L));
        Assert.assertThrows(IllegalArgumentException.class, () -> topology.route("", null));
    }

    @Test
    public void rejectsGapsAndMissingEndpointsAsIncompleteAtStartup() {
        Assert.assertThrows(IncompleteTopologyException.class,
                () -> auto(bounded(0, "", "40"), bounded(1, "80", "")));
        Assert.assertThrows(IncompleteTopologyException.class, () -> auto(bounded(0, "01", "")));
        Assert.assertThrows(IncompleteTopologyException.class, () -> auto(bounded(0, "", "ff")));
    }

    @Test
    public void rejectsOverlapsAndInvalidRangesAsMalformed() {
        assertInvalid(bounded(0, "", "c0"), bounded(1, "80", ""));
        assertInvalid(bounded(0, "", ""), bounded(1, "80", ""));
        assertInvalid(bounded(0, "", "80"), bounded(1, "80", "80"), bounded(2, "80", ""));
        assertInvalid(bounded(0, "80", "40"));
    }

    @Test
    public void boundRefreshRejectsOverlapAsMalformed() {
        Topology previous = fixed(RoutingMode.BOUND, bounded(0, "", ""));

        assertPermanent(() -> refreshBound(previous, bounded(1, "", "80"), bounded(2, "40", "")));
    }

    @Test
    public void autoRejectsMixedRangedAndUnrangedActivePartitions() {
        PartitionInfo left = bounded(0, "", "80");
        PartitionInfo right = plain(1);
        for (List<PartitionInfo> rows : Arrays.asList(Arrays.asList(left, right), Arrays.asList(right, left))) {
            assertPermanent(() -> new Topology(rows, RoutingMode.AUTO, null));
        }
    }

    @Test
    public void rejectsDuplicateAndNegativePartitionIds() {
        assertInvalid(plain(0), plain(0));
        assertInvalid(plain(-1));
    }

    @Test
    public void bootstrapsWithDanglingHistoricalParent() {
        PartitionInfo left = node(1, true, "", "80", longs(10), longs());
        PartitionInfo right = node(2, true, "80", "", longs(20), longs());

        Topology topology = fixed(RoutingMode.BOUND, right, left);

        Assert.assertEquals(1, topology.routeBound(hex("7f")));
        Assert.assertEquals(2, topology.routeBound(hex("80")));
    }

    @Test
    public void onlyRequiresCoverageOfAParentWhenItWasPreviouslyActive() {
        PartitionInfo parent = node(0, false, "", "", longs(), longs(1));
        PartitionInfo left = node(1, true, "", "80", longs(0), longs());
        PartitionInfo right = bounded(2, "80", "");
        Topology initial = fixed(RoutingMode.BOUND, parent, left, right);
        Assert.assertEquals(1, initial.routeBound(hex("7f")));
        Assert.assertEquals(2, initial.routeBound(hex("80")));

        Topology previous = fixed(RoutingMode.BOUND, bounded(0, "", ""));
        Assert.assertThrows(IncompleteTopologyException.class, () -> refreshBound(previous, parent, left, right));
        Assert.assertEquals(0, previous.routeBound(hex("80")));
    }

    @Test
    public void rejectsChangedHashPartitionSetAndAlgorithm() {
        Topology original = fixed(RoutingMode.HASH, plain(0), plain(1));
        assertIncompatible(() -> Topology.refresh(original, Arrays.asList(plain(0), plain(1), plain(2)),
                RoutingMode.HASH, AutoPartitioningStrategy.DISABLED));
        Topology hash = fixed(RoutingMode.HASH, plain(0));
        assertIncompatible(() -> refreshBound(hash, bounded(0, "", "")));
    }

    @Test
    public void hashRefreshRejectsReplacementWithSameActiveCount() {
        Topology previous = fixed(RoutingMode.HASH, plain(0));

        assertIncompatible(() -> Topology.refresh(previous, Collections.singletonList(plain(1)), RoutingMode.HASH,
                AutoPartitioningStrategy.DISABLED));
    }

    @Test
    public void hashRefreshKeepsRoutesWhenHistoricalRangeAppears() {
        PartitionInfo parent = node(0, false, null, null, longs(), longs(1, 2));
        PartitionInfo left = node(1, true, null, null, longs(0), longs());
        PartitionInfo right = node(2, true, null, null, longs(0), longs());
        Topology previous = fixed(RoutingMode.HASH, parent, left, right);
        PartitionInfo parentWithRange = node(0, false, "", "", longs(), longs(1, 2));

        Topology updated = Topology.refresh(previous, Arrays.asList(right, parentWithRange, left),
                RoutingMode.HASH, AutoPartitioningStrategy.DISABLED);

        Assert.assertEquals(1, updated.route("a", null).getPartitionId());
        Assert.assertEquals(2, updated.route("abc", null).getPartitionId());
    }

    @Test
    public void refreshesSplitWhenOnlyChildrenNameTheMissingParent() {
        Topology original = auto(plain(0));
        PartitionInfo right = node(2, true, "80", "", longs(0), longs());
        Topology direct = refreshBound(original, right, node(1, true, "", "80", longs(0), longs()));
        Assert.assertEquals(1, direct.routeBound(hex("7f")));
        Assert.assertEquals(2, direct.routeBound(hex("80")));
    }

    @Test
    public void prunesHistoricalParentWithoutChangingActiveRoutes() {
        Topology previous = split();
        for (List<Long> parents : Arrays.asList(longs(0), longs())) {
            Topology pruned = refreshBound(previous,
                    node(1, true, "", "8000000000000000", parents, longs()),
                    node(2, true, "8000000000000000", "", parents, longs()));

            for (String key : Arrays.asList("a", "resume")) {
                Route before = previous.route(key, null);
                Route after = pruned.route(key, null);
                Assert.assertEquals(before.getPartitionId(), after.getPartitionId());
                Assert.assertArrayEquals(before.getPartitionKey(), after.getPartitionKey());
            }
        }
    }

    @Test
    public void boundRoutesWithoutAnAnnouncedHistoricalChild() {
        PartitionInfo left = node(1, true, "", "80", longs(0), longs());
        PartitionInfo right = bounded(2, "80", "");
        PartitionInfo oldParent = node(0, false, "", "", longs(), longs(1, 9));
        Topology previous = fixed(RoutingMode.BOUND, left, right);

        Topology initial = fixed(RoutingMode.BOUND, oldParent, left, right);
        Topology refreshed = refreshBound(previous, oldParent, left, right);

        for (Topology topology : Arrays.asList(initial, refreshed)) {
            Assert.assertEquals(1, topology.routeBound(hex("7f")));
            Assert.assertEquals(2, topology.routeBound(hex("80")));
        }
    }

    @Test
    public void simultaneousSplitsRequireEachChildToMatchItsParentRange() {
        Topology previous = fixed(RoutingMode.BOUND, bounded(0, "", "80"), bounded(1, "80", ""));
        PartitionInfo first = node(2, true, "", "40", longs(0), longs());
        PartitionInfo second = node(3, true, "40", "80", longs(0), longs());
        PartitionInfo third = node(4, true, "80", "c0", longs(1), longs());
        PartitionInfo fourth = node(5, true, "c0", "", longs(1), longs());
        Topology updated = refreshBound(previous, fourth, second, first, third);

        Assert.assertEquals(2, updated.routeBound(hex("3f")));
        Assert.assertEquals(3, updated.routeBound(hex("40")));
        Assert.assertEquals(4, updated.routeBound(hex("80")));
        Assert.assertEquals(5, updated.routeBound(hex("c0")));

        assertIncompatible(() -> refreshBound(previous, first, node(3, true, "40", "80", longs(1), longs()),
                node(4, true, "80", "c0", longs(0), longs()), fourth));
    }

    @Test
    public void rejectsMissingExplicitDestinationWithoutGuessingAReplacement() {
        Topology original = fixed(RoutingMode.EXPLICIT, plain(0));
        PartitionInfo replacement = node(1, true, null, null, longs(0), longs());
        Assert.assertThrows(IncompleteTopologyException.class, () -> Topology.refresh(original,
                Collections.singletonList(replacement), RoutingMode.EXPLICIT, AutoPartitioningStrategy.DISABLED));
        Assert.assertEquals(0, original.route("", 0L).getPartitionId());
    }

    @Test
    public void refreshWaitsForActiveRangesWithoutRelyingOnAnnouncements() {
        Topology previous = fixed(RoutingMode.BOUND, bounded(0, "", ""));
        PartitionInfo root = node(0, false, "", "", longs(), longs());
        PartitionInfo left = node(1, true, "", "80", longs(0), longs());
        PartitionInfo right = node(2, true, "80", "", longs(0), longs());

        Topology complete = refreshBound(previous, right, root, left);
        Assert.assertEquals(1, complete.routeBound(hex("7f")));
        Assert.assertEquals(2, complete.routeBound(hex("80")));
        Assert.assertThrows(IncompleteTopologyException.class, () -> refreshBound(previous, root, right));
        Assert.assertThrows(IncompleteTopologyException.class, () -> refreshBound(previous, root));
        Assert.assertEquals(0, previous.routeBound(hex("80")));
    }

    @Test
    public void validButIncompatibleSnapshotsAreDistinguishableFromMalformedSnapshots() {
        Topology previous = fixed(RoutingMode.HASH, plain(0));
        PartitionInfo left = bounded(0, "", "80");
        PartitionInfo right = bounded(1, "80", "");
        Assert.assertEquals(1, fixed(RoutingMode.AUTO, left, right).routeBound(hex("80")));
        assertIncompatible(() -> Topology.refresh(previous, Arrays.asList(left, right), RoutingMode.AUTO, null));
        assertPermanent(() -> Topology.refresh(previous, Arrays.asList(left, plain(1)), RoutingMode.AUTO, null));
        Assert.assertEquals(0, previous.route("key", null).getPartitionId());
    }

    @Test
    public void boundUsesWholeRangeForASingleRowWithoutBounds() {
        PartitionInfo singleton = node(7, true, null, null, longs(0), longs());
        Topology before = fixed(RoutingMode.BOUND, bounded(7, "", ""));

        Topology initial = fixed(RoutingMode.BOUND, singleton);
        Topology updated = refreshBound(before, singleton);

        for (Topology topology : Arrays.asList(initial, updated)) {
            Assert.assertEquals(7, topology.routeBound(hex("00")));
            Assert.assertEquals(7, topology.routeBound(hex("ff")));
        }
    }

    @Test
    public void acceptsEachDirectSplitInSequence() {
        Topology original = fixed(RoutingMode.BOUND, plain(0));
        Topology split = refreshBound(original, splitRows());

        Topology next = refreshBound(split, cascadeRows());

        Assert.assertEquals(0, original.routeBound(hex("3f")));
        Assert.assertEquals(1, split.routeBound(hex("3f")));
        Assert.assertEquals(3, next.routeBound(hex("3f")));
        Assert.assertEquals(4, next.routeBound(hex("4000000000000000")));
        Assert.assertEquals(2, next.routeBound(hex("8000000000000000")));
    }

    @Test
    public void acceptsCascadedSplitWithoutIntermediateSnapshot() {
        Topology original = fixed(RoutingMode.BOUND, plain(0));

        Topology updated = refreshBound(original, cascadeRows());

        Assert.assertEquals(3, updated.routeBound(hex("3f")));
        Assert.assertEquals(4, updated.routeBound(hex("4000000000000000")));
        Assert.assertEquals(2, updated.routeBound(hex("8000000000000000")));
    }

    @Test
    public void rejectsCascadeWhenAnIntermediateParentLinkIsMissing() {
        Topology original = fixed(RoutingMode.BOUND, plain(0));
        PartitionInfo[] rows = cascadeRows();
        rows[1] = node(1, false, "", "8000000000000000", longs(), longs(3, 4));

        Assert.assertThrows(IncompleteTopologyException.class, () -> refreshBound(original, rows));
        Assert.assertEquals(0, original.routeBound(hex("40")));
    }

    @Test
    public void rejectsCyclesAndMergesInSplitParentChain() {
        Topology original = fixed(RoutingMode.BOUND, plain(0));

        for (List<Long> parents : Arrays.asList(longs(3), longs(0, 9))) {
            PartitionInfo[] rows = cascadeRows();
            rows[1] = node(1, false, "", "8000000000000000", parents, longs(3, 4));

            assertIncompatible(() -> refreshBound(original, rows));
        }
    }

    @Test
    public void splitRoutesWhenTheRetiredParentHasNoBoundsOrChildLinks() {
        PartitionInfo retained = bounded(9, "80", "");
        Topology before = fixed(RoutingMode.BOUND, bounded(0, "", "80"), retained);
        PartitionInfo retiring = node(0, false, null, null, longs(), longs());
        PartitionInfo left = node(1, true, "", "40", longs(0), longs());
        PartitionInfo right = node(2, true, "40", "80", longs(0), longs());

        Topology updated = refreshBound(before, retiring, right, retained, left);

        Assert.assertEquals(1, updated.routeBound(hex("3f")));
        Assert.assertEquals(2, updated.routeBound(hex("40")));
        Assert.assertEquals(9, updated.routeBound(hex("80")));
    }

    @Test
    public void unrelatedRouteCannotFillAGapBetweenDirectChildren() {
        Topology before = fixed(RoutingMode.BOUND, plain(0));
        PartitionInfo left = node(1, true, "", "40", longs(0), longs());
        PartitionInfo middle = bounded(2, "40", "80");
        PartitionInfo right = node(3, true, "80", "", longs(0), longs());

        Assert.assertThrows(IncompleteTopologyException.class, () -> refreshBound(before, right, middle, left));
    }

    @Test
    public void refreshDoesNotRecoverMissingRangesFromPreviousRows() {
        PartitionInfo left = bounded(1, "", "80");
        Topology before = fixed(RoutingMode.BOUND, left, bounded(2, "80", ""));

        assertPermanent(() -> refreshBound(before, left, plain(2)));
    }

    @Test
    public void boundRefreshRejectsMergingTwoActivePartitions() {
        Topology before = fixed(RoutingMode.BOUND, bounded(1, "", "80"), bounded(2, "80", ""));
        PartitionInfo child = node(3, true, "", "", longs(1, 2), longs());

        assertIncompatible(() -> refreshBound(before, child));
    }

    @Test
    public void splitRefreshRejectsAnActivePartitionWithMultipleParents() {
        PartitionInfo retained = node(9, true, "80", "", longs(7, 8), longs());
        Topology before = fixed(RoutingMode.BOUND, bounded(0, "", "80"), retained);
        PartitionInfo left = node(1, true, "", "40", longs(0), longs());
        PartitionInfo right = node(2, true, "40", "80", longs(0), longs());

        assertIncompatible(() -> refreshBound(before, left, right, retained));
    }

    private static Topology split() {
        return fixed(RoutingMode.BOUND, splitRows());
    }

    private static PartitionInfo[] splitRows() {
        return new PartitionInfo[] {
                node(0, false, "", "", longs(), longs(1, 2)),
                node(1, true, "", "8000000000000000", longs(0), longs()),
                node(2, true, "8000000000000000", "", longs(0), longs())
        };
    }

    private static PartitionInfo[] cascadeRows() {
        return new PartitionInfo[] {
                node(0, false, "", "", longs(), longs(1, 2)),
                node(1, false, "", "8000000000000000", longs(0), longs(3, 4)),
                node(2, true, "8000000000000000", "", longs(0), longs()),
                node(3, true, "", "4000000000000000", longs(1), longs()),
                node(4, true, "4000000000000000", "8000000000000000", longs(1), longs())
        };
    }

    private static void assertInvalid(PartitionInfo... partitions) {
        assertPermanent(() -> fixed(RoutingMode.AUTO, partitions));
    }

    private static void assertPermanent(ThrowingRunnable action) {
        Assert.assertEquals(IllegalArgumentException.class,
                Assert.assertThrows(IllegalArgumentException.class, action).getClass());
    }

    private static void assertIncompatible(ThrowingRunnable action) {
        Assert.assertThrows(Topology.IncompatibleTransformationException.class, action);
    }

    private static Topology refreshBound(Topology previous, PartitionInfo... partitions) {
        return Topology.refresh(previous, Arrays.asList(partitions), RoutingMode.BOUND,
                AutoPartitioningStrategy.DISABLED);
    }

    private static Topology fixed(RoutingMode mode, PartitionInfo... partitions) {
        return new Topology(Arrays.asList(partitions), mode, AutoPartitioningStrategy.DISABLED);
    }

    private static Topology auto(PartitionInfo... partitions) {
        return new Topology(Arrays.asList(partitions), RoutingMode.AUTO, AutoPartitioningStrategy.SCALE_UP);
    }

    private static PartitionInfo plain(long id) {
        return node(id, true, null, null, longs(), longs());
    }

    private static PartitionInfo bounded(long id, String from, String to) {
        return node(id, true, from, to, longs(), longs());
    }

    private static PartitionInfo node(long id, boolean active, String from, String to,
            List<Long> parents, List<Long> children) {
        YdbTopic.DescribeTopicResult.PartitionInfo.Builder info = YdbTopic.DescribeTopicResult.PartitionInfo
                .newBuilder()
                .setPartitionId(id).setActive(active)
                .addAllParentPartitionIds(parents).addAllChildPartitionIds(children);
        if (from != null) {
            info.setKeyRange(YdbTopic.PartitionKeyRange.newBuilder()
                    .setFromBound(ByteString.copyFrom(hex(from))).setToBound(ByteString.copyFrom(hex(to))));
        }
        return new PartitionInfo(info.build());
    }

    private static List<Long> longs(long... ids) {
        List<Long> result = new ArrayList<>();
        for (long id : ids) {
            result.add(id);
        }
        return result;
    }

    private static byte[] hex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int index = 0; index < bytes.length; index++) {
            bytes[index] = (byte) Integer.parseInt(value.substring(index * 2, index * 2 + 2), 16);
        }
        return bytes;
    }
}
