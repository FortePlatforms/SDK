# Forte Platforms TypeScript SDK

Official TypeScript SDK for interacting with the Forte Platforms API.

## Installation

```bash
npm install @forteplatforms/sdk
```

## Authentication

The SDK supports three auth modes depending on where it runs.

### Inside a Forte-hosted service (no config)

`FORTE_API_TOKEN` is set automatically and scoped to the service's project:

```typescript
const client = new ForteClient();
```

### Client-side (browser / mobile)

For calls to `client.users.*`, construct with no arguments. The browser sends the `Forte-User-Session-Token` cookie automatically after the user logs in. The SDK sets `credentials: 'include'` so the cookie reaches the API cross-origin.

```typescript
const client = new ForteClient();
await client.users.renewSessionToken({ projectId });
```

Do **not** pass `apiToken` from browser code — it's a server-side secret.

### Server-side BFF calling `client.users.*` (no token, per-call authorization)

In a BFF that proxies user-scoped calls, omit the token and forward each user's session token as the `authorization` parameter on each call:

```typescript
const client = new ForteClient();
await client.users.renewSessionToken({
  projectId,
  authorization: `Bearer ${userSessionToken}`,
});
```

### External server-side calling `client.projects.*` (explicit token)

```typescript
const client = new ForteClient({ apiToken: 'your_api_token_here' });
```

Or set `FORTE_API_TOKEN` in the environment (Node.js only) and call `new ForteClient()`.

You can generate an API token from the Forte Platforms dashboard.

## Quick Start

```typescript
import { ForteClient } from '@forteplatforms/sdk';

const client = new ForteClient();

// List your projects
const projects = await client.projects.listProjects();

// Get a specific project
const project = await client.projects.getProject({ projectId: 'your-project-id' });
```

## Error Handling

API errors are thrown as exceptions with HTTP status information:

```typescript
try {
  const project = await client.projects.getProject({ projectId: 'invalid-id' });
} catch (error) {
  console.error('API error:', error);
}
```

## User Custom Attributes

Store arbitrary key-value metadata on your users. Useful for tracking subscription tiers, feature flags, preferences, or any application-specific data.

```typescript
// Set custom attributes on a user
const user = await client.projects.putUserCustomAttributes({
  projectId: 'your-project-id',
  userId: 'user-id',
  requestBody: {
    plan: 'pro',
    referral_source: 'google',
    onboarding_completed: 'true',
  },
});

console.log(user.customMetadataAttributes);
// { plan: 'pro', referral_source: 'google', onboarding_completed: 'true' }
```

**Key constraints:**
- Keys must be 1-64 characters: letters, numbers, underscores, and hyphens only
- Values are strings
- Each call replaces all existing attributes — include any you want to keep

### Merge with existing attributes

```typescript
// Read current attributes, then merge
const user = await client.projects.getUser({
  projectId: 'your-project-id',
  userId: 'user-id',
});

await client.projects.putUserCustomAttributes({
  projectId: 'your-project-id',
  userId: 'user-id',
  requestBody: {
    ...user.customMetadataAttributes,
    plan: 'enterprise', // update one field
  },
});
```

## Custom metrics

`client.meter` records counters, gauges and histograms and pushes them to Forte Metrics in the background. You don't need Prometheus.

```typescript
const forte = new ForteClient();
const orders = forte.meter.counter('orders_created_total');
orders.inc();                      // +1
orders.inc(3, { plan: 'pro' });
forte.meter.gauge('queue_depth').set(12, { queue: 'emails' });
const latency = forte.meter.histogram('checkout_duration_ms', { buckets: [5, 10, 25, 50, 100] });
latency.observe(42, { route: '/checkout' });
await forte.meter.flush();
await forte.meter.shutdown();
```

Forte Metrics has no metric types. A metric is a name plus dimensions, and you choose the statistic when you query it. The three instruments differ in what they send:

- **Counters** send the increase since the last push. Query them with `SUM` or `RATE`.
- **Gauges** send their last value on every push, until a series goes an hour without a `set`. Query them with `AVG`, `MIN` or `MAX`.
- **Histograms** send one metric named after the histogram. Each push holds the observations recorded since the last push: their sum, their count, the smallest and largest value, and how many fell in each bucket. Query it with `P50`, `P90`, `P95`, `P99`, `AVG`, `MIN`, `MAX`, `SUM` or `COUNT`. Forte calculates percentiles from your bucket bounds, so they are as precise as your buckets. Observations above the highest bound are counted at the largest value in that push. A histogram takes at most 99 bounds, and sends nothing for a push with no new observations. The default buckets, `[5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000]`, suit durations in milliseconds.
- **Stamped dimensions:** the meter adds `serviceId` (from `FORTE_SERVICE_ID`), and Forte adds `projectId`.
- **Flush timing:** every 15 seconds by default (`meter: { flushIntervalMs }`, 5 to 60 seconds), and about 1.5 seconds after a value recorded following an idle stretch of at least one interval, but no sooner than 5 seconds after the previous push. Under steady traffic only the interval pushes. The meter also pushes when the process exits (`beforeExit`, `SIGTERM`, `SIGINT`). If a push fails, the same batch is retried on the next flush. Each batch carries an idempotency key, so Forte ingests a resent batch only once.
- **Configuration:** the token comes from `apiToken` or `FORTE_API_TOKEN`, the project from `projectId` or `FORTE_PROJECT_ID`. Without both, or in a browser, the meter ignores recordings and logs one line. Set `meter: { enabled: false }` or `FORTE_METRICS_DISABLED=1` to turn it off.
- **Limits:** metric names match `[a-zA-Z_:][a-zA-Z0-9_:]*`, are at most 200 characters, and can't start with `forte_`. Dimension keys match `[a-zA-Z_][a-zA-Z0-9_]*`, are at most 64 characters, and can't be `projectId`, `serviceId`, `webAppId`, `databaseId` or start with `forte_`. A series has at most 20 dimensions, counting `serviceId`. A metric holds at most 1,000 series, the most Forte keeps for one metric: values for further dimension combinations are dropped with one warning, so keep unbounded values such as user or request ids out of dimensions. Values are cut to 256 characters, control characters become spaces, and empty values are dropped. Invalid names, keys and values throw.

Forte keeps metric data for 30 days. See [Forte Metrics](https://forteplatforms.com/docs/metrics) for querying and limits per project.

## API Reference

### `client.projects`

Manage projects and services on Forte Platforms.

### `client.users`

Manage end-users within your projects.

### `client.meter`

Records custom metrics. See [Custom metrics](#custom-metrics).
