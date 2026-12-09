package com.forteplatforms.sdk;

import com.forteplatforms.sdk.generated.model.MetricDatapointInput;
import com.forteplatforms.sdk.generated.model.MetricSeriesData;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** State shared by every {@link ForteMeter} instrument. Accumulators are guarded by {@link ForteMeter#lock}. */
abstract class MeterInstrument {
    // The API keeps at most this many active series per metric and rejects the rest, so more aren't held here.
    private static final int MAX_SERIES = 1_000;

    final ForteMeter meter;
    final String name;

    MeterInstrument(ForteMeter meter, String name) {
        this.meter = meter;
        this.name = name;
    }

    /** Whether {@code series} already holds {@code key} or has room for it. Called holding the lock. */
    static boolean hasRoomForSeries(Map<Map<String, String>, ?> series, Map<String, String> key) {
        return series.size() < MAX_SERIES || series.containsKey(key);
    }

    void warnSeriesLimitReached() {
        meter.warnOnce(
                "series-limit:" + name,
                "Forte metrics: " + name + " has " + MAX_SERIES + " series, the most Forte keeps for one metric."
                        + " Values for other dimension combinations are dropped. A dimension with unbounded values,"
                        + " such as a user or request id, usually causes this.");
    }

    /** Appends this instrument's series to a batch and resets what it sends as deltas. Called holding the lock. */
    abstract void collect(OffsetDateTime timestamp, long nowMillis, List<MetricSeriesData> out);

    static MetricSeriesData createSeries(
            String metricName, Map<String, String> dimensions, MetricDatapointInput datapoint) {
        return new MetricSeriesData()
                .metricName(metricName)
                .dimensions(dimensions)
                .addDatapointsItem(datapoint);
    }
}
