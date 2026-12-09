package com.forteplatforms.metrics.micrometer;

import com.forteplatforms.metrics.MetricsSource;
import com.forteplatforms.metrics.Sample;
import com.forteplatforms.metrics.SampleKind;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.FunctionTimer;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.Measurement;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Maps Micrometer meters to Prometheus-style series. Timers are reported in seconds. */
final class MicrometerSource implements MetricsSource {
    private final MeterRegistry registry;

    MicrometerSource(MeterRegistry registry) {
        this.registry = registry;
    }

    @Override
    public List<Sample> collect() {
        List<Sample> samples = new ArrayList<>();
        for (Meter meter : registry.getMeters()) {
            Meter.Id id = meter.getId();
            // Registries without native histograms mirror each bucket as a "<name>.histogram" gauge; the timer's own
            // datapoint already carries them.
            if (meter instanceof Gauge && id.getName().endsWith(".histogram") && id.getTag("le") != null) {
                continue;
            }
            String name = toMetricName(id.getName());
            Map<String, String> labels = new LinkedHashMap<>();
            for (Tag tag : id.getTags()) {
                labels.put(toLabelKey(tag.getKey()), tag.getValue());
            }

            if (meter instanceof Counter) {
                samples.add(new Sample(withTotal(name), SampleKind.COUNTER, labels, ((Counter) meter).count()));
            } else if (meter instanceof FunctionCounter) {
                samples.add(new Sample(withTotal(name), SampleKind.COUNTER, labels, ((FunctionCounter) meter).count()));
            } else if (meter instanceof TimeGauge) {
                samples.add(new Sample(name, SampleKind.GAUGE, labels, ((TimeGauge) meter).value(TimeUnit.SECONDS)));
            } else if (meter instanceof Gauge) {
                samples.add(new Sample(name, SampleKind.GAUGE, labels, ((Gauge) meter).value()));
            } else if (meter instanceof Timer) {
                HistogramSnapshot snapshot = ((Timer) meter).takeSnapshot();
                addDistribution(samples, name, labels, snapshot, true);
            } else if (meter instanceof DistributionSummary) {
                HistogramSnapshot snapshot = ((DistributionSummary) meter).takeSnapshot();
                addDistribution(samples, name, labels, snapshot, false);
            } else if (meter instanceof FunctionTimer) {
                FunctionTimer timer = (FunctionTimer) meter;
                samples.add(new Sample(name, SampleKind.DISTRIBUTION_COUNT, labels, timer.count()));
                samples.add(new Sample(name, SampleKind.DISTRIBUTION_SUM, labels, timer.totalTime(TimeUnit.SECONDS)));
            } else if (meter instanceof LongTaskTimer) {
                LongTaskTimer timer = (LongTaskTimer) meter;
                samples.add(new Sample(name + "_active", SampleKind.GAUGE, labels, timer.activeTasks()));
                samples.add(new Sample(name + "_duration_seconds", SampleKind.GAUGE, labels,
                        timer.duration(TimeUnit.SECONDS)));
            } else {
                addMeasurements(samples, name, labels, meter);
            }
        }
        return samples;
    }

    private static void addDistribution(
            List<Sample> samples, String name, Map<String, String> labels, HistogramSnapshot snapshot, boolean timer) {
        samples.add(new Sample(name, SampleKind.DISTRIBUTION_COUNT, labels, snapshot.count()));
        samples.add(new Sample(
                name, SampleKind.DISTRIBUTION_SUM, labels, timer ? snapshot.total(TimeUnit.SECONDS) : snapshot.total()));
        // Micrometer's max covers a sliding window of minutes, not one flush interval, so it can't describe the
        // datapoint's observations. It stays a gauge of its own.
        samples.add(new Sample(
                name + "_max", SampleKind.GAUGE, labels, timer ? snapshot.max(TimeUnit.SECONDS) : snapshot.max()));
        CountAtBucket[] buckets = snapshot.histogramCounts();
        if (buckets == null) {
            return;
        }
        // Micrometer's bucket counts are cumulative, matching Prometheus `le` semantics. Without a +Inf bucket the
        // exporter takes the observations above the last bound from the count.
        for (CountAtBucket bucket : buckets) {
            double bound = timer ? bucket.bucket(TimeUnit.SECONDS) : bucket.bucket();
            samples.add(new Sample(
                    name, SampleKind.DISTRIBUTION_BUCKET, with(labels, "le", formatBound(bound)), bucket.count()));
        }
    }

    /** Fallback for custom meters: one series per measurement statistic. */
    private static void addMeasurements(List<Sample> samples, String name, Map<String, String> labels, Meter meter) {
        for (Measurement measurement : meter.measure()) {
            switch (measurement.getStatistic()) {
                case COUNT:
                    samples.add(new Sample(name + "_count", SampleKind.COUNTER, labels, measurement.getValue()));
                    break;
                case TOTAL:
                case TOTAL_TIME:
                    samples.add(new Sample(name + "_sum", SampleKind.COUNTER, labels, measurement.getValue()));
                    break;
                case MAX:
                    samples.add(new Sample(name + "_max", SampleKind.GAUGE, labels, measurement.getValue()));
                    break;
                case VALUE:
                    samples.add(new Sample(name, SampleKind.GAUGE, labels, measurement.getValue()));
                    break;
                case ACTIVE_TASKS:
                    samples.add(new Sample(name + "_active", SampleKind.GAUGE, labels, measurement.getValue()));
                    break;
                case DURATION:
                    samples.add(new Sample(name + "_duration", SampleKind.GAUGE, labels, measurement.getValue()));
                    break;
                default:
                    samples.add(new Sample(name + "_" + measurement.getStatistic().name().toLowerCase(Locale.ROOT),
                            SampleKind.GAUGE, labels, measurement.getValue()));
            }
        }
    }

    private static String withTotal(String name) {
        return name.endsWith("_total") ? name : name + "_total";
    }

    /** {@code http.server.requests} becomes {@code http_server_requests}. */
    static String toMetricName(String name) {
        return sanitize(name, true);
    }

    static String toLabelKey(String key) {
        return sanitize(key, false);
    }

    private static String sanitize(String value, boolean allowColon) {
        StringBuilder sb = new StringBuilder(value.length() + 1);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_'
                    || (allowColon && c == ':');
            sb.append(valid ? c : '_');
        }
        if (sb.length() == 0 || Character.isDigit(sb.charAt(0))) {
            sb.insert(0, '_');
        }
        return sb.toString();
    }

    private static Map<String, String> with(Map<String, String> labels, String key, String value) {
        Map<String, String> copy = new LinkedHashMap<>(labels);
        copy.put(key, value);
        return copy;
    }

    private static String formatBound(double value) {
        return value == Double.POSITIVE_INFINITY ? "+Inf" : Double.toString(value);
    }
}
