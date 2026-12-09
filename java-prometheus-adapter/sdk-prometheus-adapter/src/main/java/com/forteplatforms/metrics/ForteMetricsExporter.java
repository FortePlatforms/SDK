package com.forteplatforms.metrics;

import io.prometheus.metrics.model.registry.PrometheusRegistry;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Pushes metrics to Forte Metrics on a fixed interval, after traffic goes quiet, and once more at shutdown.
 *
 * <pre>{@code
 * ForteMetricsExporter exporter = ForteMetricsExporter.builder()
 *         .registry(PrometheusRegistry.defaultRegistry)
 *         .start();
 * }</pre>
 *
 * Inside a Forte service no other configuration is needed. Elsewhere, without a token and project id, {@code start()}
 * logs one line and returns an exporter that does nothing. No method throws into the application.
 */
public final class ForteMetricsExporter implements AutoCloseable {
    private static final Logger LOG = PushEngine.LOG;
    private static final String DEFAULT_API_URL = "https://api.forteplatforms.com";
    private static final Duration DEFAULT_FLUSH_INTERVAL = Duration.ofSeconds(15);
    private static final Duration MIN_FLUSH_INTERVAL = Duration.ofSeconds(5);
    private static final Duration MAX_FLUSH_INTERVAL = Duration.ofSeconds(60);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final long IDLE_FLUSH_DELAY_MS = 1_500;
    private static final long SHUTDOWN_FLUSH_BUDGET_MS = 5_000;

    private static final ForteMetricsExporter NOOP = new ForteMetricsExporter(null, null);

    private final PushEngine engine;
    private final ScheduledExecutorService scheduler;
    private final Thread shutdownHook;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean idleCheckScheduled = new AtomicBoolean();
    private volatile long lastRequestNanos;
    private volatile long lastFlushStartNanos;

    private ForteMetricsExporter(PushEngine engine, Duration flushInterval) {
        this.engine = engine;
        if (engine == null) {
            this.scheduler = null;
            this.shutdownHook = null;
            return;
        }
        this.scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "forte-metrics-exporter");
            thread.setDaemon(true);
            return thread;
        });
        long intervalMs = flushInterval.toMillis();
        // Fixed delay: a slow push postpones the next one instead of stacking flushes up.
        scheduler.scheduleWithFixedDelay(() -> flushNow(REQUEST_TIMEOUT), intervalMs, intervalMs, TimeUnit.MILLISECONDS);
        this.shutdownHook = new Thread(this::close, "forte-metrics-shutdown");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
    }

    public static Builder builder() {
        return new Builder();
    }

    /** False when the exporter started as a no-op or was turned off by the server. */
    public boolean isEnabled() {
        return engine != null && !engine.isDisabled() && !closed.get();
    }

    /** Pushes now on the calling thread, waiting for any flush already in progress. */
    public void flush() {
        if (engine != null && !closed.get()) {
            flushNow(REQUEST_TIMEOUT);
        }
    }

    /**
     * Call when a request finishes. About 1.5 seconds after the last call the exporter pushes, so increments go out
     * before the platform throttles an idle instance. Cheap enough to call on every request.
     */
    public void notifyRequestCompleted() {
        if (engine == null || closed.get()) {
            return;
        }
        lastRequestNanos = System.nanoTime();
        if (idleCheckScheduled.compareAndSet(false, true)) {
            scheduleIdleCheck(IDLE_FLUSH_DELAY_MS);
        }
    }

    /** Stops the schedule and pushes a final batch, waiting at most 5 seconds. */
    @Override
    public void close() {
        if (engine == null || !closed.compareAndSet(false, true)) {
            return;
        }
        scheduler.shutdownNow();
        if (Thread.currentThread() != shutdownHook) {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {
                // The JVM is already shutting down.
            }
        }
        Thread finalFlush = new Thread(
                () -> flushNow(Duration.ofMillis(SHUTDOWN_FLUSH_BUDGET_MS - 500)), "forte-metrics-final-flush");
        finalFlush.setDaemon(true);
        finalFlush.start();
        try {
            finalFlush.join(SHUTDOWN_FLUSH_BUDGET_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void flushNow(Duration requestTimeout) {
        lastFlushStartNanos = System.nanoTime();
        engine.flush(requestTimeout);
    }

    private void scheduleIdleCheck(long delayMs) {
        try {
            scheduler.schedule(this::runIdleCheck, delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            idleCheckScheduled.set(false);
        }
    }

    private void runIdleCheck() {
        long sinceLastRequestMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastRequestNanos);
        if (sinceLastRequestMs < IDLE_FLUSH_DELAY_MS) {
            scheduleIdleCheck(IDLE_FLUSH_DELAY_MS - sinceLastRequestMs);
            return;
        }
        idleCheckScheduled.set(false);
        // The interval flush may already have covered the last request.
        if (lastFlushStartNanos - lastRequestNanos < 0) {
            flushNow(REQUEST_TIMEOUT);
        }
    }

    static ForteMetricsExporter create(ExporterBuilder<?> settings, MetricsSource source) {
        try {
            boolean disabledByEnv = settings.enabled == null && isTruthy(System.getenv("FORTE_METRICS_DISABLED"));
            if (Boolean.FALSE.equals(settings.enabled) || disabledByEnv) {
                LOG.info("Forte metrics export is disabled by configuration.");
                return NOOP;
            }
            String token = firstNonBlank(settings.apiToken, System.getenv("FORTE_API_TOKEN"));
            String projectId = firstNonBlank(settings.projectId, System.getenv("FORTE_PROJECT_ID"));
            if (token == null || projectId == null) {
                LOG.info("Forte metrics export is off: no Forte API token or project id. On Forte, FORTE_API_TOKEN "
                        + "and FORTE_PROJECT_ID are set automatically.");
                return NOOP;
            }
            if (source == null) {
                LOG.warning("Forte metrics export is off: no metrics source. Set a registry or a scrape URL.");
                return NOOP;
            }
            String apiUrl = Objects.requireNonNullElse(
                    firstNonBlank(settings.apiUrl, System.getenv("FORTE_API_URL")), DEFAULT_API_URL);
            String serviceId = firstNonBlank(settings.serviceId, System.getenv("FORTE_SERVICE_ID"));
            Duration interval = clampInterval(settings.flushInterval);
            PushEngine engine = new PushEngine(source, apiUrl, token, projectId, serviceId);
            LOG.info("Forte metrics export started: pushing every " + interval.getSeconds() + "s to " + apiUrl + ".");
            return new ForteMetricsExporter(engine, interval);
        } catch (RuntimeException | LinkageError e) {
            LOG.log(Level.WARNING, "Forte metrics export failed to start; continuing without it.", e);
            return NOOP;
        }
    }

    private static Duration clampInterval(Duration interval) {
        if (interval == null) {
            return DEFAULT_FLUSH_INTERVAL;
        }
        if (interval.compareTo(MIN_FLUSH_INTERVAL) < 0) {
            return MIN_FLUSH_INTERVAL;
        }
        return interval.compareTo(MAX_FLUSH_INTERVAL) > 0 ? MAX_FLUSH_INTERVAL : interval;
    }

    private static boolean isTruthy(String value) {
        return value != null && ("1".equals(value.trim()) || "true".equalsIgnoreCase(value.trim()));
    }

    private static String firstNonBlank(String preferred, String fallback) {
        if (preferred != null && !preferred.trim().isEmpty()) {
            return preferred.trim();
        }
        return fallback != null && !fallback.trim().isEmpty() ? fallback.trim() : null;
    }

    /** Configures where metrics come from; see {@link ExporterBuilder} for connection settings. */
    public static final class Builder extends ExporterBuilder<Builder> {
        private MetricsSource source;

        private Builder() {}

        /** Reads a Prometheus Java client 1.x registry in-process on every flush. */
        public Builder registry(PrometheusRegistry registry) {
            this.source = registry == null ? null : new PrometheusRegistrySource(registry);
            return this;
        }

        /**
         * Fetches a Prometheus text-format endpoint on every flush, such as {@code http://localhost:9464/metrics}.
         * Use this when a framework owns the registry and only exposes the endpoint.
         */
        public Builder scrapeUrl(String url) {
            this.source = url == null ? null : new ScrapeSource(url);
            return this;
        }

        /** Pushes samples from a custom source. */
        public Builder source(MetricsSource source) {
            this.source = source;
            return this;
        }

        /**
         * Starts pushing. Without a source, reads {@code PrometheusRegistry.defaultRegistry} when the Prometheus
         * client is on the classpath.
         */
        public ForteMetricsExporter start() {
            MetricsSource resolved = source;
            if (resolved == null) {
                try {
                    Class.forName("io.prometheus.metrics.model.registry.PrometheusRegistry");
                    resolved = new PrometheusRegistrySource(PrometheusRegistry.defaultRegistry);
                } catch (ClassNotFoundException | LinkageError ignored) {
                    // Reported by create() as a missing source.
                }
            }
            return start(resolved);
        }
    }
}
