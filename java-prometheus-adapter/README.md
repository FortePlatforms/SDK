# Forte Metrics adapters for Java

These two libraries push the metrics your JVM app already records to Forte Metrics, so you get dashboards and
queries without running a Prometheus server or opening a scrape port. Use `sdk-prometheus-adapter` if your app uses
the Prometheus Java client 1.x or exposes a `/metrics` endpoint. Use `sdk-micrometer-adapter` if it uses Micrometer,
which includes most Spring Boot apps.

Forte Metrics is in alpha. Your account needs Forte Metrics access, which you can request in the Forte console.
Until access is granted, the exporter logs one warning on its first push and then stays off until the process
restarts.

## Installation

Both artifacts target Java 11 and newer. Neither pulls in the Prometheus client or Micrometer: the adapter uses the
version your app already depends on. They were tested with Prometheus Java client 1.8 and Micrometer 1.15.

### Maven

```xml
<!-- Prometheus Java client 1.x, or scrape mode -->
<dependency>
    <groupId>com.forteplatforms</groupId>
    <artifactId>sdk-prometheus-adapter</artifactId>
    <version>0.1.0</version>
</dependency>

<!-- Micrometer (also brings in sdk-prometheus-adapter) -->
<dependency>
    <groupId>com.forteplatforms</groupId>
    <artifactId>sdk-micrometer-adapter</artifactId>
    <version>0.1.0</version>
</dependency>
```

### Gradle

```groovy
implementation 'com.forteplatforms:sdk-prometheus-adapter:0.1.0'
// or
implementation 'com.forteplatforms:sdk-micrometer-adapter:0.1.0'
```

## Push from a Prometheus Java client registry

Pass the registry your metrics are registered in. The exporter reads it in-process on every flush, so no HTTP endpoint
is involved.

```java
import com.forteplatforms.metrics.ForteMetricsExporter;
import io.prometheus.metrics.model.registry.PrometheusRegistry;

ForteMetricsExporter exporter = ForteMetricsExporter.builder()
        .registry(PrometheusRegistry.defaultRegistry)
        .start();
```

If you call `start()` without a registry or scrape URL, the exporter reads `PrometheusRegistry.defaultRegistry`.

## Push from a /metrics endpoint (scrape mode)

Some frameworks own the registry and only expose the Prometheus text format over HTTP. Point the exporter at that
endpoint instead. It fetches and parses the page on every flush, with no extra dependency.

```java
ForteMetricsExporter exporter = ForteMetricsExporter.builder()
        .scrapeUrl("http://localhost:9464/metrics")
        .start();
```

If a fetch fails, the exporter skips that flush and tries again on the next one. Counter increments are not lost,
because the next successful fetch still carries the full total.

## Push from Micrometer

```java
import com.forteplatforms.metrics.ForteMetricsExporter;
import com.forteplatforms.metrics.micrometer.ForteMicrometerExporter;

ForteMetricsExporter exporter = ForteMicrometerExporter.builder()
        .meterRegistry(meterRegistry)
        .start();
```

### Spring Boot

Spring Boot auto-configures a `MeterRegistry` bean. Create the exporter from it, and let Spring close it on shutdown so
the last increments go out:

```java
@Configuration
public class ForteMetricsConfiguration {
    @Bean(destroyMethod = "close")
    public ForteMetricsExporter forteMetricsExporter(MeterRegistry meterRegistry) {
        return ForteMicrometerExporter.builder().meterRegistry(meterRegistry).start();
    }
}
```

Metric names follow your Micrometer meter names, converted to Prometheus style. A timer named `http.server.requests`
becomes the metric `http_server_requests`, measured in seconds, plus `http_server_requests_max` for the maximum.
These differ from the names on Spring's `/actuator/prometheus` endpoint, which adds a `_seconds` unit suffix. If you
want those exact names, use scrape mode against that endpoint instead.

## Configuration

Inside a Forte service you don't need to configure anything: Forte sets the token, project and service variables on
every deploy. Builder methods override the environment.

| Builder method | Environment variable | Default |
|---|---|---|
| `apiToken(String)` | `FORTE_API_TOKEN` | none |
| `projectId(String)` | `FORTE_PROJECT_ID` | none |
| `serviceId(String)` | `FORTE_SERVICE_ID` | none; added as a `serviceId` dimension when set |
| `apiUrl(String)` | `FORTE_API_URL` (optional) | `https://api.forteplatforms.com` |
| `flushInterval(Duration)` | none | 15 seconds, clamped to 5–60 seconds |
| `enabled(Boolean)` | `FORTE_METRICS_DISABLED=1` or `true` turns it off | on |

`enabled(false)` always turns the exporter off. `enabled(true)` ignores `FORTE_METRICS_DISABLED` but still needs a
token and project id.

The API URL is built into the library, and Forte doesn't set `FORTE_API_URL` for you. Set it, or call `apiUrl`, only
when you need to send metrics to a different address.

## Running locally and outside Forte

Without a token and project id, `start()` logs one info line and returns an exporter that does nothing, so the same
code runs on your laptop, in tests and on Forte. The exporter never throws into your app: failures are logged through
`java.util.logging` under `com.forteplatforms.metrics`, and each distinct problem is logged once.

To push from somewhere else, such as a server outside Forte, set `FORTE_API_TOKEN` to a project API key and
`FORTE_PROJECT_ID` to its project.

## When metrics are sent

The exporter runs on one daemon thread and never runs two pushes at once. It pushes at these points:

- Every flush interval (15 seconds by default).
- About 1.5 seconds after the last call to `notifyRequestCompleted()`, so a burst of traffic reaches Forte before an
  idle instance is throttled.
- At shutdown, through a JVM shutdown hook or `close()`, waiting at most 5 seconds.
- Whenever you call `flush()`, which pushes on the calling thread.

If the process dies without running its shutdown hook, you lose at most one flush interval of data, the same
guarantee a Prometheus server gives when a scrape target dies.

To get the idle push, call `notifyRequestCompleted()` when each request finishes. In Spring Boot, a filter does it:

```java
@Component
public class ForteMetricsFlushFilter extends OncePerRequestFilter {
    private final ForteMetricsExporter exporter;

    public ForteMetricsFlushFilter(ForteMetricsExporter exporter) {
        this.exporter = exporter;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        try {
            chain.doFilter(request, response);
        } finally {
            exporter.notifyRequestCompleted();
        }
    }
}
```

In a plain servlet app, implement `jakarta.servlet.Filter` the same way: call `chain.doFilter` and then
`exporter.notifyRequestCompleted()` in a `finally` block. The call is cheap enough to make on every request.

## How increments and retries work

Forte stores counters as increments, not running totals. The exporter remembers the last total the server accepted
for each series and sends the difference. A counter that hasn't changed sends nothing. If a total goes down because the
process restarted or a meter was re-registered, the exporter treats the new total as the increment since the reset.
Histograms, summaries and timers work the same way: each push describes only the observations made since the last
push the server accepted.

When a push fails with a network error, HTTP 409, HTTP 429 or a 5xx response, the exporter keeps the batch and sends
the identical request again on the next flush. Every batch has its own idempotency key, so the server counts it once
even if the first attempt arrived and only the response was lost. The exporter gives up on a batch after 55 minutes,
because the server rejects data older than an hour. Other 4xx responses drop the batch and log why.

## How your metrics appear in Forte

A Forte metric is a name plus dimensions. It has no type: you pick the statistic, such as SUM, AVG, MAX, COUNT or a
percentile, when you query it. The adapter only decides what each push contains.

| Source | What Forte receives |
|---|---|
| Prometheus counter `foo` | `foo_total`, the increment since the last push |
| Prometheus gauge | The current value |
| Prometheus histogram `foo` | `foo`, the new observations: their sum, their count and how many fell in each bucket |
| Prometheus summary `foo` | `foo`, the sum and count of the new observations. Each quantile goes to `foo_quantile` with a `quantile` dimension |
| Prometheus info, stateset, untyped, unknown | The current value |
| Micrometer `Counter`, `FunctionCounter` | `<name>_total`, the increment since the last push |
| Micrometer `Gauge`, `TimeGauge` (seconds) | The current value |
| Micrometer `Timer`, `DistributionSummary` | `<name>`, the sum and count of the new observations, plus how many fell in each bucket when the meter publishes histogram buckets. `<name>_max` holds the current value of Micrometer's maximum |
| Micrometer `FunctionTimer` | `<name>`, the sum and count of the new observations |
| Micrometer `LongTaskTimer` | `<name>_active` and `<name>_duration_seconds`, both current values |

Micrometer names and tag keys are converted to Prometheus style: `http.server.requests` becomes `http_server_requests`.

### Histograms and timers

A histogram arrives as one metric that you can query with AVG, COUNT, SUM or the percentiles P50, P90, P95 and P99.
You don't combine `_bucket`, `_sum` and `_count` series yourself. Each push carries one datapoint per label set, and
only when the histogram recorded something since the last push.

Percentiles come from the buckets. The exporter reports every observation at the upper bound of the bucket it fell
in, and observations above the highest bound are counted at that bound. Percentiles are therefore as precise as your
buckets are narrow, so place the bounds close together around the values you care about.

A summary, or a timer that doesn't publish histogram buckets, carries only a sum and a count, so it has no
percentiles. Use the summary's `foo_quantile` metric, or turn on buckets with `publishPercentileHistogram()` or
`serviceLevelObjectives(...)` in Micrometer.

Micrometer's `PrometheusMeterRegistry` keeps histogram bucket counts for the life of the process, which is what the
exporter needs. Most other registries, including `SimpleMeterRegistry`, decay bucket counts over
`distributionStatisticExpiry` (two minutes by default), so their buckets don't add up to accurate increments. With
those registries AVG, COUNT and SUM stay correct but percentiles don't, so leave percentile histograms off.

## Limits

The server checks every series, and the exporter checks the same rules first so a bad series doesn't waste a push.

| Limit | Value | What the exporter does |
|---|---|---|
| Metric name | `^[a-zA-Z_:][a-zA-Z0-9_:]*$`, at most 200 characters | Skips the metric and logs once |
| `forte_` metric prefix | Reserved for platform metrics | Skips the metric and logs once |
| Label name | `^[a-zA-Z_][a-zA-Z0-9_]*$`, at most 64 characters; `forte_` prefix reserved | Drops the label and logs once |
| Label value | 1–256 characters | Drops empty values, truncates long ones |
| Labels per series | 20 | The server rejects the series; logged once |
| Series per batch | 2,000, and at most 1 MB of JSON | Splits into several batches |
| Buckets with new observations per histogram datapoint | 100 | Sends the sum and count without the buckets |
| Series per metric / per project | 1,000 / 5,000 | The server rejects new series past the limit; logged once |

A series the server rejects doesn't fail the rest of the batch. The exporter logs one warning per metric and reason.
