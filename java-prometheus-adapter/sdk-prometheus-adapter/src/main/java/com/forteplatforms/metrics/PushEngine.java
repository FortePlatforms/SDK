package com.forteplatforms.metrics;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

/** Collects, converts cumulative totals to increments, batches and pushes. All state is guarded by {@link #lock}. */
final class PushEngine {
    static final Logger LOG = Logger.getLogger("com.forteplatforms.metrics");

    private static final int MAX_SERIES_PER_BATCH = 2_000;
    // The server caps a decompressed body at 1 MB; leave headroom for the envelope and estimate error.
    private static final int MAX_BATCH_BYTES = 900_000;
    // The server rejects datapoints older than an hour; give up on a batch a few minutes before that.
    private static final long MAX_PENDING_AGE_MS = Duration.ofMinutes(55).toMillis();
    // Forget a baseline after this many collections without the series (~1 hour at 15s).
    private static final long BASELINE_EXPIRY_COLLECTIONS = 240;
    private static final int MAX_METRIC_NAME_LENGTH = 200;
    private static final int MAX_LABEL_KEY_LENGTH = 64;
    private static final int MAX_LABEL_VALUE_LENGTH = 256;
    private static final int MAX_WARNING_KEYS = 1_000;
    // The server accepts at most this many values/counts entries on one datapoint.
    private static final int MAX_DISTRIBUTION_ENTRIES = 100;
    // Appended to a series key to name the baseline of one histogram/summary component.
    private static final String SUM_COMPONENT = "\u0001sum";
    private static final String COUNT_COMPONENT = "\u0001count";
    private static final String BUCKET_COMPONENT = "\u0001le=";
    private static final String INFINITE_BUCKET_COMPONENT = BUCKET_COMPONENT + "+Inf";
    private static final Pattern METRIC_NAME = Pattern.compile("^[a-zA-Z_:][a-zA-Z0-9_:]*$");
    private static final Pattern LABEL_KEY = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final String ACCESS_REQUIRED = "FORTE_METRICS_ACCESS_REQUIRED";
    private static final DateTimeFormatter TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private enum Outcome {
        ACCEPTED,
        DROPPED,
        RETRY,
        DISABLED
    }

    private static final class Baseline {
        double value;
        long lastSeenCollection;

        Baseline(double value, long lastSeenCollection) {
            this.value = value;
            this.lastSeenCollection = lastSeenCollection;
        }
    }

    private static final class Batch {
        // Sent as the Idempotency-Key header on every attempt, so the server applies the batch once.
        final String idempotencyKey = UUID.randomUUID().toString();
        final long createdAtMillis;
        final long collection;
        final List<String> seriesJson = new ArrayList<>();
        // Cumulative value per counter series and per histogram/summary component; becomes the baseline once the
        // batch is settled.
        final Map<String, Double> cumulativeValues = new HashMap<>();
        int estimatedBytes;
        // Encoded once and resent byte for byte: the server rejects a different body under the same key.
        byte[] gzippedBody;

        Batch(long createdAtMillis, long collection) {
            this.createdAtMillis = createdAtMillis;
            this.collection = collection;
        }
    }

    /** The cumulative readings of one histogram, summary or timer series, gathered from its component samples. */
    private static final class Distribution {
        final String key;
        final String name;
        final TreeMap<String, String> dimensions;
        // Finite upper bound -> cumulative count.
        final TreeMap<Double, Double> buckets = new TreeMap<>();
        // Component key -> cumulative value; handed to the batch when the series is sent.
        final Map<String, Double> cumulativeValues = new HashMap<>();
        Double infiniteBucket;
        Double sum;
        Double count;
        boolean reset;

        Distribution(String key, String name, TreeMap<String, String> dimensions) {
            this.key = key;
            this.name = name;
            this.dimensions = dimensions;
        }
    }

    private final MetricsSource source;
    private final HttpClient http;
    private final URI endpoint;
    private final String authorization;
    private final String serviceId;
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Baseline> baselines = new HashMap<>();
    private final Deque<Batch> pending = new ArrayDeque<>();
    private final Set<String> warnings = ConcurrentHashMap.newKeySet();
    private volatile boolean disabled;
    private long collection;

    PushEngine(MetricsSource source, String apiUrl, String apiToken, String projectId, String serviceId) {
        this.source = source;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        String base = apiUrl.endsWith("/") ? apiUrl.substring(0, apiUrl.length() - 1) : apiUrl;
        this.endpoint = URI.create(base + "/api/v1/projects/"
                + URLEncoder.encode(projectId, StandardCharsets.UTF_8).replace("+", "%20") + "/metric-data");
        this.authorization = "Bearer " + apiToken;
        this.serviceId = serviceId;
    }

    boolean isDisabled() {
        return disabled;
    }

    /** Resends any pending batches, then collects and sends a new one. Never throws. */
    void flush(Duration requestTimeout) {
        lock.lock();
        try {
            if (disabled) {
                return;
            }
            long now = System.currentTimeMillis();
            // A pending batch holds increments the server has not settled. Building a new batch on top of it would
            // double count, so retry first and wait for the next flush if the server is still unreachable.
            if (!drainPending(now, requestTimeout)) {
                return;
            }
            List<Sample> samples;
            try {
                samples = source.collect();
            } catch (Exception e) {
                warnOnce("collect:" + e.getClass().getName(), "Forte metrics: reading metrics failed, skipping this flush: " + e);
                return;
            }
            pending.addAll(buildBatches(samples, now));
            drainPending(now, requestTimeout);
        } catch (RuntimeException | LinkageError e) {
            warnOnce("flush:" + e.getClass().getName(), "Forte metrics: flush failed: " + e);
        } finally {
            lock.unlock();
        }
    }

    /** Returns true when no batch is left pending. */
    private boolean drainPending(long now, Duration requestTimeout) {
        while (!pending.isEmpty()) {
            Batch batch = pending.peekFirst();
            if (now - batch.createdAtMillis > MAX_PENDING_AGE_MS) {
                LOG.warning("Forte metrics: dropping a batch that could not be delivered for 55 minutes ("
                        + batch.seriesJson.size() + " series).");
                pending.removeFirst();
                settle(batch);
                continue;
            }
            Outcome outcome = send(batch, requestTimeout);
            if (outcome == Outcome.RETRY) {
                return false;
            }
            if (outcome == Outcome.DISABLED) {
                pending.clear();
                return false;
            }
            pending.removeFirst();
            settle(batch);
        }
        return true;
    }

    /** Advances baselines to what the batch carried, whether the server accepted it or we gave up on it. */
    private void settle(Batch batch) {
        for (Map.Entry<String, Double> entry : batch.cumulativeValues.entrySet()) {
            Baseline baseline = baselines.get(entry.getKey());
            if (baseline == null) {
                baselines.put(entry.getKey(), new Baseline(entry.getValue(), batch.collection));
            } else {
                baseline.value = entry.getValue();
                baseline.lastSeenCollection = batch.collection;
            }
        }
    }

    private List<Batch> buildBatches(List<Sample> samples, long now) {
        collection++;
        baselines.values().removeIf(b -> collection - b.lastSeenCollection > BASELINE_EXPIRY_COLLECTIONS);
        BatchBuilder builder = new BatchBuilder(now);
        for (Sample sample : samples == null ? List.<Sample>of() : samples) {
            builder.addSample(sample);
        }
        return builder.finishBatches();
    }

    /** Returns the acknowledged total behind {@code key} (zero before the first one) and keeps it from expiring. */
    private double readBaseline(String key) {
        Baseline baseline = baselines.get(key);
        if (baseline == null) {
            return 0;
        }
        baseline.lastSeenCollection = collection;
        return baseline.value;
    }

    /** Turns the samples of one collection into batches. Reads baselines; only {@link #settle} moves them. */
    private final class BatchBuilder {
        private final long now;
        private final String timestamp;
        private final List<Batch> batches = new ArrayList<>();
        private final Set<String> seenSeries = new HashSet<>();
        private final Map<String, Distribution> distributions = new LinkedHashMap<>();
        private final StringBuilder json = new StringBuilder(256);
        private Batch current;

        BatchBuilder(long now) {
            this.now = now;
            this.timestamp = TIMESTAMP.format(Instant.ofEpochMilli(now));
            this.current = new Batch(now, collection);
        }

        void addSample(Sample sample) {
            if (sample == null || !isValidMetricName(sample.getName()) || !Double.isFinite(sample.getValue())) {
                return;
            }
            TreeMap<String, String> dimensions = sanitizeLabels(sample.getLabels());
            if (serviceId != null) {
                dimensions.put("serviceId", serviceId);
            }
            if (sample.getKind() == SampleKind.GAUGE || sample.getKind() == SampleKind.COUNTER) {
                addValueSeries(sample, dimensions);
            } else {
                addDistributionComponent(sample, dimensions);
            }
        }

        List<Batch> finishBatches() {
            // A histogram's samples are spread over the collection, so its series can only be built at the end.
            distributions.values().forEach(this::addDistributionSeries);
            if (!current.seriesJson.isEmpty()) {
                batches.add(current);
            }
            for (Batch batch : batches) {
                batch.gzippedBody = gzip(batch);
            }
            return batches;
        }

        private void addValueSeries(Sample sample, TreeMap<String, String> dimensions) {
            String key = seriesKey(sample.getName(), dimensions);
            if (!seenSeries.add(key)) {
                return;
            }
            boolean counter = sample.getKind() == SampleKind.COUNTER;
            double value = sample.getValue();
            if (counter && value < 0) {
                return;
            }
            double sendValue = value;
            if (counter) {
                double baseline = readBaseline(key);
                // A lower total means the source reset (restart, re-registered meter): count from zero.
                sendValue = value < baseline ? value : value - baseline;
                if (sendValue == 0) {
                    // An idle counter sends nothing, like the Forte SDK meter: a zero adds a stored datapoint and
                    // skews Average and Count. After a reset to zero the batch still lowers the baseline.
                    if (value < baseline) {
                        current.cumulativeValues.put(key, value);
                    }
                    return;
                }
            }
            startSeries(sample.getName(), dimensions);
            json.append(",\"value\":");
            Json.appendNumber(json, sendValue);
            Batch batch = finishSeries();
            if (counter) {
                batch.cumulativeValues.put(key, value);
            }
        }

        private void addDistributionComponent(Sample sample, TreeMap<String, String> dimensions) {
            SampleKind kind = sample.getKind();
            // `le` identifies the bucket, not the series: every bucket of a label set lands on one datapoint.
            String le = kind == SampleKind.DISTRIBUTION_BUCKET ? dimensions.remove("le") : null;
            String name = sample.getName();
            Distribution distribution = distributions.computeIfAbsent(
                    seriesKey(name, dimensions), key -> new Distribution(key, name, dimensions));
            double value = sample.getValue();
            // As with series, the first reading of a component wins. Only a sum may be negative.
            if (kind == SampleKind.DISTRIBUTION_SUM) {
                distribution.sum = distribution.sum == null ? Double.valueOf(value) : distribution.sum;
            } else if (kind == SampleKind.DISTRIBUTION_COUNT && value >= 0) {
                distribution.count = distribution.count == null ? Double.valueOf(value) : distribution.count;
            } else if (kind == SampleKind.DISTRIBUTION_BUCKET && value >= 0) {
                addBucket(distribution, parseUpperBound(le), value);
            }
        }

        private void addBucket(Distribution distribution, double upperBound, double cumulativeCount) {
            if (upperBound == Double.POSITIVE_INFINITY) {
                distribution.infiniteBucket = distribution.infiniteBucket == null
                        ? Double.valueOf(cumulativeCount)
                        : distribution.infiniteBucket;
            } else if (Double.isFinite(upperBound)) {
                distribution.buckets.putIfAbsent(upperBound, cumulativeCount);
            }
        }

        private void addDistributionSeries(Distribution distribution) {
            Double total = distribution.count != null ? distribution.count : distribution.infiniteBucket;
            // Without a count or a +Inf bucket there is no telling how many observations arrived.
            if (total == null || !seenSeries.add(distribution.key)) {
                return;
            }
            String totalComponent = distribution.count != null ? COUNT_COMPONENT : INFINITE_BUCKET_COMPONENT;
            // A lower total means the source reset: count every component from zero, not only the ones that went down.
            distribution.reset = total < readBaseline(distribution.key + totalComponent);
            Double countIncrement =
                    distribution.count == null ? null : readIncrement(distribution, COUNT_COMPONENT, distribution.count);
            Double infiniteIncrement = distribution.infiniteBucket == null
                    ? null
                    : readIncrement(distribution, INFINITE_BUCKET_COMPONENT, distribution.infiniteBucket);
            long count = Math.round(countIncrement != null ? countIncrement : infiniteIncrement);
            List<Double> values = new ArrayList<>();
            List<Long> counts = new ArrayList<>();
            double bucketTotalIncrement = infiniteIncrement != null ? infiniteIncrement : countIncrement;
            readBucketCounts(distribution, bucketTotalIncrement, values, counts);
            double sum = distribution.sum != null
                    ? readIncrement(distribution, SUM_COMPONENT, distribution.sum)
                    : estimateSum(values, counts);
            // Nothing new, or nothing that says what was observed. The baselines stay where they are, so these
            // increments go out with the next datapoint instead of being lost.
            if (count <= 0 || (distribution.sum == null && values.isEmpty())) {
                if (distribution.reset) {
                    // Still let the batch lower the baselines, or the next observations would be measured against
                    // the totals from before the reset.
                    current.cumulativeValues.putAll(distribution.cumulativeValues);
                }
                return;
            }
            startSeries(distribution.name, distribution.dimensions);
            json.append(",\"sum\":");
            Json.appendNumber(json, sum);
            json.append(",\"count\":").append(count);
            if (!values.isEmpty() && values.size() <= MAX_DISTRIBUTION_ENTRIES) {
                appendBucketCounts(values, counts);
            }
            finishSeries().cumulativeValues.putAll(distribution.cumulativeValues);
        }

        /** Returns a component's increment since its baseline and remembers its total for {@link #settle}. */
        private double readIncrement(Distribution distribution, String component, double cumulative) {
            String key = distribution.key + component;
            distribution.cumulativeValues.put(key, cumulative);
            double baseline = readBaseline(key);
            return distribution.reset ? cumulative : cumulative - baseline;
        }

        /**
         * Fills {@code values} with the upper bounds of the buckets that received observations and {@code counts}
         * with how many each received. {@code totalIncrement} covers every bucket including +Inf.
         */
        private void readBucketCounts(
                Distribution distribution, double totalIncrement, List<Double> values, List<Long> counts) {
            double previousIncrement = 0;
            for (Map.Entry<Double, Double> bucket : distribution.buckets.entrySet()) {
                double upperBound = bucket.getKey();
                double increment = readIncrement(distribution, BUCKET_COMPONENT + upperBound, bucket.getValue());
                // Prometheus buckets are cumulative across bounds; the server wants each bucket's own observations.
                long observations = roundToCount(increment - previousIncrement);
                if (upperBound == distribution.buckets.lastKey()) {
                    // Observations above every finite bound are counted at the highest one.
                    observations += roundToCount(totalIncrement - increment);
                }
                previousIncrement = increment;
                if (observations > 0) {
                    values.add(upperBound);
                    counts.add(observations);
                }
            }
        }

        private void appendBucketCounts(List<Double> values, List<Long> counts) {
            json.append(",\"values\":[");
            for (int i = 0; i < values.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                Json.appendNumber(json, values.get(i));
            }
            json.append("],\"counts\":[");
            for (int i = 0; i < counts.size(); i++) {
                if (i > 0) {
                    json.append(',');
                }
                json.append(counts.get(i));
            }
            json.append(']');
        }

        /** Writes a series up to its datapoint's timestamp; the caller appends the datapoint's other fields. */
        private void startSeries(String name, TreeMap<String, String> dimensions) {
            json.setLength(0);
            json.append("{\"metricName\":");
            Json.appendString(json, name);
            json.append(",\"dimensions\":{");
            boolean first = true;
            for (Map.Entry<String, String> d : dimensions.entrySet()) {
                if (!first) {
                    json.append(',');
                }
                first = false;
                Json.appendString(json, d.getKey());
                json.append(':');
                Json.appendString(json, d.getValue());
            }
            json.append("},\"datapoints\":[{\"timestamp\":\"").append(timestamp).append('"');
        }

        /** Closes the series and returns the batch it went into, starting a new batch when the current one is full. */
        private Batch finishSeries() {
            String series = json.append("}]}").toString();
            int bytes = series.getBytes(StandardCharsets.UTF_8).length + 1;
            if (!current.seriesJson.isEmpty()
                    && (current.seriesJson.size() >= MAX_SERIES_PER_BATCH
                            || current.estimatedBytes + bytes > MAX_BATCH_BYTES)) {
                batches.add(current);
                current = new Batch(now, collection);
            }
            current.seriesJson.add(series);
            current.estimatedBytes += bytes;
            return current;
        }
    }

    private static long roundToCount(double increment) {
        return Math.max(0, Math.round(increment));
    }

    /** Stands in for a missing {@code _sum}: every observation is taken at its bucket's upper bound. */
    private static double estimateSum(List<Double> values, List<Long> counts) {
        double sum = 0;
        for (int i = 0; i < values.size(); i++) {
            sum += values.get(i) * counts.get(i);
        }
        return sum;
    }

    /** Parses an {@code le} label; NaN when it is missing or not a number. */
    private static double parseUpperBound(String le) {
        if (le == null) {
            return Double.NaN;
        }
        if ("+Inf".equals(le) || "Inf".equals(le)) {
            return Double.POSITIVE_INFINITY;
        }
        try {
            return Double.parseDouble(le);
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private boolean isValidMetricName(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        if (name.startsWith("forte_")) {
            warnOnce("reserved-name:" + name, "Forte metrics: skipping '" + name + "'. The forte_ prefix is reserved for platform metrics.");
            return false;
        }
        if (name.length() > MAX_METRIC_NAME_LENGTH || !METRIC_NAME.matcher(name).matches()) {
            warnOnce("invalid-name:" + name, "Forte metrics: skipping '" + name + "'. Metric names must match "
                    + METRIC_NAME.pattern() + " and be at most " + MAX_METRIC_NAME_LENGTH + " characters.");
            return false;
        }
        return true;
    }

    private TreeMap<String, String> sanitizeLabels(Map<String, String> labels) {
        TreeMap<String, String> result = new TreeMap<>();
        for (Map.Entry<String, String> label : labels.entrySet()) {
            String key = label.getKey();
            String value = label.getValue();
            if (key == null || value == null || value.isEmpty()) {
                continue;
            }
            if (key.startsWith("forte_")) {
                warnOnce("reserved-label:" + key, "Forte metrics: dropping label '" + key + "'. The forte_ prefix is reserved.");
                continue;
            }
            if (key.length() > MAX_LABEL_KEY_LENGTH || !LABEL_KEY.matcher(key).matches()) {
                warnOnce("invalid-label:" + key, "Forte metrics: dropping label '" + key + "'. Label names must match "
                        + LABEL_KEY.pattern() + " and be at most " + MAX_LABEL_KEY_LENGTH + " characters.");
                continue;
            }
            if (value.length() > MAX_LABEL_VALUE_LENGTH) {
                value = value.substring(0, MAX_LABEL_VALUE_LENGTH);
            }
            result.put(key, value);
        }
        return result;
    }

    private static String seriesKey(String name, TreeMap<String, String> dimensions) {
        StringBuilder sb = new StringBuilder(name);
        for (Map.Entry<String, String> d : dimensions.entrySet()) {
            sb.append('\u0000').append(d.getKey()).append('=').append(d.getValue());
        }
        return sb.toString();
    }

    private static byte[] gzip(Batch batch) {
        StringBuilder sb = new StringBuilder(batch.estimatedBytes + 64);
        sb.append("{\"series\":[");
        for (int i = 0; i < batch.seriesJson.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(batch.seriesJson.get(i));
        }
        sb.append("]}");
        ByteArrayOutputStream out = new ByteArrayOutputStream(batch.estimatedBytes / 8 + 64);
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return out.toByteArray();
    }

    private Outcome send(Batch batch, Duration requestTimeout) {
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(requestTimeout)
                .header("Authorization", authorization)
                .header("Content-Type", "application/json")
                .header("Content-Encoding", "gzip")
                .header("Idempotency-Key", batch.idempotencyKey)
                .header("User-Agent", "forte-sdk-java-metrics/0.1.0")
                .POST(HttpRequest.BodyPublishers.ofByteArray(batch.gzippedBody))
                .build();
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            logRetry("io:" + e.getClass().getName(), "Forte metrics: push failed, will retry: " + e);
            return Outcome.RETRY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.RETRY;
        }

        int status = response.statusCode();
        String body = response.body();
        if (status >= 200 && status < 300) {
            reportRejections(body);
            return Outcome.ACCEPTED;
        }
        // 409: the server is still working on an earlier attempt of this batch, so the same request must come again.
        if (status == 409 || status == 429 || status >= 500) {
            logRetry("http:" + status, "Forte metrics: push returned HTTP " + status + ", will retry.");
            return Outcome.RETRY;
        }
        String errorCode = readField(body, "errorCode");
        if (status == 400 && ACCESS_REQUIRED.equals(errorCode)) {
            disabled = true;
            LOG.warning("Forte metrics: this account does not have Forte Metrics access yet. Request access in the "
                    + "Forte console. Metrics export is off until the process restarts.");
            return Outcome.DISABLED;
        }
        warnOnce("drop:" + status + ":" + errorCode, "Forte metrics: push rejected with HTTP " + status
                + (errorCode == null ? "" : " (" + errorCode + ")") + "; dropping the batch. Response: " + truncate(body));
        return Outcome.DROPPED;
    }

    private void reportRejections(String body) {
        Object parsed;
        try {
            parsed = Json.parse(body);
        } catch (RuntimeException e) {
            return;
        }
        if (!(parsed instanceof Map)) {
            return;
        }
        Object rejected = ((Map<?, ?>) parsed).get("rejectedSeries");
        if (!(rejected instanceof List)) {
            return;
        }
        for (Object item : (List<?>) rejected) {
            if (!(item instanceof Map)) {
                continue;
            }
            Map<?, ?> series = (Map<?, ?>) item;
            Object metricName = series.get("metricName");
            Object reason = series.get("reason");
            Object message = series.get("message");
            warnOnce("rejected:" + metricName + ":" + reason, "Forte metrics: series of '" + metricName
                    + "' rejected (" + reason + ")" + (message == null ? "" : ": " + message));
        }
    }

    private static String readField(String body, String field) {
        try {
            Object parsed = Json.parse(body);
            if (parsed instanceof Map) {
                Object value = ((Map<?, ?>) parsed).get(field);
                return value instanceof String ? (String) value : null;
            }
        } catch (RuntimeException ignored) {
            // Non-JSON error bodies (proxies, load balancers) carry no error code.
        }
        return null;
    }

    private static String truncate(String body) {
        if (body == null) {
            return "";
        }
        return body.length() > 300 ? body.substring(0, 300) + "..." : body;
    }

    /** Transient failures repeat every flush during an outage; warn once per cause, then log at FINE. */
    private void logRetry(String key, String message) {
        if (!warnOnce("retry:" + key, message)) {
            LOG.fine(message);
        }
    }

    boolean warnOnce(String key, String message) {
        if (warnings.size() < MAX_WARNING_KEYS && warnings.add(key)) {
            LOG.log(Level.WARNING, message);
            return true;
        }
        return false;
    }
}
