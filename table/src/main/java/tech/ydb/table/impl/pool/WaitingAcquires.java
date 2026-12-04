package tech.ydb.table.impl.pool;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

final class WaitingAcquires<T> {
    private final ConcurrentSkipListMap<Waiter<T>, Waiter<T>> queue = new ConcurrentSkipListMap<>();
    private final AtomicLong sequence = new AtomicLong();
    private final AtomicInteger count = new AtomicInteger();

    int count() {
        return count.get();
    }

    boolean compareAndReserve(int expectedCount) {
        return count.compareAndSet(expectedCount, expectedCount + 1);
    }

    void releaseReservation(Waiter<T> waiter) {
        if (waiter.release()) {
            count.decrementAndGet();
        }
    }

    Waiter<T> newWaiter(CompletableFuture<T> acquire) {
        return new Waiter<>(this, acquire, sequence.getAndIncrement());
    }

    void offer(Waiter<T> waiter) {
        // The waiter is also the key, so enqueue does not need to box the sequence number.
        queue.put(waiter, waiter);
    }

    Waiter<T> pollFirst() {
        Map.Entry<Waiter<T>, Waiter<T>> entry = queue.pollFirstEntry();
        return entry == null ? null : entry.getValue();
    }

    boolean remove(Waiter<T> waiter) {
        if (!queue.remove(waiter, waiter)) {
            return false;
        }
        releaseReservation(waiter);
        return true;
    }

    static final class Waiter<T> implements Comparable<Waiter<T>>, BiConsumer<T, Throwable> {
        @SuppressWarnings("rawtypes")
        private static final AtomicIntegerFieldUpdater<Waiter> RELEASED =
                AtomicIntegerFieldUpdater.newUpdater(Waiter.class, "released");

        private final WaitingAcquires<T> owner;
        final CompletableFuture<T> acquire;
        private final long order;
        private volatile int released;

        private Waiter(WaitingAcquires<T> owner, CompletableFuture<T> acquire, long order) {
            this.owner = owner;
            this.acquire = acquire;
            this.order = order;
        }

        private boolean release() {
            return released == 0 && RELEASED.compareAndSet(this, 0, 1);
        }

        @Override
        public int compareTo(Waiter<T> other) {
            return Long.compareUnsigned(order, other.order);
        }

        @Override
        public void accept(T object, Throwable error) {
            if (released == 0) {
                // A resize can temporarily detach this waiter. Completion still frees its slot.
                if (!owner.remove(this)) {
                    owner.releaseReservation(this);
                }
            }
        }
    }
}
