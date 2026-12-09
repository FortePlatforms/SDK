package com.forteplatforms.sdk;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.forteplatforms.sdk.generated.ProjectMetricsServerApi;
import com.forteplatforms.sdk.generated.invoker.ApiException;
import com.forteplatforms.sdk.generated.model.CreateProjectMetricDataRequest;
import com.forteplatforms.sdk.generated.model.CreateProjectMetricDataResponse;
import com.forteplatforms.sdk.generated.model.MetricSeriesData;
import com.forteplatforms.sdk.generated.model.RejectedMetricSeries;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Records custom metrics and pushes them to Forte Metrics in the background.
 *
 * <pre>{@code
 * ForteClient forte = new ForteClient();
 * forte.meter().counter("orders_created_total").inc(1, Map.of("plan", "pro"));
 * }</pre>
 *
 * Without an API token or project id the meter ignores everything it records. No background thread starts until an
 * instrument records, and errors while pushing are logged, never thrown into the application.
 */
public final class ForteMeter implements AutoCloseable {
    static final Logger LOG = Logger.getLogger("com.forteplatforms.sdk.metrics");

    private static final Duration DEFAULT_FLUSH_INTERVAL = Duration.ofSeconds(15);
    private static final Duration MIN_FLUSH_INTERVAL = Duration.ofSeconds(5);
    private static final Duration MAX_FLUSH_INTERVAL = Duration.ofSeconds(60);
    // The first recording after an idle stretch is pushed soon, so hosts that slow idle CPU don't hold it back.
    // Steady traffic is left to the interval timer.
    private static final long EARLY_FLUSH_DELAY_MS = 1_500;
    // Never push more often than this, so a busy app doesn't burn through the project's write limit.
    private static final long MIN_FLUSH_SPACING_MS = 5_000;
    private static final long SHUTDOWN_FLUSH_BUDGET_MS = 5_000;
    private static final int MAX_SERIES_PER_REQUEST = 2_000;
    // The body limit is 1 MiB; leave room for the envelope and estimate error.
    private static final int MAX_REQUEST_BYTES = 900_000;
    private static final int SERIES_OVERHEAD_BYTES = 128;
    // Extra room for a histogram datapoint: its sum, count, min and max, then one value and one count per bucket.
    private static final int DISTRIBUTION_OVERHEAD_BYTES = 160;
    private static final int DISTRIBUTION_ENTRY_BYTES = 48;
    // The server rejects datapoints older than an hour; give up on a batch a few minutes before that.
    private static final long MAX_PENDING_AGE_MS = Duration.ofMinutes(55).toMillis();
    private static final int MAX_WARNING_KEYS = 1_000;
    private static final String ACCESS_REQUIRED = "FORTE_METRICS_ACCESS_REQUIRED";
    private static final ObjectMapper ERROR_READER = new ObjectMapper();

    private enum Outcome {
        ACCEPTED,
        DROPPED,
        RETRY,
        DISABLED
    }

    private static final class PendingBatch {
        final long createdAtMillis;
        // Sent as the Idempotency-Key header on every attempt, so the server applies the batch once.
        final String idempotencyKey = UUID.randomUUID().toString();
        // Never changed after creation: a retry under the same key must send the same body.
        final CreateProjectMetricDataRequest request;

        PendingBatch(long createdAtMillis, List<MetricSeriesData> series) {
            this.createdAtMillis = createdAtMillis;
            this.request = new CreateProjectMetricDataRequest().series(series);
        }
    }

    /** Guards every instrument's accumulators, so a batch snapshots all of them at one instant. */
    final Object lock = new Object();

    final String serviceId;
    private final ProjectMetricsServerApi api;
    private final String projectId;
    private final long flushIntervalMs;
    // Why the meter ignores recordings from the start; null when it is active.
    private final String inactiveReason;
    private final Map<String, MeterInstrument> instruments = new ConcurrentHashMap<>();
    private final ReentrantLock flushLock = new ReentrantLock();
    // Guarded by flushLock. Non-empty only while the server is unreachable: resent before a new batch is built.
    private final List<PendingBatch> pending = new ArrayList<>();
    private final Set<String> warnings = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean inactiveLogged = new AtomicBoolean();
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean recordedSinceFlush = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    // Bumped by every flush, so an early flush scheduled before it knows it is no longer needed.
    private final AtomicLong flushCount = new AtomicLong();
    private volatile boolean disabled;
    private volatile long lastFlushStartNanos;
    // Start of the last flush that carried recordings; the idle stretch is measured from it.
    private volatile long lastRecordedFlushNanos;
    private volatile ScheduledExecutorService scheduler;
    private Thread shutdownHook;

    ForteMeter(
            ProjectMetricsServerApi api,
            boolean hasToken,
            String projectId,
            String serviceId,
            Duration flushInterval,
            Boolean enabled) {
        this.api = api;
        this.projectId = firstNonBlank(projectId, System.getenv("FORTE_PROJECT_ID"));
        this.serviceId = firstNonBlank(serviceId, System.getenv("FORTE_SERVICE_ID"));
        this.flushIntervalMs = clampFlushInterval(flushInterval).toMillis();
        this.lastFlushStartNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(MIN_FLUSH_SPACING_MS);
        this.lastRecordedFlushNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(flushIntervalMs);
        boolean disabledByConfig = enabled != null ? !enabled : isTruthy(System.getenv("FORTE_METRICS_DISABLED"));
        if (disabledByConfig) {
            this.inactiveReason = "Forte metrics are disabled by configuration; recorded metrics are ignored.";
        } else if (!hasToken || this.projectId == null) {
            this.inactiveReason = "Forte metrics are off: no Forte API token or project id, so recorded metrics are"
                    + " ignored. On Forte, FORTE_API_TOKEN and FORTE_PROJECT_ID are set automatically.";
        } else {
            this.inactiveReason = null;
        }
    }

    /** Returns the counter named {@code name}, creating it on first use. */
    public ForteCounter counter(String name) {
        return getOrCreateInstrument(name, ForteCounter.class, () -> new ForteCounter(this, name));
    }

    /** Returns the gauge named {@code name}, creating it on first use. */
    public ForteGauge gauge(String name) {
        return getOrCreateInstrument(name, ForteGauge.class, () -> new ForteGauge(this, name));
    }

    /**
     * Returns the histogram named {@code name}, creating it on first use with the default buckets
     * {@code 5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000}, which suit milliseconds.
     */
    public ForteHistogram histogram(String name) {
        return histogram(name, (double[]) null);
    }

    /**
     * Returns the histogram named {@code name}, creating it on first use with these bucket upper bounds (at most 99).
     */
    public ForteHistogram histogram(String name, double... buckets) {
        double[] bounds = ForteHistogram.normalizeBuckets(buckets == null ? ForteHistogram.DEFAULT_BUCKETS : buckets);
        ForteHistogram histogram =
                getOrCreateInstrument(name, ForteHistogram.class, () -> new ForteHistogram(this, name, bounds));
        if (buckets != null && !Arrays.equals(histogram.bounds, bounds)) {
            throw new IllegalArgumentException("Histogram '" + name + "' already exists with buckets "
                    + Arrays.toString(histogram.bounds) + ".");
        }
        return histogram;
    }

    /** False when the meter ignores recordings: not configured, turned off by the server, or closed. */
    public boolean isEnabled() {
        return isRecording();
    }

    /** Pushes everything recorded so far on the calling thread, waiting for any push already in progress. */
    public void flush() {
        if (isRecording()) {
            flushNow();
        }
    }

    /** Stops the background thread and pushes a final batch, waiting at most 5 seconds. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService stopped;
        Thread hook;
        synchronized (this) {
            stopped = scheduler;
            hook = shutdownHook;
        }
        if (stopped == null) {
            return; // Nothing was ever recorded.
        }
        stopped.shutdownNow();
        if (hook != null && Thread.currentThread() != hook) {
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // The JVM is already shutting down.
            }
        }
        Thread finalFlush = new Thread(this::flushNow, "forte-meter-final-flush");
        finalFlush.setDaemon(true);
        finalFlush.start();
        try {
            finalFlush.join(SHUTDOWN_FLUSH_BUDGET_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Same as {@link #close()}. */
    public void shutdown() {
        close();
    }

    boolean isRecording() {
        return inactiveReason == null && !disabled && !closed.get();
    }

    Map<String, String> resolveDimensions(Map<String, String> dimensions) {
        return MeterDimensions.resolveDimensions(dimensions, serviceId, serviceId == null ? 0 : 1);
    }

    /** Starts the background thread on the first recording, and schedules an early push after an idle stretch. */
    void onRecorded() {
        if (started.compareAndSet(false, true)) {
            startScheduler();
        }
        if (recordedSinceFlush.compareAndSet(false, true)) {
            long idleMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastRecordedFlushNanos);
            if (idleMs >= flushIntervalMs) {
                scheduleEarlyFlush(
                        flushCount.get(),
                        Math.max(EARLY_FLUSH_DELAY_MS, MIN_FLUSH_SPACING_MS - millisSinceLastFlushStart()));
            }
        }
    }

    private <T extends MeterInstrument> T getOrCreateInstrument(String name, Class<T> type, Supplier<T> factory) {
        if (inactiveReason != null && inactiveLogged.compareAndSet(false, true)) {
            LOG.info(inactiveReason);
        }
        MeterInstrument instrument = name == null ? null : instruments.get(name);
        if (instrument == null) {
            MeterDimensions.validateMetricName(name);
            instrument = instruments.computeIfAbsent(name, n -> factory.get());
        }
        if (!type.isInstance(instrument)) {
            throw new IllegalArgumentException("Metric '" + name + "' already exists as a "
                    + instrument.getClass().getSimpleName() + ", not a " + type.getSimpleName() + ".");
        }
        return type.cast(instrument);
    }

    private synchronized void startScheduler() {
        if (closed.get() || disabled) {
            return;
        }
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "forte-meter");
            thread.setDaemon(true);
            return thread;
        });
        // Fixed delay: a slow push postpones the next one instead of stacking pushes up.
        executor.scheduleWithFixedDelay(this::flushNow, flushIntervalMs, flushIntervalMs, TimeUnit.MILLISECONDS);
        scheduler = executor;
        shutdownHook = new Thread(this::close, "forte-meter-shutdown");
        try {
            Runtime.getRuntime().addShutdownHook(shutdownHook);
        } catch (IllegalStateException e) {
            shutdownHook = null; // The JVM is already shutting down.
        }
    }

    private void scheduleEarlyFlush(long scheduledAtFlush, long delayMs) {
        ScheduledExecutorService executor = scheduler;
        if (executor == null) {
            return;
        }
        try {
            executor.schedule(() -> runEarlyFlush(scheduledAtFlush), delayMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            // Closed or turned off.
        }
    }

    private void runEarlyFlush(long scheduledAtFlush) {
        if (flushCount.get() != scheduledAtFlush) {
            return; // Another flush already sent it.
        }
        long waitMs = MIN_FLUSH_SPACING_MS - millisSinceLastFlushStart();
        if (waitMs > 0) {
            scheduleEarlyFlush(scheduledAtFlush, waitMs);
            return;
        }
        flushNow();
    }

    private long millisSinceLastFlushStart() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - lastFlushStartNanos);
    }

    /** Resends any pending batch, then builds and sends a new one. Never throws. */
    private void flushNow() {
        flushLock.lock();
        try {
            if (inactiveReason != null || disabled) {
                return;
            }
            flushCount.incrementAndGet();
            lastFlushStartNanos = System.nanoTime();
            if (recordedSinceFlush.getAndSet(false)) {
                lastRecordedFlushNanos = lastFlushStartNanos;
            }
            long now = System.currentTimeMillis();
            // Building a new batch while one is unsettled could double count; retry it first, or wait for the next
            // flush if the server is still unreachable. New recordings keep going into the live accumulators.
            if (!sendPending(now)) {
                return;
            }
            pending.addAll(buildBatches(now));
            sendPending(now);
        } catch (RuntimeException | LinkageError e) {
            warnOnce("flush:" + e.getClass().getName(), "Forte metrics: push failed: " + e);
        } finally {
            flushLock.unlock();
        }
    }

    /** Returns true when no batch is left pending. */
    private boolean sendPending(long now) {
        while (!pending.isEmpty()) {
            PendingBatch batch = pending.get(0);
            if (now - batch.createdAtMillis > MAX_PENDING_AGE_MS) {
                LOG.warning("Forte metrics: dropping a batch that could not be delivered for 55 minutes ("
                        + batch.request.getSeries().size() + " series).");
                pending.remove(0);
                continue;
            }
            Outcome outcome = send(batch);
            if (outcome == Outcome.RETRY) {
                return false;
            }
            if (outcome == Outcome.DISABLED) {
                pending.clear();
                return false;
            }
            pending.remove(0);
        }
        return true;
    }

    private List<PendingBatch> buildBatches(long now) {
        OffsetDateTime timestamp = Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC);
        List<MetricSeriesData> series = new ArrayList<>();
        synchronized (lock) {
            for (MeterInstrument instrument : instruments.values()) {
                instrument.collect(timestamp, now, series);
            }
        }
        List<PendingBatch> batches = new ArrayList<>();
        List<MetricSeriesData> current = new ArrayList<>();
        int currentBytes = 0;
        for (MetricSeriesData item : series) {
            int bytes = SERIES_OVERHEAD_BYTES + MeterDimensions.estimateJsonBytes(item.getMetricName());
            List<Double> distribution = item.getDatapoints().get(0).getValues();
            if (distribution != null) {
                bytes += DISTRIBUTION_OVERHEAD_BYTES + distribution.size() * DISTRIBUTION_ENTRY_BYTES;
            }
            for (Map.Entry<String, String> dimension : item.getDimensions().entrySet()) {
                bytes += MeterDimensions.estimateJsonBytes(dimension.getKey())
                        + MeterDimensions.estimateJsonBytes(dimension.getValue())
                        + 2;
            }
            if (!current.isEmpty()
                    && (current.size() >= MAX_SERIES_PER_REQUEST || currentBytes + bytes > MAX_REQUEST_BYTES)) {
                batches.add(new PendingBatch(now, current));
                current = new ArrayList<>();
                currentBytes = 0;
            }
            current.add(item);
            currentBytes += bytes;
        }
        if (!current.isEmpty()) {
            batches.add(new PendingBatch(now, current));
        }
        return batches;
    }

    private Outcome send(PendingBatch batch) {
        CreateProjectMetricDataResponse response;
        try {
            // Passing the key stops the generated client from attaching a new one per call, so every attempt of
            // this batch, here or on a later flush, is the same request to the server.
            response = api.createProjectMetricData(
                    projectId, batch.request, Map.of("Idempotency-Key", batch.idempotencyKey));
        } catch (ApiException e) {
            int status = e.getCode();
            // Only the JSON mapper throws this, and it reads the body only after a 2xx: the server took the batch but
            // answered with something this SDK version can't read, such as a newer rejection reason. A resend would
            // replay the same answer, so it is not a network failure to retry.
            if (status == 0 && e.getCause() instanceof JsonProcessingException) {
                warnOnce("unreadable-response", "Forte metrics: the response to a push could not be read ("
                        + causeName(e) + "), so any rejected series are not reported. The batch is not sent again.");
                return Outcome.ACCEPTED;
            }
            // 409: the server is still working on an earlier attempt of this batch.
            if (status == 0 || status == 409 || status == 429 || status >= 500) {
                String cause = status == 0 ? String.valueOf(e.getCause()) : "HTTP " + status;
                logRetry(status == 0 ? "io:" + causeName(e) : "http:" + status,
                        "Forte metrics: push failed (" + cause + "), will retry.");
                return Outcome.RETRY;
            }
            String errorCode = readErrorCode(e.getResponseBody());
            if (status == 400 && ACCESS_REQUIRED.equals(errorCode)) {
                disable();
                return Outcome.DISABLED;
            }
            warnOnce("drop:" + status + ":" + errorCode, "Forte metrics: push rejected with HTTP " + status
                    + (errorCode == null ? "" : " (" + errorCode + ")") + "; dropping the batch.");
            return Outcome.DROPPED;
        }
        if (response != null && response.getRejectedSeries() != null) {
            List<RejectedMetricSeries> listed = response.getRejectedSeries();
            for (RejectedMetricSeries rejected : listed) {
                warnOnce("rejected:" + rejected.getMetricName() + ":" + rejected.getReason(),
                        "Forte metrics: a series of '" + rejected.getMetricName() + "' was rejected ("
                                + rejected.getReason() + "): " + rejected.getMessage());
            }
            // The response lists only the first rejections.
            Integer total = response.getRejectedSeriesCount();
            if (total != null && total > listed.size()) {
                warnOnce("rejected-total", "Forte metrics: " + total + " series were rejected in one push; only the"
                        + " first " + listed.size() + " are reported.");
            }
        }
        return Outcome.ACCEPTED;
    }

    private void disable() {
        disabled = true;
        LOG.warning("Forte metrics: this account does not have Forte Metrics access yet. Request access in the Forte"
                + " console. Custom metrics are off until the process restarts.");
        synchronized (this) {
            if (scheduler != null) {
                scheduler.shutdown();
            }
        }
    }

    private static String causeName(ApiException e) {
        return e.getCause() == null ? "unknown" : e.getCause().getClass().getName();
    }

    private static String readErrorCode(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        try {
            return ERROR_READER.readTree(body).path("errorCode").textValue();
        } catch (Exception ignored) {
            return null; // Non-JSON bodies (proxies, load balancers) carry no error code.
        }
    }

    /** Transient failures repeat on every flush during an outage: warn once per cause, then log at FINE. */
    private void logRetry(String key, String message) {
        if (!warnOnce("retry:" + key, message)) {
            LOG.fine(message);
        }
    }

    boolean warnOnce(String key, String message) {
        if (warnings.size() < MAX_WARNING_KEYS && warnings.add(key)) {
            LOG.warning(message);
            return true;
        }
        return false;
    }

    private static Duration clampFlushInterval(Duration interval) {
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
        if (preferred != null && !preferred.isBlank()) {
            return preferred.trim();
        }
        return fallback != null && !fallback.isBlank() ? fallback.trim() : null;
    }
}
