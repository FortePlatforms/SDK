package com.forteplatforms.sdk;

import com.forteplatforms.sdk.generated.model.MetricDatapointInput;
import com.forteplatforms.sdk.generated.model.MetricSeriesData;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/** A value that goes up and down. Every flush sends the last value of each series. */
public final class ForteGauge extends MeterInstrument {
    // A series not set for this long stops being sent.
    private static final long EXPIRY_MS = Duration.ofHours(1).toMillis();

    private static final class LastValue {
        final double value;
        final long setAtMillis;

        LastValue(double value, long setAtMillis) {
            this.value = value;
            this.setAtMillis = setAtMillis;
        }
    }

    private final Map<Map<String, String>, LastValue> values = new HashMap<>();

    ForteGauge(ForteMeter meter, String name) {
        super(meter, name);
    }

    public void set(double value) {
        set(value, null);
    }

    /** Sets the series for {@code dimensions} to {@code value}, which must be finite. */
    public void set(double value, Map<String, String> dimensions) {
        if (!Double.isFinite(value)) {
            throw new IllegalArgumentException("Gauge '" + name + "': values must be finite, got " + value + ".");
        }
        Map<String, String> key = meter.resolveDimensions(dimensions);
        if (!meter.isRecording()) {
            return;
        }
        boolean hasRoom;
        synchronized (meter.lock) {
            hasRoom = hasRoomForSeries(values, key);
            if (hasRoom) {
                values.put(key, new LastValue(value, System.currentTimeMillis()));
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
        Iterator<Map.Entry<Map<String, String>, LastValue>> it = values.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Map<String, String>, LastValue> entry = it.next();
            if (nowMillis - entry.getValue().setAtMillis > EXPIRY_MS) {
                it.remove();
            } else {
                out.add(createSeries(
                        name,
                        entry.getKey(),
                        new MetricDatapointInput().timestamp(timestamp).value(entry.getValue().value)));
            }
        }
    }
}
