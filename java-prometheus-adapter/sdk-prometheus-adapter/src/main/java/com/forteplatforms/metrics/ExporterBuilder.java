package com.forteplatforms.metrics;

import java.time.Duration;

/**
 * Settings shared by every Forte metrics exporter. Values set here override the {@code FORTE_*} environment
 * variables.
 */
public abstract class ExporterBuilder<B extends ExporterBuilder<B>> {
    String apiToken;
    String apiUrl;
    String projectId;
    String serviceId;
    Duration flushInterval;
    Boolean enabled;

    protected ExporterBuilder() {}

    /** Project API token. Defaults to {@code FORTE_API_TOKEN}. */
    public B apiToken(String apiToken) {
        this.apiToken = apiToken;
        return self();
    }

    /**
     * Overrides the API base URL, {@code https://api.forteplatforms.com}. You rarely need this. The optional
     * {@code FORTE_API_URL} environment variable does the same when this is not set.
     */
    public B apiUrl(String apiUrl) {
        this.apiUrl = apiUrl;
        return self();
    }

    /** Project that owns the metrics. Defaults to {@code FORTE_PROJECT_ID}. */
    public B projectId(String projectId) {
        this.projectId = projectId;
        return self();
    }

    /** Added as the {@code serviceId} dimension on every series. Defaults to {@code FORTE_SERVICE_ID}. */
    public B serviceId(String serviceId) {
        this.serviceId = serviceId;
        return self();
    }

    /** Time between pushes. Defaults to 15 seconds and is clamped to 5–60 seconds. */
    public B flushInterval(Duration flushInterval) {
        this.flushInterval = flushInterval;
        return self();
    }

    /**
     * {@code false} turns the exporter off. {@code true} ignores {@code FORTE_METRICS_DISABLED}; a token and
     * project id are still required. {@code null} (the default) reads {@code FORTE_METRICS_DISABLED}.
     */
    public B enabled(Boolean enabled) {
        this.enabled = enabled;
        return self();
    }

    @SuppressWarnings("unchecked")
    protected final B self() {
        return (B) this;
    }

    /**
     * Starts an exporter that pushes what {@code source} returns. Never throws: a misconfigured or disabled exporter
     * logs one line and returns a no-op instance.
     */
    protected final ForteMetricsExporter start(MetricsSource source) {
        return ForteMetricsExporter.create(this, source);
    }
}
