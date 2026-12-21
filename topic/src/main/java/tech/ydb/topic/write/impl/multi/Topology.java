package tech.ydb.topic.write.impl.multi;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

import javax.annotation.Nullable;

import tech.ydb.topic.description.PartitionInfo;
import tech.ydb.topic.settings.AutoPartitioningStrategy;

/**
 * Immutable, validated topic snapshot. Only a compatible successor can replace
 * it. In BOUND mode, the active descendants of a split must cover the old range;
 * partition merges are not supported.
 */
final class Topology {
    private static final String NO_ACTIVE_PARTITIONS = "Topology has no active partitions";

    private final Map<Long, PartitionInfo> partitions;
    private final List<PartitionInfo> active = new ArrayList<>();
    private final List<Range> ranges = new ArrayList<>();
    private final RoutingMode routingMode;

    Topology(List<PartitionInfo> description, RoutingMode requested, AutoPartitioningStrategy strategy) {
        this(description, requested, strategy, null);
    }

    private Topology(List<PartitionInfo> description, RoutingMode requested, AutoPartitioningStrategy strategy,
            Topology previous) {
        Objects.requireNonNull(description, "partitions");
        Objects.requireNonNull(requested, "routing mode");
        if (previous != null && requested != RoutingMode.AUTO) {
            requireSameRoutingMode(previous.routingMode, requested);
        }
        if (description.isEmpty()) {
            throw new IncompleteTopologyException(NO_ACTIVE_PARTITIONS);
        }
        RoutingMode mode = requested;
        if (mode == RoutingMode.AUTO && ((previous != null && previous.routingMode == RoutingMode.BOUND)
                || (strategy != null && strategy != AutoPartitioningStrategy.DISABLED))) {
            mode = RoutingMode.BOUND;
        }
        this.partitions = readPartitions(description, mode);
        if (active.isEmpty()) {
            throw new IncompleteTopologyException(NO_ACTIVE_PARTITIONS);
        }
        this.routingMode = mode == RoutingMode.AUTO ? (ranges.isEmpty() ? RoutingMode.HASH : RoutingMode.BOUND) : mode;
        if (routingMode == RoutingMode.HASH && previous != null && previous.routingMode == RoutingMode.HASH
                && !sameActiveIds(previous.active, active)) {
            throw new IncompatibleTransformationException("Hash partition set changed; ordering cannot be preserved");
        }
        if (routingMode == RoutingMode.BOUND) {
            ranges.sort(Comparator.comparing(range -> range.from, Topology::compareUnsigned));
            validateBoundRanges();
        }
    }

    private Map<Long, PartitionInfo> readPartitions(List<PartitionInfo> description, RoutingMode mode) {
        Consumer<PartitionInfo> readActive = activePartitionReader(mode, description.size() == 1);
        Map<Long, PartitionInfo> indexed = new TreeMap<>();
        for (PartitionInfo partition : description) {
            if (partition == null || partition.getPartitionId() < 0) {
                throw new IllegalArgumentException("Partition IDs must be nonnegative");
            }
            long id = partition.getPartitionId();
            if (indexed.put(id, partition) != null) {
                throw new IllegalArgumentException("Duplicate partition ID " + id);
            }
            if (readActive != null && partition.isActive()) {
                readActive.accept(partition);
            }
        }
        for (PartitionInfo partition : indexed.values()) {
            if (partition.isActive()) {
                active.add(partition);
            }
        }
        return Collections.unmodifiableMap(indexed);
    }

    @Nullable
    private Consumer<PartitionInfo> activePartitionReader(RoutingMode mode, boolean singlePartition) {
        switch (mode) {
            case HASH:
                return Topology::validateHashPartition;
            case BOUND:
                return partition -> readBoundRange(partition, singlePartition);
            case AUTO:
                return autoRangeReader();
            case EXPLICIT:
                return null;
            default:
                throw new IllegalArgumentException("Unknown routing mode: " + mode);
        }
    }

    private static void validateHashPartition(PartitionInfo partition) {
        if (partition.hasKeyRange()) {
            throw new IllegalArgumentException("Hash routing requires partitions without key ranges");
        }
    }

    private void readBoundRange(PartitionInfo partition, boolean singlePartition) {
        if (partition.hasKeyRange()) {
            ranges.add(new Range(partition));
        } else if (singlePartition) {
            ranges.add(new Range(partition.getPartitionId(), Range.WHOLE.from, Range.WHOLE.to));
        } else {
            throw missingKeyRange(partition.getPartitionId());
        }
    }

    private Consumer<PartitionInfo> autoRangeReader() {
        return new Consumer<PartitionInfo>() {
            private long firstPartitionWithoutRange = -1;

            @Override
            public void accept(PartitionInfo partition) {
                if (partition.hasKeyRange()) {
                    if (firstPartitionWithoutRange >= 0) {
                        throw missingKeyRange(firstPartitionWithoutRange);
                    }
                    ranges.add(new Range(partition));
                    return;
                }
                if (!ranges.isEmpty()) {
                    throw missingKeyRange(partition.getPartitionId());
                }
                if (firstPartitionWithoutRange < 0) {
                    firstPartitionWithoutRange = partition.getPartitionId();
                }
            }
        };
    }

    private void validateBoundRanges() {
        Range previous = ranges.get(0);
        if (previous.from.length != 0) {
            throw missingCoverage();
        }
        for (int i = 1; i < ranges.size(); i++) {
            if (previous.to.length == 0) {
                throw new IllegalArgumentException("Key ranges overlap");
            }
            Range next = ranges.get(i);
            int order = compareUnsigned(previous.to, next.from);
            if (order > 0) {
                throw new IllegalArgumentException("Key ranges overlap");
            }
            if (order < 0) {
                throw missingCoverage();
            }
            previous = next;
        }
        if (previous.to.length != 0) {
            throw missingCoverage();
        }
    }

    private static IllegalArgumentException missingKeyRange(long id) {
        return new IllegalArgumentException("Missing key range for active partition " + id);
    }

    private static IncompleteTopologyException missingCoverage() {
        return new IncompleteTopologyException("Key ranges do not cover the whole key space");
    }

    static Topology refresh(Topology previous, List<PartitionInfo> description, RoutingMode requested,
            AutoPartitioningStrategy strategy) {
        Objects.requireNonNull(previous, "previous topology");
        Topology candidate = new Topology(description, requested, strategy, previous);
        if (requested == RoutingMode.AUTO) {
            requireSameRoutingMode(previous.routingMode, candidate.routingMode);
        }
        if (candidate.routingMode == RoutingMode.BOUND) {
            candidate.validateSplits(previous);
        } else if (candidate.routingMode == RoutingMode.EXPLICIT) {
            for (PartitionInfo old : previous.active) {
                if (!candidate.partitions.containsKey(old.getPartitionId())) {
                    throw new IncompleteTopologyException(
                            "Missing previously active partition " + old.getPartitionId());
                }
            }
        }
        return candidate;
    }

    private void validateSplits(Topology previous) {
        Map<Long, Range> retiring = new HashMap<>();
        for (Range old : previous.ranges) {
            PartitionInfo current = partitions.get(old.id);
            if (current == null || !current.isActive()) {
                retiring.put(old.id, old);
            }
        }
        if (retiring.isEmpty()) {
            return;
        }

        Map<Long, byte[]> coveredTo = new HashMap<>();
        for (Range child : ranges) {
            Range parent = findSplitParent(child.id, previous, retiring);
            if (parent == null) {
                continue;
            }
            if (!parent.contains(child)) {
                throw new IncompatibleTransformationException(
                        "Partition range outside its expected parent: " + child.id);
            }
            if (!Arrays.equals(coveredTo.getOrDefault(parent.id, parent.from), child.from)) {
                throw new IncompleteTopologyException("Children do not cover the range of partition " + parent.id);
            }
            coveredTo.put(parent.id, child.to);
        }
        for (Range parent : retiring.values()) {
            if (!Arrays.equals(coveredTo.get(parent.id), parent.to)) {
                throw new IncompleteTopologyException("Children do not cover the range of partition " + parent.id);
            }
        }
    }

    @Nullable
    private Range findSplitParent(long childId, Topology previous, Map<Long, Range> retiring) {
        Set<Long> visited = null;
        PartitionInfo current = partitions.get(childId);
        while (current != null) {
            long id = current.getPartitionId();
            List<Long> parents = current.getParentPartitionIds();
            if (parents.isEmpty()) {
                return null;
            }
            if (parents.size() > 1) {
                throw new IncompatibleTransformationException("Split child has multiple parents: " + id);
            }
            long parentId = parents.get(0);
            Range parent = retiring.get(parentId);
            if (parent != null) {
                return parent;
            }
            PartitionInfo old = previous.partitions.get(id);
            if (old != null && old.isActive()) {
                // This branch was already active in the previous snapshot.
                return null;
            }
            if (visited == null) {
                visited = new HashSet<>();
                visited.add(childId);
            }
            if (!visited.add(parentId)) {
                throw new IncompatibleTransformationException("Cycle in split parents of partition " + childId);
            }
            current = partitions.get(parentId);
        }
        return null;
    }

    private static void requireSameRoutingMode(RoutingMode previous, RoutingMode current) {
        if (current != previous) {
            throw new IncompatibleTransformationException("Routing mode must not change during writer lifetime");
        }
    }

    Route route(String key, Long explicitId) {
        if (routingMode == RoutingMode.EXPLICIT) {
            if (explicitId == null) {
                throw new IllegalArgumentException("Explicit routing requires a partition ID");
            }
            PartitionInfo selected = partitions.get(explicitId);
            if (selected == null || !selected.isActive()) {
                throw new IllegalArgumentException("Explicit partition is not active: " + explicitId);
            }
            return new Route(explicitId, null);
        }
        if (explicitId != null) {
            throw new IllegalArgumentException("Partition ID requires explicit routing");
        }
        Objects.requireNonNull(key, "key");
        if (routingMode == RoutingMode.BOUND) {
            byte[] partitionKey = KeyHash.boundKey(key);
            return new Route(routeBound(partitionKey), partitionKey);
        }
        long partitionId = active.get(KeyHash.kafkaHash(key) % active.size()).getPartitionId();
        return new Route(partitionId, null);
    }

    long routeBound(byte[] hashedKey) {
        if (routingMode != RoutingMode.BOUND) {
            throw new IllegalStateException("Bound routing is not selected");
        }
        int low = 0;
        int high = ranges.size();
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (compareUnsigned(ranges.get(middle).from, hashedKey) <= 0) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }
        return ranges.get(low - 1).id;
    }

    private static boolean sameActiveIds(List<PartitionInfo> previous, List<PartitionInfo> current) {
        if (previous.size() != current.size()) {
            return false;
        }
        // Both lists follow partition ID order from the map.
        for (int i = 0; i < previous.size(); i++) {
            if (previous.get(i).getPartitionId() != current.get(i).getPartitionId()) {
                return false;
            }
        }
        return true;
    }

    static int compareUnsigned(byte[] left, byte[] right) {
        int count = Math.min(left.length, right.length);
        for (int index = 0; index < count; index++) {
            int difference = (left[index] & 0xff) - (right[index] & 0xff);
            if (difference != 0) {
                return difference;
            }
        }
        return Integer.compare(left.length, right.length);
    }

    /** The incoming topology conflicts with the accepted routing. */
    static final class IncompatibleTransformationException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        private IncompatibleTransformationException(String message) {
            super(message);
        }
    }

    private static final class Range {
        private static final Range WHOLE = new Range(-1, new byte[0], new byte[0]);

        private final long id;
        private final byte[] from;
        private final byte[] to;

        private Range(PartitionInfo partition) {
            this(partition.getPartitionId(), partition.getFromBound(), partition.getToBound());
        }

        private Range(long id, byte[] from, byte[] to) {
            if (from.length != 0 && to.length != 0 && compareUnsigned(from, to) >= 0) {
                throw new IllegalArgumentException("Empty or inverted key range for partition " + id);
            }
            this.id = id;
            this.from = from;
            this.to = to;
        }

        private boolean contains(Range child) {
            return (from.length == 0 || compareUnsigned(child.from, from) >= 0)
                    && (to.length == 0 || (child.to.length != 0 && compareUnsigned(child.to, to) <= 0));
        }
    }

    static final class Route {
        private final long partitionId;
        @Nullable
        private final byte[] partitionKey;

        private Route(long partitionId, @Nullable byte[] partitionKey) {
            this.partitionId = partitionId;
            this.partitionKey = partitionKey;
        }

        long getPartitionId() {
            return partitionId;
        }

        /** Returns a copy of the BOUND key, or null for other routing modes. */
        @Nullable
        byte[] getPartitionKey() {
            return partitionKey == null ? null : partitionKey.clone();
        }
    }
}
