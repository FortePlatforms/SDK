# Forte Platforms Python SDK

Official Python SDK for interacting with the Forte Platforms API.

## Installation

```bash
pip install forte-sdk
```

## Authentication

The SDK supports three auth modes.

### Inside a Forte-hosted service (no config)

`FORTE_API_TOKEN` is set automatically and scoped to the service's project:

```python
client = ForteClient()
```

### Server-side BFF calling `client.users.*` (no token, per-call authorization)

When proxying user-scoped calls from a BFF, omit the token and pass each user's session token as the `authorization` parameter on each call:

```python
client = ForteClient()
client.users.renew_session_token(
    project_id=project_id,
    authorization=f"Bearer {user_session_token}",
)
```

### External server-side calling `client.projects.*` (explicit token)

```python
client = ForteClient(api_token="your_api_token_here")
```

Or set `FORTE_API_TOKEN` in the environment and call `ForteClient()`.

You can generate an API token from the Forte Platforms dashboard.

## Quick Start

```python
from forte_sdk import ForteClient

client = ForteClient()

# List your projects
projects = client.projects.list_projects()

# Get a specific project
project = client.projects.get_project(project_id="your-project-id")
```

## Error Handling

API errors are raised as exceptions:

```python
from forte_sdk.generated.exceptions import ApiException

try:
    project = client.projects.get_project(project_id="invalid-id")
except ApiException as e:
    print(f"API error {e.status}: {e.reason}")
```

## User Custom Attributes

Store arbitrary key-value metadata on your users. Useful for tracking subscription tiers, feature flags, preferences, or any application-specific data.

```python
# Set custom attributes on a user
user = client.projects.put_user_custom_attributes(
    project_id="your-project-id",
    user_id="user-id",
    request_body={
        "plan": "pro",
        "referral_source": "google",
        "onboarding_completed": "true",
    },
)

print(user.custom_metadata_attributes)
# {'plan': 'pro', 'referral_source': 'google', 'onboarding_completed': 'true'}
```

**Key constraints:**
- Keys must be 1-64 characters: letters, numbers, underscores, and hyphens only
- Values are strings
- Each call replaces all existing attributes — include any you want to keep

### Merge with existing attributes

```python
# Read current attributes, then merge
user = client.projects.get_user(
    project_id="your-project-id",
    user_id="user-id",
)

client.projects.put_user_custom_attributes(
    project_id="your-project-id",
    user_id="user-id",
    request_body={
        **user.custom_metadata_attributes,
        "plan": "enterprise",  # update one field
    },
)
```

## Custom metrics

`client.meter` records counters, gauges and histograms in your process and pushes them to Forte Metrics in the
background. You don't need Prometheus.

```python
from forte_sdk import ForteClient

forte = ForteClient()

forte.meter.counter("orders_created_total").inc()               # +1
forte.meter.counter("orders_created_total").inc(3, {"plan": "pro"})
forte.meter.gauge("queue_depth").set(12, {"queue": "emails"})

# The default buckets (5 to 10,000) suit durations in milliseconds.
latency = forte.meter.histogram("checkout_duration_ms", buckets=[5, 10, 25, 50, 100])
latency.observe(42, {"route": "/checkout"})

forte.meter.flush()     # push now and wait
forte.meter.shutdown()  # push what's left and stop
```

- **Counter**: `inc(value=1, dimensions)`. Each push sends the increase since the previous push. Query it with
  SUM or RATE.
- **Gauge**: `set(value, dimensions)`. Each push sends the last value of every series. A series that hasn't been set
  for an hour stops being sent. Query it with AVG, MIN or MAX.
- **Histogram**: `observe(value, dimensions)`. Each push sends one datapoint per series that summarizes the values
  observed since the previous push: their sum and count, the smallest and largest value, and how many values fell
  into each bucket. It is stored as one metric under the name you gave it. Query it with P50, P90, P95, P99, AVG,
  MIN, MAX, SUM or COUNT. Percentiles are estimated from the buckets, so choose bounds close to the values you care
  about.

Forte Metrics stores every metric the same way, as a name plus dimensions, and you choose the statistic when you
query it. Data is kept for 15 days.

Asking for the same name again returns the same instrument, and one name can't be used for two kinds of instrument.
Invalid names, dimensions and values raise `ValueError` when you call the SDK, so mistakes show up in development.

**Configuration.** Inside a Forte service, `ForteClient()` needs no configuration. Each option falls back to an
environment variable:

| Option | Fallback |
|---|---|
| `api_token` | `FORTE_API_TOKEN` |
| `project_id` | `FORTE_PROJECT_ID` |
| `service_id` | `FORTE_SERVICE_ID` |
| `metrics_enabled` | `FORTE_METRICS_DISABLED=1` turns metrics off |
| `metrics_flush_interval_seconds` | 15, limited to 5–60 |

Without a token or a project ID, for example on your laptop, recording calls do nothing and the SDK logs one line.

**What gets stamped.** Every series gets `serviceId` when one is configured, and the server adds `projectId`.

**When it pushes.** Every flush interval, and when the process exits or gets `SIGTERM`. After a quiet stretch of at
least one interval, the first value recorded is pushed about 1.5 seconds later (never within 5 seconds of the
previous push). A failed push is retried with the same
batch, so nothing is counted twice.

**Limits.**

- Metric names match `[a-zA-Z_:][a-zA-Z0-9_:]*`, are at most 200 characters, and can't start with `forte_`.
- Dimension keys match `[a-zA-Z_][a-zA-Z0-9_]*` and are at most 64 characters. `projectId`, `serviceId`, `webAppId`,
  `databaseId` and keys starting with `forte_` are reserved.
- A series has at most 20 dimensions, including the stamped `serviceId`.
- A metric holds at most 1,000 series, the most Forte keeps for one metric. Values for further dimension combinations
  are dropped with one warning, so keep unbounded values such as user or request ids out of dimensions.
- A histogram has at most 99 bucket bounds.
- Values longer than 256 characters are truncated, control characters become spaces, and empty values are dropped.
- Counter increments can't be negative.

See [the Forte Metrics docs](https://forteplatforms.com/docs/metrics) for querying and charting your metrics.

## API Reference

### `client.projects`

Manage projects and services on Forte Platforms.

### `client.users`

Manage end-users within your projects.
