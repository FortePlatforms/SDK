package com.forteplatforms.metrics;

import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.ClassicHistogramBuckets;
import io.prometheus.metrics.model.snapshots.CounterSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import io.prometheus.metrics.model.snapshots.HistogramSnapshot;
import io.prometheus.metrics.model.snapshots.InfoSnapshot;
import io.prometheus.metrics.model.snapshots.Labels;
import io.prometheus.metrics.model.snapshots.MetricSnapshot;
import io.prometheus.metrics.model.snapshots.Quantile;
import io.prometheus.metrics.model.snapshots.StateSetSnapshot;
import io.prometheus.metrics.model.snapshots.SummarySnapshot;
import io.prometheus.metrics.model.snapshots.UnknownSnapshot;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Reads a Prometheus Java client 1.x registry, naming series the way its text exposition format does. */
final class PrometheusRegistrySource implements MetricsSource {
    private final PrometheusRegistry registry;

    PrometheusRegistrySource(PrometheusRegistry registry) {
        this.registry = registry;
    }

    @Override
    public List<Sample> collect() {
        List<Sample> samples = new ArrayList<>();
        for (MetricSnapshot snapshot : registry.scrape()) {
            String name = snapshot.getMetadata().getPrometheusName();
            if (snapshot instanceof CounterSnapshot) {
                // The model stores counter names without the _total suffix that exposition adds.
                for (CounterSnapshot.CounterDataPointSnapshot point : ((CounterSnapshot) snapshot).getDataPoints()) {
                    samples.add(new Sample(name + "_total", SampleKind.COUNTER, labels(point.getLabels()), point.getValue()));
                }
            } else if (snapshot instanceof GaugeSnapshot) {
                for (GaugeSnapshot.GaugeDataPointSnapshot point : ((GaugeSnapshot) snapshot).getDataPoints()) {
                    samples.add(new Sample(name, SampleKind.GAUGE, labels(point.getLabels()), point.getValue()));
                }
            } else if (snapshot instanceof HistogramSnapshot) {
                addHistogram(samples, name, (HistogramSnapshot) snapshot);
            } else if (snapshot instanceof SummarySnapshot) {
                for (SummarySnapshot.SummaryDataPointSnapshot point : ((SummarySnapshot) snapshot).getDataPoints()) {
                    Map<String, String> labels = labels(point.getLabels());
                    // Quantiles are precomputed by the client and can't be combined with the sum and count, so they
                    // get a series of their own.
                    for (Quantile quantile : point.getQuantiles()) {
                        samples.add(new Sample(name + "_quantile", SampleKind.GAUGE,
                                with(labels, "quantile", formatDouble(quantile.getQuantile())), quantile.getValue()));
                    }
                    if (point.hasCount()) {
                        samples.add(new Sample(name, SampleKind.DISTRIBUTION_COUNT, labels, point.getCount()));
                    }
                    if (point.hasSum()) {
                        samples.add(new Sample(name, SampleKind.DISTRIBUTION_SUM, labels, point.getSum()));
                    }
                }
            } else if (snapshot instanceof InfoSnapshot) {
                for (InfoSnapshot.InfoDataPointSnapshot point : ((InfoSnapshot) snapshot).getDataPoints()) {
                    samples.add(new Sample(name + "_info", SampleKind.GAUGE, labels(point.getLabels()), 1));
                }
            } else if (snapshot instanceof StateSetSnapshot) {
                for (StateSetSnapshot.StateSetDataPointSnapshot point : ((StateSetSnapshot) snapshot).getDataPoints()) {
                    Map<String, String> labels = labels(point.getLabels());
                    for (int i = 0; i < point.size(); i++) {
                        samples.add(new Sample(name, SampleKind.GAUGE, with(labels, name, point.getName(i)),
                                point.isTrue(i) ? 1 : 0));
                    }
                }
            } else if (snapshot instanceof UnknownSnapshot) {
                for (UnknownSnapshot.UnknownDataPointSnapshot point : ((UnknownSnapshot) snapshot).getDataPoints()) {
                    samples.add(new Sample(name, SampleKind.GAUGE, labels(point.getLabels()), point.getValue()));
                }
            }
        }
        return samples;
    }

    private static void addHistogram(List<Sample> samples, String name, HistogramSnapshot snapshot) {
        boolean gaugeHistogram = snapshot.isGaugeHistogram();
        for (HistogramSnapshot.HistogramDataPointSnapshot point : snapshot.getDataPoints()) {
            Map<String, String> labels = labels(point.getLabels());
            if (point.hasClassicHistogramData()) {
                // The model stores per-bucket counts; Prometheus `le` buckets are cumulative.
                ClassicHistogramBuckets buckets = point.getClassicBuckets();
                long cumulative = 0;
                for (int i = 0; i < buckets.size(); i++) {
                    cumulative += buckets.getCount(i);
                    Map<String, String> bucketLabels = with(labels, "le", formatDouble(buckets.getUpperBound(i)));
                    if (gaugeHistogram) {
                        samples.add(new Sample(name + "_bucket", SampleKind.GAUGE, bucketLabels, cumulative));
                    } else {
                        samples.add(new Sample(name, SampleKind.DISTRIBUTION_BUCKET, bucketLabels, cumulative));
                    }
                }
            }
            if (point.hasCount()) {
                samples.add(gaugeHistogram
                        ? new Sample(name + "_gcount", SampleKind.GAUGE, labels, point.getCount())
                        : new Sample(name, SampleKind.DISTRIBUTION_COUNT, labels, point.getCount()));
            }
            if (point.hasSum()) {
                samples.add(gaugeHistogram
                        ? new Sample(name + "_gsum", SampleKind.GAUGE, labels, point.getSum())
                        : new Sample(name, SampleKind.DISTRIBUTION_SUM, labels, point.getSum()));
            }
        }
    }

    private static Map<String, String> labels(Labels labels) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < labels.size(); i++) {
            map.put(labels.getPrometheusName(i), labels.getValue(i));
        }
        return map;
    }

    private static Map<String, String> with(Map<String, String> labels, String key, String value) {
        Map<String, String> copy = new LinkedHashMap<>(labels);
        copy.put(key, value);
        return copy;
    }

    /** Matches the Prometheus Java client's exposition format, so registry and scrape mode yield the same `le`. */
    private static String formatDouble(double value) {
        if (value == Double.POSITIVE_INFINITY) {
            return "+Inf";
        }
        if (value == Double.NEGATIVE_INFINITY) {
            return "-Inf";
        }
        return Double.toString(value);
    }
}
