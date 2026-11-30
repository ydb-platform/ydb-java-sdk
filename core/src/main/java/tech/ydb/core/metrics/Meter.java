package tech.ydb.core.metrics;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import io.grpc.ExperimentalApi;

/**
 * Entry point to create metric instruments. The interface is dependency-free, so the SDK core does
 * not require an OpenTelemetry runtime to compile or run. Implementations must be thread-safe.
 */
@ExperimentalApi("YDB Meter is experimental and API may change without notice")
public interface Meter {
    Meter NOOP = new Meter() { };

    /**
     * Latency bucket boundaries in seconds recommended by the OpenTelemetry database semantic conventions for
     * {@code db.client.operation.duration}:
     * <a href="https://opentelemetry.io/docs/specs/semconv/db/database-metrics/">Semantic conventions for database
     * client metrics</a>.
     */
    List<Double> LATENCY_BUCKETS = Collections.unmodifiableList(
            Arrays.asList(0.001, 0.005, 0.01, 0.05, 0.1, 0.5, 1d, 5d, 10d));

    default LongCounter createCounter(String name, String unit, String description) {
        return LongCounter.NOOP;
    }

    /**
     * Creates a histogram of durations in seconds. {@link OpenTelemetryMeter} uses the {@link #LATENCY_BUCKETS}
     * bucket boundaries.
     */
    default DoubleHistogram createHistogram(String name, String unit, String description) {
        return DoubleHistogram.NOOP;
    }

    /**
     * Creates a histogram with recommended explicit bucket boundaries. Backends without bucket support fall back
     * to {@link #createHistogram(String, String, String)}.
     */
    default DoubleHistogram createHistogram(String name, String unit, String description, List<Double> buckets) {
        return createHistogram(name, unit, description);
    }

    /**
     * Creates a gauge callback without a registration handle.
     *
     * @deprecated Use {@link #registerLongGauge} to manage the callback lifecycle.
     */
    @Deprecated
    default void createLongGauge(String name, String unit, String description, Consumer<LongMeasurement> callback) {
        // noop: the backend never queries the callback
    }

    /**
     * Registers a gauge callback. Close the returned handle when its source is closed.
     * Backends implementing only {@link #createLongGauge} retain their existing lifecycle;
     * override this method to support unregistering callbacks.
     */
    default MetricRegistration registerLongGauge(
            String name, String unit, String description, Consumer<LongMeasurement> callback) {
        createLongGauge(name, unit, description, callback);
        return MetricRegistration.NOOP;
    }

    /**
     * Registers a floating-point gauge callback. Close the returned handle when its source is closed.
     */
    default MetricRegistration registerDoubleGauge(
            String name, String unit, String description, Consumer<DoubleMeasurement> callback) {
        return MetricRegistration.NOOP;
    }
}
