package com.forteplatforms.sdk;

import com.forteplatforms.sdk.generated.model.MetricDatapointInput;
import com.forteplatforms.sdk.generated.model.MetricSeriesData;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A distribution of observed values in fixed buckets. Each flush sends, per series, one datapoint that summarizes the
 * observations since the previous flush: their sum, count, exact min and max, and how many fell in each bucket.
 */
public final class ForteHistogram extends MeterInstrument {
    /** Bucket upper bounds used when none are given. They suit durations in milliseconds. */
    static final double[] DEFAULT_BUCKETS = {5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000};

    // A datapoint carries at most 100 distribution entries, and the overflow bucket takes one.
    private static final int MAX_BUCKETS = 99;

    private final class SeriesState {
        // Per-bucket, not cumulative; the last slot holds everything above the highest bound.
        final long[] bucketCounts = new long[bounds.length + 1];
        double sum;
        long count;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
    }

    final double[] bounds;
    private Map<Map<String, String>, SeriesState> states = new HashMap<>();

    ForteHistogram(ForteMeter meter, String name, double[] bounds) {
        super(meter, name);
        this.bounds = bounds;
    }

    /** Validates bucket bounds and normalizes -0.0 to 0.0 so bucket lookup compares numerically. */
    static double[] normalizeBuckets(double[] buckets) {
        if (buckets.length > MAX_BUCKETS) {
            throw new IllegalArgumentException(
                    "A histogram can have at most " + MAX_BUCKETS + " buckets, got " + buckets.length + ".");
        }
        double[] result = new double[buckets.length];
        for (int i = 0; i < buckets.length; i++) {
            if (!Double.isFinite(buckets[i])) {
                throw new IllegalArgumentException("Histogram buckets must be finite, got " + buckets[i] + ".");
            }
            result[i] = buckets[i] + 0.0;
            if (i > 0 && !(result[i] > result[i - 1])) {
                throw new IllegalArgumentException(
                        "Histogram buckets must be sorted ascending with no duplicates: " + Arrays.toString(buckets));
            }
        }
        return result;
    }

    public void observe(double value) {
        observe(value, null);
    }

    /** Records {@code value}, which must be finite, in the series for {@code dimensions}. */
    public void observe(double value, Map<String, String> dimensions) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException(
                    "Histogram '" + name + "': observations must be finite, got " + value + ".");
        }
        Map<String, String> key = meter.resolveDimensions(dimensions);
        if (!meter.isRecording()) {
            return;
        }
        double normalized = value + 0.0;
        int bucket = Arrays.binarySearch(bounds, normalized);
        if (bucket < 0) {
            bucket = -bucket - 1;
        }
        boolean hasRoom;
        synchronized (meter.lock) {
            hasRoom = hasRoomForSeries(states, key);
            if (hasRoom) {
                SeriesState state = states.computeIfAbsent(key, k -> new SeriesState());
                state.bucketCounts[bucket]++;
                state.sum += value;
                state.count++;
                state.min = Math.min(state.min, normalized);
                state.max = Math.max(state.max, normalized);
            }
        }
        if (!hasRoom) {
            warnSeriesLimitReached();
            return;
        }
        meter.onRecorded();
    }

    @Override
    void collect(OffsetDateTime timestamp, long nowMillis, List<MetricSeriesData> out) {
        for (Map.Entry<Map<String, String>, SeriesState> entry : states.entrySet()) {
            SeriesState state = entry.getValue();
            if (state.count == 0) {
                continue;
            }
            List<Double> values = new ArrayList<>();
            List<Long> counts = new ArrayList<>();
            for (int i = 0; i < state.bucketCounts.length; i++) {
                if (state.bucketCounts[i] > 0) {
                    // The overflow bucket has no upper bound, so it is reported at the largest observation.
                    values.add(i < bounds.length ? bounds[i] : state.max);
                    counts.add(state.bucketCounts[i]);
                }
            }
            out.add(createSeries(
                    name,
                    entry.getKey(),
                    new MetricDatapointInput()
                            .timestamp(timestamp)
                            .sum(state.sum)
                            .count(state.count)
                            .min(state.min)
                            .max(state.max)
                            .values(values)
                            .counts(counts)));
        }
        states = new HashMap<>();
    }
}
