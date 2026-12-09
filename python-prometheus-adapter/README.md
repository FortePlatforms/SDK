# forte-sdk-prometheus-adapter

Send the metrics your Python app already records with `prometheus_client` to Forte Metrics.

Prometheus normally pulls metrics by scraping each instance's `/metrics` endpoint. Forte services idle when they have no traffic and scale instances up and down, so there is no stable target to scrape. This adapter turns the model around: a background thread in your app reads your metrics every 15 seconds and pushes them to Forte. You keep your existing counters, gauges, and histograms, and you don't run a Prometheus server.

Forte Metrics is in alpha. Your Forte account needs Forte Metrics access, which you can request in the Forte console. Without it, the adapter logs one warning and stops pushing.

## Install

```bash
pip install "forte-sdk-prometheus-adapter[prometheus]"
```

The `prometheus` extra installs `prometheus_client`. The adapter itself has no other dependencies.

## Start pushing

Call `start_forte_metrics` once when your app starts. Pass the registry your metrics live in, which is usually the default `prometheus_client.REGISTRY`:

```python
from prometheus_client import REGISTRY
from forte_prometheus_adapter import start_forte_metrics

exporter = start_forte_metrics(registry=REGISTRY)
```

If a framework or library already serves a `/metrics` endpoint for you and you'd rather not touch its registry, point the adapter at that endpoint instead. It fetches and parses the endpoint on each flush:

```python
exporter = start_forte_metrics(scrape_url="http://localhost:8000/metrics")
```

Pass exactly one of `registry` or `scrape_url`. Passing both or neither raises `ValueError`, and `scrape_url` raises `ImportError` if `prometheus_client` isn't installed. Both errors happen locally too, so you see them before you deploy.

## Flush after requests

Forte reduces an idle service's CPU shortly after its last request completes. Metrics recorded just before that point would otherwise wait in memory until the next request wakes the service. To avoid that delay, the adapter can flush about 1.5 seconds after the last response. Wrap your app with the middleware for your framework so the adapter knows when responses complete.

For FastAPI or Starlette (ASGI):

```python
from fastapi import FastAPI
from prometheus_client import REGISTRY
from forte_prometheus_adapter import start_forte_metrics

app = FastAPI()
exporter = start_forte_metrics(registry=REGISTRY)
app.add_middleware(exporter.asgi_middleware)
```

For any other ASGI app, wrap it directly: `app = exporter.asgi_middleware(app)`.

For Flask (WSGI):

```python
from flask import Flask
from prometheus_client import REGISTRY
from forte_prometheus_adapter import start_forte_metrics

app = Flask(__name__)
exporter = start_forte_metrics(registry=REGISTRY)
app.wsgi_app = exporter.wsgi_middleware(app.wsgi_app)
```

For Django, wrap the application in `wsgi.py`:

```python
from django.core.wsgi import get_wsgi_application
from prometheus_client import REGISTRY
from forte_prometheus_adapter import start_forte_metrics

exporter = start_forte_metrics(registry=REGISTRY)
application = exporter.wsgi_middleware(get_wsgi_application())
```

If your app isn't a web server, or you use another framework, call `exporter.notify_request_completed()` yourself when a unit of work finishes.

## Multiple worker processes

With gunicorn or `uvicorn --workers`, each worker process has its own registry and pushes it separately. Forte adds counters and histogram observations from every worker together, so totals come out right without `prometheus_client`'s multiprocess mode. Gauges work differently: each worker's value is stored as its own datapoint in the same series, so chart a gauge that every worker sets (such as an in-flight request count) with the average, minimum, or maximum rather than expecting a single total.

Call `start_forte_metrics` in code that runs in each worker, such as your app module. If you use gunicorn's `--preload`, the adapter restarts its background thread in each forked worker.

## Configuration

Inside a Forte service, `FORTE_API_TOKEN`, `FORTE_PROJECT_ID`, and `FORTE_SERVICE_ID` are set for you, so `start_forte_metrics(registry=REGISTRY)` needs no other arguments. Keyword arguments take precedence over environment variables.

| Keyword argument | Environment variable | Default | Purpose |
|---|---|---|---|
| `api_token` | `FORTE_API_TOKEN` | none | Project API token used to push |
| `project_id` | `FORTE_PROJECT_ID` | none | Project the metrics belong to |
| `service_id` | `FORTE_SERVICE_ID` | none | Added to every series as the `serviceId` dimension |
| `api_url` | `FORTE_API_URL` | `https://api.forteplatforms.com` | Overrides the Forte API base URL. The default is built in, so you don't normally set this. |
| `enabled` | `FORTE_METRICS_DISABLED` | on | `enabled=False`, or `FORTE_METRICS_DISABLED=1` or `true`, turns push off. `enabled=True` ignores `FORTE_METRICS_DISABLED`. |
| `flush_interval_seconds` | | `15` | Seconds between flushes, limited to 5 through 60 |
| `logger` | | `logging.getLogger("forte_prometheus_adapter")` | Where the adapter logs |

## Running locally and on Forte

When there is no API token or project ID, which is the usual case on your laptop and in CI, the adapter logs one line saying push is off and why, then returns an exporter whose methods do nothing. Your app runs the same way in both places and never needs a guard around the adapter.

To push from somewhere other than a Forte service, pass `api_token` and `project_id`, or set `FORTE_API_TOKEN` and `FORTE_PROJECT_ID`. A project API key from the Forte console works.

The adapter never raises into your app after it starts. Failed pushes are logged once and retried.

## When metrics are sent

The adapter flushes on four occasions:

- Every `flush_interval_seconds` (15 by default), from a background thread.
- About 1.5 seconds after the last request, if you use the middleware.
- When the process exits normally, through `atexit`, with a 5-second limit.
- When the process receives `SIGTERM`. The adapter flushes, then runs the handler that was installed before it. If there was none, the process terminates as it would have without the adapter. The `SIGTERM` handler is installed only when `start_forte_metrics` is called from the main thread.

You can also call `exporter.flush()` to push immediately and wait for the result, and `exporter.stop()` to stop the background thread and push what's left.

Metrics recorded while a service is idle stay in memory and go out with the next flush, timestamped at that flush. If the process dies without a chance to flush, you lose at most one flush interval of data, the same as Prometheus loses when a scrape target dies between scrapes.

If Forte is unreachable or returns a server error, the adapter resends the same batch on the next flush. Forte ingests each batch once, so a resend after a timeout doesn't double count. A batch that still hasn't been accepted after 55 minutes is dropped, because Forte rejects datapoints older than one hour.

## How Prometheus metrics map to Forte

A Forte metric is a name plus dimensions. You pick the statistic, such as SUM, AVG, COUNT, or a percentile, when you query it, so the adapter doesn't send a metric type.

| Prometheus | Forte metric name | Sent on each flush |
|---|---|---|
| Counter `requests` | `requests_total` | The increase since the last batch Forte accepted |
| Gauge `queue_depth` | `queue_depth` | The current value |
| Histogram `latency` | `latency` | The new observations as one datapoint: their sum, their count, and how many fell in each bucket |
| Summary `latency` | `latency` | The new observations as one datapoint: their sum and their count |
| Summary `latency` quantiles | `latency_quantile`, with a `quantile` dimension | The current value of each quantile |
| Info, enum (stateset), untyped | Sample name | The current value |

A histogram arrives as one metric that you can query with AVG, COUNT, or percentiles such as P95. Percentiles are as precise as your bucket boundaries: each observation counts at the upper bound of its bucket, and observations above the highest bound count at that bound. If more than 100 buckets receive observations between two flushes, that datapoint carries only the sum and count. A summary has no buckets, so query it with AVG or COUNT.

Counters, histograms, and summaries are sent as the increase since the last batch Forte accepted, not as running totals. If a counter goes down, the adapter treats it as a reset (usually a process restart) and sends the current value. Every counter is sent on every flush, including when it hasn't changed. A histogram or summary is sent only when it has new observations.

Prometheus labels become Forte dimensions. `_created` samples are skipped, as are samples whose value is NaN or infinite.

## Limits

Forte checks each series when it arrives. A series that breaks a rule is rejected on its own, the rest of the batch is stored, and the adapter logs each distinct metric and reason once.

| Limit | Value |
|---|---|
| Metric name | `[a-zA-Z_:][a-zA-Z0-9_:]*`, at most 200 characters |
| Dimension name | `[a-zA-Z_][a-zA-Z0-9_]*`, at most 64 characters |
| Dimension value | 1 to 256 characters |
| Dimensions per series | 20 |
| Series per metric | 1,000 |
| Series per project | 5,000 |

The adapter handles a few rules itself. Metrics whose names start with `forte_` are reserved for Forte's built-in metrics, so the adapter skips them and logs a warning once. It drops labels whose names start with `forte_`, again with one warning, and drops labels with empty values. It splits large registries into batches of at most 2,000 series and 1 MB each.

Each distinct combination of dimension values is a separate series. A label that holds a user ID or a full URL creates a new series for every value and runs into the per-metric limit quickly, so use labels with a small, fixed set of values, such as a route template or a status code.
