package com.forteplatforms.sdk;

import com.forteplatforms.sdk.generated.model.MetricDatapointInput;
import com.forteplatforms.sdk.generated.model.MetricSeriesData;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A monotonically increasing count. Each flush sends what was added since the previous one. */
public final class ForteCounter extends MeterInstrument {
    private Map<Map<String, String>, Double> deltas = new HashMap<>();

    ForteCounter(ForteMeter meter, String name) {
        super(meter, name);
    }

    public void inc() {
        inc(1, null);
    }

    public void inc(double value) {
        inc(value, null);
    }

    public void inc(Map<String, String> dimensions) {
        inc(1, dimensions);
    }

    /** Adds {@code value}, which must be finite and at least 0, to the series for {@code dimensions}. */
    public void inc(double value, Map<String, String> dimensions) {
        if (!Double.isFinite(value) || value < 0) {
            throw new IllegalArgumentException(
                    "Counter '" + name + "': increments must be finite and at least 0, got " + value + ".");
        }
        Map<String, String> key = meter.resolveDimensions(dimensions);
        if (!meter.isRecording()) {
            return;
        }
        boolean hasRoom;
        synchronized (meter.lock) {
            hasRoom = hasRoomForSeries(deltas, key);
            if (hasRoom) {
                deltas.merge(key, value, Double::sum);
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
        for (Map.Entry<Map<String, String>, Double> entry : deltas.entrySet()) {
            if (entry.getValue() != 0) {
                out.add(createSeries(
                        name,
                        entry.getKey(),
                        new MetricDatapointInput().timestamp(timestamp).value(entry.getValue())));
            }
        }
        deltas = new HashMap<>();
    }
}
