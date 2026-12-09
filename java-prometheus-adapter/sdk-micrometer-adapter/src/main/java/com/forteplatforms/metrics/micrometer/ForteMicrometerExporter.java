package com.forteplatforms.metrics.micrometer;

import com.forteplatforms.metrics.ExporterBuilder;
import com.forteplatforms.metrics.ForteMetricsExporter;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * Pushes the meters of a Micrometer {@link MeterRegistry} to Forte Metrics.
 *
 * <pre>{@code
 * ForteMetricsExporter exporter = ForteMicrometerExporter.builder()
 *         .meterRegistry(meterRegistry)
 *         .start();
 * }</pre>
 */
public final class ForteMicrometerExporter {
    private ForteMicrometerExporter() {}

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder extends ExporterBuilder<Builder> {
        private MeterRegistry meterRegistry;

        private Builder() {}

        /** The registry to read on every flush, such as Spring Boot's auto-configured {@code MeterRegistry}. */
        public Builder meterRegistry(MeterRegistry meterRegistry) {
            this.meterRegistry = meterRegistry;
            return this;
        }

        /** Starts pushing. Never throws; returns a no-op exporter when disabled or misconfigured. */
        public ForteMetricsExporter start() {
            return start(meterRegistry == null ? null : new MicrometerSource(meterRegistry));
        }
    }
}
