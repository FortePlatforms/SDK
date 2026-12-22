# Forte Prometheus adapter for Node.js

`@forteplatforms/sdk-prometheus-adapter` pushes the Prometheus metrics your Node.js app already records to Forte Metrics. Forte doesn't scrape a `/metrics` endpoint, because a scrape through the load balancer reaches only one of a service's instances, so the adapter reads your metrics inside the process and sends them to the Forte API every 15 seconds.

Forte Metrics is in alpha. Your account needs Forte Metrics access, which you can request in the Forte console. Without it, the adapter logs one warning and stops pushing.

## Install

```bash
npm install @forteplatforms/sdk-prometheus-adapter
```

The package has no runtime dependencies and needs Node.js 18 or later. If you record metrics with [prom-client](https://github.com/siimon/prom-client), it uses the copy your app already has.

## Usage

Pass the prom-client registry you record metrics in. Most apps use the default `register`:

```typescript
import { register } from 'prom-client';
import { startForteMetrics } from '@forteplatforms/sdk-prometheus-adapter';

const metrics = startForteMetrics({ registry: register });
```

If a framework or library serves the metrics endpoint for you (OpenTelemetry's Prometheus exporter, for example), point the adapter at that endpoint instead. It fetches and parses the text exposition format on each flush:

```typescript
const metrics = startForteMetrics({ scrapeUrl: 'http://localhost:9464/metrics' });
```

Pass exactly one of `registry` or `scrapeUrl`. Passing both or neither throws an error at startup.

### Flush before the service goes idle

Forte throttles a service's CPU once it stops handling requests, so a flush timer can stall until the next request wakes it. Give the adapter your HTTP server and it flushes about 1.5 seconds after the last in-flight response finishes:

```typescript
import express from 'express';

const app = express();
const server = app.listen(8080);
metrics.instrumentServer(server);
```

For a framework that doesn't expose an `http.Server`, call `metrics.notifyRequestCompleted()` when each request finishes.

## Configuration

Inside a Forte service, `FORTE_API_TOKEN`, `FORTE_PROJECT_ID`, and `FORTE_SERVICE_ID` are set for you, so `startForteMetrics({ registry })` needs nothing else. Options take precedence over environment variables.

| Option | Environment variable | Default | Description |
|---|---|---|---|
| `registry` | | | A prom-client `Registry`. |
| `scrapeUrl` | | | A Prometheus endpoint to scrape instead of a registry. |
| `apiToken` | `FORTE_API_TOKEN` | | Project API token. |
| `projectId` | `FORTE_PROJECT_ID` | | Project the metrics belong to. |
| `serviceId` | `FORTE_SERVICE_ID` | | Added to every series as the `serviceId` dimension. |
| `apiUrl` | `FORTE_API_URL` | `https://api.forteplatforms.com` | Forte API base URL. The default is built in, so set this only to send metrics to a different Forte API. |
| `flushIntervalMs` | | `15000` | Time between pushes, from 5000 to 60000. |
| `enabled` | `FORTE_METRICS_DISABLED=1` | `true` | Set `enabled: false` or the variable to turn pushing off. |
| `logger` | | `console` | An object with `info` and `warn` methods. |

## Running locally

Outside Forte there is no `FORTE_API_TOKEN` or `FORTE_PROJECT_ID`, so the adapter logs one line saying metrics push is off and does nothing else. It never throws because Forte is unreachable or a push fails, so you can leave the call in place for local development and tests.

To push from somewhere else, such as a staging machine, pass `apiToken` and `projectId` (and `serviceId` if the metrics belong to a service) or set the matching environment variables.

## When data is sent

The adapter pushes on a timer, after the server goes idle (if you called `instrumentServer`), on `SIGTERM`, and when the process is about to exit. You can also call `await metrics.flush()`, or `await metrics.stop()` to push once more and stop the timer. Flushes never overlap, and the timer doesn't keep the process alive.

Counters, histograms, and summaries are sent as the increase since the last push the API accepted. If a push fails with a network error, a rate limit, or a server error, the adapter resends the same batch on the next flush. Each batch carries an idempotency key, so the API ingests a resent batch only once. A batch that still can't be delivered after 55 minutes is dropped, because the API doesn't accept datapoints older than an hour.

If the process dies without a chance to flush, you lose at most one flush interval of data, the same as when Prometheus misses its last scrape of a target.

The adapter adds a `SIGTERM` listener to flush before shutdown, which turns off Node's default exit on that signal. After flushing (or after 5 seconds), it re-sends `SIGTERM` to the process if no other `SIGTERM` listener is installed. If your app has its own shutdown handler, that handler decides when to exit; call `await metrics.stop()` in it to push the final values.

## How Prometheus metrics appear in Forte

A Forte metric is a name plus dimensions, and it has no type. You choose the statistic, such as `SUM`, `AVG`, `COUNT`, `RATE`, or a percentile, when you query it. The adapter decides what to send from each metric's Prometheus type:

| Prometheus | What the adapter sends |
|---|---|
| Counter | The increase since the last accepted push. Nothing is sent when it hasn't increased. |
| Gauge | The current value. |
| Histogram | One metric named after the histogram. Each push holds the observations recorded since the last accepted push: their sum, their count, and how many fell in each bucket. |
| Summary | One metric named after the summary, holding the sum and count of the observations recorded since the last accepted push. Each quantile is sent as its current value on `<name>_quantile`, with a `quantile` dimension. |
| Untyped and other types | The current value. |

A histogram arrives as one metric, so you can query it with `AVG`, `COUNT`, or percentiles such as `P50` and `P99` without combining bucket series yourself. Forte calculates percentiles from the bucket boundaries your histogram defines, so they are as precise as your buckets. Observations above the highest bucket boundary are counted at that boundary. A histogram with no new observations sends nothing for that push.

Labels become dimensions. A counter, histogram, or summary whose total drops below its previous value is treated as a process restart, so its whole current value counts as new. `NaN` and infinite sample values are skipped.

## Limits

The Forte API enforces these limits. The adapter handles the ones it can and logs a warning once for each problem it finds:

- Metric names match `[a-zA-Z_:][a-zA-Z0-9_:]*` and are at most 200 characters. Names starting with `forte_` are reserved for built-in metrics, so those metrics are skipped.
- A series has at most 20 dimensions, including `serviceId`. Series with more are skipped.
- Label names match `[a-zA-Z_][a-zA-Z0-9_]*` and are at most 64 characters. Labels starting with `forte_` and labels with empty values are dropped. Values longer than 256 characters are truncated, and control characters such as newlines become spaces.
- A metric can have at most 1,000 series, and a project at most 5,000. One label holding a user id or request id can reach these quickly, so keep label values to a bounded set.
- Each push holds at most 2,000 series. The adapter splits larger pushes into several batches.

The API rejects a series that breaks a limit without failing the rest of the batch. The adapter logs each distinct rejection reason for a metric once.

## License

MIT
