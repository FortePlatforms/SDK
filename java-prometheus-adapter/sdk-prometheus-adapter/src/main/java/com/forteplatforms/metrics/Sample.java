package com.forteplatforms.metrics;

import java.util.Collections;
import java.util.Map;

/**
 * One reading from a {@link MetricsSource}. Every kind except {@link SampleKind#GAUGE} is a cumulative total; the
 * exporter turns those into increments.
 */
public final class Sample {
    private final String name;
    private final SampleKind kind;
    private final Map<String, String> labels;
    private final double value;

    public Sample(String name, SampleKind kind, Map<String, String> labels, double value) {
        this.name = name;
        this.kind = kind == null ? SampleKind.GAUGE : kind;
        this.labels = labels == null ? Collections.emptyMap() : labels;
        this.value = value;
    }

    public String getName() {
        return name;
    }

    public SampleKind getKind() {
        return kind;
    }

    public Map<String, String> getLabels() {
        return labels;
    }

    public double getValue() {
        return value;
    }

    @Override
    public String toString() {
        return name + labels + " " + kind + " " + value;
    }
}
