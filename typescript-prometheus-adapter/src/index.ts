import { randomUUID } from 'crypto';
import type * as http from 'http';
import type * as https from 'https';
import { promisify } from 'util';
import { gzip } from 'zlib';
import {
  collectSeries,
  convertRegistryJson,
  summarizeIncrease,
  type CollectedSeries,
  type DistributionIncrease,
  type DistributionTotals,
  type PromRegistryLike,
} from './convert';
import { parseExposition } from './exposition';

export type { PromRegistryLike, RegistryMetricJSON } from './convert';

export interface ForteMetricsLogger {
  info(message: string): void;
  warn(message: string): void;
}

export interface ForteMetricsOptions {
  /** A prom-client `Registry` (for example `register` from prom-client). Read in-process on every flush. */
  registry?: PromRegistryLike;
  /** A Prometheus endpoint to scrape on every flush, such as `http://localhost:9464/metrics`. */
  scrapeUrl?: string;
  /** Defaults to `FORTE_API_TOKEN`. */
  apiToken?: string;
  /** Defaults to `https://api.forteplatforms.com`. `FORTE_API_URL` overrides the default when this option is not set. */
  apiUrl?: string;
  /** Defaults to `FORTE_PROJECT_ID`. */
  projectId?: string;
  /** Defaults to `FORTE_SERVICE_ID`. Added to every series as the `serviceId` dimension. */
  serviceId?: string;
  /** Defaults to 15000. Clamped to 5000-60000. */
  flushIntervalMs?: number;
  /** Set to false to turn pushing off. `FORTE_METRICS_DISABLED=1` does the same. */
  enabled?: boolean;
  /** Defaults to console. */
  logger?: ForteMetricsLogger;
}

export interface ForteMetricsExporter {
  /** False when pushing is off (outside Forte, disabled, or the account lacks Forte Metrics access). */
  readonly enabled: boolean;
  /** Pushes current values now. Never rejects. */
  flush(): Promise<void>;
  /** Stops the timer and pushes one last time. Never rejects. */
  stop(): Promise<void>;
  /** Flushes shortly after the server goes idle, before the platform throttles CPU. */
  instrumentServer(server: http.Server | https.Server): void;
  /** Call when a request finishes if you have no `http.Server` handle; schedules the idle flush. */
  notifyRequestCompleted(): void;
}

const DEFAULT_API_URL = 'https://api.forteplatforms.com';
const DEFAULT_FLUSH_INTERVAL_MS = 15_000;
const MIN_FLUSH_INTERVAL_MS = 5_000;
const MAX_FLUSH_INTERVAL_MS = 60_000;
const IDLE_FLUSH_DELAY_MS = 1_500;
// Keeps bursty traffic from turning idle flushes into a push every couple of seconds (writes are rate limited per project).
const MIN_IDLE_FLUSH_SPACING_MS = 5_000;
const PUSH_TIMEOUT_MS = 10_000;
const SCRAPE_TIMEOUT_MS = 5_000;
const SHUTDOWN_FLUSH_TIMEOUT_MS = 5_000;
// The API rejects datapoints older than 1 hour; give up on a batch well before that.
const MAX_PENDING_AGE_MS = 55 * 60_000;
const MAX_SERIES_PER_BATCH = 2_000;
// Under the API's 1 MB decompressed cap, leaving room for the envelope.
const MAX_BATCH_BYTES = 950_000;
const MAX_DIMENSIONS = 20;
const MAX_DIMENSION_KEY_LENGTH = 64;
const MAX_DIMENSION_VALUE_LENGTH = 256;
const MAX_METRIC_NAME_LENGTH = 200;
const METRIC_NAME = /^[a-zA-Z_:][a-zA-Z0-9_:]*$/;
const DIMENSION_KEY = /^[a-zA-Z_][a-zA-Z0-9_]*$/;
const CONTROL_CHARS = /[\u0000-\u001f\u007f-\u009f]/g;
const RESERVED_PREFIX = 'forte_';

const gzipAsync = promisify(gzip);

/** The running total Forte last acknowledged for a series: a counter's value, or a histogram's or summary's totals. */
type Baseline = number | DistributionTotals;

interface PendingBatch {
  /** Sent as `Idempotency-Key`, so the API ingests a resent batch only once. */
  idempotencyKey: string;
  createdAt: number;
  seriesCount: number;
  /** Gzipped once and resent as is: the API rejects different bytes under the same key. */
  body: Buffer;
  /** Baselines to commit once the API accepts (or we give up on) this batch. */
  baselineUpdates: Map<string, Baseline>;
}

interface Measurement {
  /** What to send for the series now, without its timestamp. Null when there is nothing to send. */
  datapoint: { value: number } | DistributionIncrease | null;
  /** The totals this measurement accounts for. Gauges have none. */
  nextBaseline?: Baseline;
}

type SendResult = 'done' | 'retry' | 'disabled';

const consoleLogger: ForteMetricsLogger = {
  info: (message) => console.info(`[forte-metrics] ${message}`),
  warn: (message) => console.warn(`[forte-metrics] ${message}`),
};

const noopExporter: ForteMetricsExporter = {
  enabled: false,
  flush: () => Promise.resolve(),
  stop: () => Promise.resolve(),
  instrumentServer: () => undefined,
  notifyRequestCompleted: () => undefined,
};

class Exporter implements ForteMetricsExporter {
  enabled = true;
  private readonly baselines = new Map<string, Baseline>();
  private pending: PendingBatch[] = [];
  private readonly warned = new Set<string>();
  private readonly flushTimer: NodeJS.Timeout;
  private idleTimer: NodeJS.Timeout | undefined;
  private inFlightRequests = 0;
  private running: Promise<void> | null = null;
  private queued: Promise<void> | null = null;
  private failing = false;
  private stopped = false;
  private lastFlushStartedAt = 0;

  constructor(
    private readonly source: { registry: PromRegistryLike } | { scrapeUrl: string },
    private readonly endpoint: string,
    private readonly apiToken: string,
    private readonly serviceId: string | undefined,
    flushIntervalMs: number,
    private readonly logger: ForteMetricsLogger,
  ) {
    this.flushTimer = setInterval(() => void this.flush(), flushIntervalMs);
    this.flushTimer.unref();
  }

  flush(): Promise<void> {
    if (!this.enabled) return Promise.resolve();
    if (this.queued) return this.queued;
    if (!this.running) {
      this.running = this.runFlush().finally(() => {
        this.running = null;
      });
      return this.running;
    }
    // One flush at a time; callers that arrive mid-flush share the next one.
    this.queued = this.running.then(() => {
      this.queued = null;
      return this.flush();
    });
    return this.queued;
  }

  async stop(): Promise<void> {
    if (this.stopped) return;
    this.stopped = true;
    this.clearTimers();
    await this.flush();
    this.enabled = false;
    unregisterExporter(this);
  }

  instrumentServer(server: http.Server | https.Server): void {
    server.on('request', (_req: http.IncomingMessage, res: http.ServerResponse) => {
      this.inFlightRequests++;
      if (this.idleTimer) clearTimeout(this.idleTimer);
      let finished = false;
      const onDone = () => {
        if (finished) return;
        finished = true;
        this.inFlightRequests--;
        if (this.inFlightRequests === 0) this.notifyRequestCompleted();
      };
      res.once('finish', onDone);
      res.once('close', onDone);
    });
  }

  notifyRequestCompleted(): void {
    if (!this.enabled || this.stopped) return;
    if (this.idleTimer) clearTimeout(this.idleTimer);
    const delay = Math.max(IDLE_FLUSH_DELAY_MS, this.lastFlushStartedAt + MIN_IDLE_FLUSH_SPACING_MS - Date.now());
    this.idleTimer = setTimeout(() => {
      this.idleTimer = undefined;
      void this.flush();
    }, delay);
    this.idleTimer.unref();
  }

  private clearTimers(): void {
    clearInterval(this.flushTimer);
    if (this.idleTimer) clearTimeout(this.idleTimer);
  }

  private warnOnce(key: string, message: string): void {
    if (this.warned.has(key)) return;
    this.warned.add(key);
    this.logger.warn(message);
  }

  private async runFlush(): Promise<void> {
    this.lastFlushStartedAt = Date.now();
    try {
      this.dropExpiredBatches();
      // Unsent batches go first and unchanged: a new batch's increments assume they were delivered.
      if (!(await this.sendPending())) return;
      const series = await this.collect();
      if (!series || series.length === 0) return;
      this.pending = await this.buildBatches(series);
      await this.sendPending();
    } catch (error) {
      this.warnOnce(`flush:${String(error)}`, `Metrics flush failed: ${String(error)}`);
    }
  }

  private dropExpiredBatches(): void {
    const cutoff = Date.now() - MAX_PENDING_AGE_MS;
    while (this.pending.length > 0 && this.pending[0].createdAt < cutoff) {
      const batch = this.pending.shift()!;
      this.commitBaselines(batch);
      this.logger.warn(`Dropped ${batch.seriesCount} series that could not be delivered within 55 minutes.`);
    }
  }

  /** Returns true when nothing is left pending. */
  private async sendPending(): Promise<boolean> {
    while (this.pending.length > 0) {
      const result = await this.sendBatch(this.pending[0]);
      if (result === 'retry') return false;
      if (result === 'disabled') {
        this.enabled = false;
        this.pending = [];
        this.clearTimers();
        unregisterExporter(this);
        return false;
      }
      this.commitBaselines(this.pending.shift()!);
    }
    return true;
  }

  private commitBaselines(batch: PendingBatch): void {
    for (const [key, value] of batch.baselineUpdates) this.baselines.set(key, value);
  }

  private async collect(): Promise<CollectedSeries[] | null> {
    if ('registry' in this.source) {
      try {
        return collectSeries(convertRegistryJson(await this.source.registry.getMetricsAsJSON()));
      } catch (error) {
        this.warnOnce(`registry:${String(error)}`, `Could not read the metrics registry: ${String(error)}`);
        return null;
      }
    }
    try {
      const response = await fetch(this.source.scrapeUrl, {
        headers: { Accept: 'text/plain;version=0.0.4' },
        signal: AbortSignal.timeout(SCRAPE_TIMEOUT_MS),
      });
      if (!response.ok) throw new Error(`HTTP ${response.status}`);
      return collectSeries(parseExposition(await response.text()));
    } catch (error) {
      this.warnOnce(`scrape:${String(error)}`, `Could not scrape ${this.source.scrapeUrl}: ${String(error)}`);
      return null;
    }
  }

  private sanitizeDimensions(metricName: string, labels: Record<string, string>): Record<string, string> | null {
    const dimensions: Record<string, string> = {};
    for (const [key, value] of Object.entries(labels)) {
      if (!value || key === 'projectId') continue; // the API stamps projectId itself
      if (key.startsWith(RESERVED_PREFIX)) {
        this.warnOnce(`label:${key}`, `Dropping label "${key}": label names starting with forte_ are reserved.`);
        continue;
      }
      if (key.length > MAX_DIMENSION_KEY_LENGTH || !DIMENSION_KEY.test(key)) {
        this.warnOnce(`label:${key}`, `Dropping label "${key}": names must match [a-zA-Z_][a-zA-Z0-9_]* and be at most 64 characters.`);
        continue;
      }
      dimensions[key] = value.replace(CONTROL_CHARS, ' ').slice(0, MAX_DIMENSION_VALUE_LENGTH);
    }
    if (this.serviceId) dimensions.serviceId = this.serviceId;
    if (Object.keys(dimensions).length > MAX_DIMENSIONS) {
      this.warnOnce(`dims:${metricName}`, `Skipping series of ${metricName} with more than ${MAX_DIMENSIONS} labels.`);
      return null;
    }
    return dimensions;
  }

  private async buildBatches(collected: CollectedSeries[]): Promise<PendingBatch[]> {
    const timestamp = new Date().toISOString();
    const seenKeys = new Set<string>();
    const batches: PendingBatch[] = [];
    let jsonSeries: string[] = [];
    let bytes = 0;
    let updates = new Map<string, Baseline>();

    const finishBatch = async () => {
      if (jsonSeries.length === 0) return;
      batches.push({
        idempotencyKey: randomUUID(),
        createdAt: Date.now(),
        seriesCount: jsonSeries.length,
        body: await gzipAsync(`{"series":[${jsonSeries.join(',')}]}`),
        baselineUpdates: updates,
      });
      jsonSeries = [];
      bytes = 0;
      updates = new Map();
    };

    for (const series of collected) {
      const { metricName } = series;
      if (metricName.startsWith(RESERVED_PREFIX)) {
        this.warnOnce(`name:${metricName}`, `Skipping ${metricName}: metric names starting with forte_ are reserved.`);
        continue;
      }
      if (metricName.length > MAX_METRIC_NAME_LENGTH || !METRIC_NAME.test(metricName)) {
        this.warnOnce(`name:${metricName}`, `Skipping ${metricName}: metric names must be at most 200 characters.`);
        continue;
      }
      const dimensions = this.sanitizeDimensions(metricName, series.dimensions);
      if (!dimensions) continue;

      const key = seriesKey(metricName, dimensions);
      if (seenKeys.has(key)) continue; // labels dropped above can collapse two series into one
      seenKeys.add(key);

      const { datapoint, nextBaseline } = measureSeries(series, this.baselines.get(key));
      if (!datapoint) {
        // Nothing goes out, so there is no acknowledgement to wait for. A metric reset to zero must still lower
        // its baseline, or the next increase would be measured from the old total.
        if (nextBaseline !== undefined) this.baselines.set(key, nextBaseline);
        continue;
      }

      const json = JSON.stringify({ metricName, dimensions, datapoints: [{ timestamp, ...datapoint }] });
      const size = Buffer.byteLength(json);
      if (jsonSeries.length >= MAX_SERIES_PER_BATCH || bytes + size > MAX_BATCH_BYTES) await finishBatch();
      jsonSeries.push(json);
      bytes += size + 1;
      // In the same batch as the datapoint, so the baseline moves only when Forte has these increments.
      if (nextBaseline !== undefined) updates.set(key, nextBaseline);
    }
    await finishBatch();

    // Nothing is pending here, so baselines of series that disappeared can go.
    for (const key of this.baselines.keys()) {
      if (!seenKeys.has(key)) this.baselines.delete(key);
    }
    return batches;
  }

  private async sendBatch(batch: PendingBatch): Promise<SendResult> {
    let response: Response;
    try {
      response = await fetch(this.endpoint, {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${this.apiToken}`,
          'Content-Type': 'application/json',
          'Content-Encoding': 'gzip',
          'Idempotency-Key': batch.idempotencyKey,
        },
        body: batch.body,
        signal: AbortSignal.timeout(PUSH_TIMEOUT_MS),
      });
    } catch (error) {
      this.noteFailure(String(error));
      return 'retry';
    }
    const text = await response.text().catch(() => '');

    if (response.ok) {
      if (this.failing) {
        this.failing = false;
        this.logger.info('Metrics push recovered.');
      }
      this.logRejections(text);
      return 'done';
    }
    // 409: an earlier attempt at this batch is still being processed, so the outcome isn't known yet.
    if (response.status === 409 || response.status === 429 || response.status >= 500) {
      this.noteFailure(`HTTP ${response.status}`);
      return 'retry';
    }

    let errorCode: string | undefined;
    try {
      errorCode = JSON.parse(text).errorCode;
    } catch {
      // not JSON
    }
    if (response.status === 400 && errorCode === 'FORTE_METRICS_ACCESS_REQUIRED') {
      this.logger.warn(
        'Metrics push is off: this account does not have Forte Metrics access. Request access in the Forte console.',
      );
      return 'disabled';
    }
    this.warnOnce(
      `http:${response.status}:${errorCode}`,
      `Forte rejected a metrics batch (HTTP ${response.status}${errorCode ? `, ${errorCode}` : ''}); dropping it.`,
    );
    return 'done';
  }

  private noteFailure(reason: string): void {
    // Log the first failure of a streak only; the batch is retried on every flush.
    if (this.failing) return;
    this.failing = true;
    this.logger.warn(`Metrics push failed (${reason}); will retry on the next flush.`);
  }

  private logRejections(text: string): void {
    let rejected: Array<{ metricName?: string; reason?: string; message?: string }> = [];
    try {
      rejected = JSON.parse(text).rejectedSeries ?? [];
    } catch {
      return;
    }
    for (const r of rejected) {
      this.warnOnce(`rejected:${r.metricName}:${r.reason}`, `Forte rejected series of ${r.metricName} (${r.reason}): ${r.message}`);
    }
  }
}

function seriesKey(metricName: string, dimensions: Record<string, string>): string {
  const sorted = Object.keys(dimensions)
    .sort()
    .map((k) => [k, dimensions[k]]);
  return `${metricName}|${JSON.stringify(sorted)}`;
}

/** Works out what a series gained since `baseline`, the totals Forte last acknowledged for it. */
function measureSeries(series: CollectedSeries, baseline: Baseline | undefined): Measurement {
  if (series.kind === 'gauge') return { datapoint: { value: series.value } };
  if (series.kind === 'distribution') {
    const acknowledged = typeof baseline === 'object' ? baseline : undefined;
    return { datapoint: summarizeIncrease(series.totals, acknowledged), nextBaseline: series.totals };
  }
  const acknowledged = typeof baseline === 'number' ? baseline : undefined;
  // A lower total means the process restarted; everything counted since then is new.
  const increase = acknowledged === undefined || series.value < acknowledged ? series.value : series.value - acknowledged;
  if (increase < 0) return { datapoint: null };
  // An idle counter sends nothing, like the Forte SDK meter: a zero adds a stored datapoint and skews Average and Count.
  if (increase === 0) return { datapoint: null, nextBaseline: series.value };
  return { datapoint: { value: increase }, nextBaseline: series.value };
}

// Process-wide shutdown hooks, shared by every running exporter and installed only while one exists.
const activeExporters = new Set<Exporter>();
let sigtermHandled = false;
let beforeExitHandled = false;

function flushAllWithTimeout(): Promise<void> {
  return new Promise((resolve) => {
    const timer = setTimeout(resolve, SHUTDOWN_FLUSH_TIMEOUT_MS);
    void Promise.all([...activeExporters].map((e) => e.flush())).then(() => {
      clearTimeout(timer);
      resolve();
    });
  });
}

function onSigterm(): void {
  if (sigtermHandled) return;
  sigtermHandled = true;
  void flushAllWithTimeout().then(() => {
    // Our listener replaced Node's default exit-on-SIGTERM. If nobody else handles it, restore that.
    if (process.listeners('SIGTERM').every((listener) => listener === onSigterm)) {
      removeShutdownHooks();
      process.kill(process.pid, 'SIGTERM');
    }
  });
}

function onBeforeExit(): void {
  // The flush itself schedules work, which fires beforeExit again when it ends; flush only once.
  if (beforeExitHandled) return;
  beforeExitHandled = true;
  void flushAllWithTimeout();
}

function removeShutdownHooks(): void {
  process.removeListener('SIGTERM', onSigterm);
  process.removeListener('beforeExit', onBeforeExit);
}

function registerExporter(exporter: Exporter): void {
  if (activeExporters.size === 0) {
    process.on('SIGTERM', onSigterm);
    process.on('beforeExit', onBeforeExit);
  }
  activeExporters.add(exporter);
}

function unregisterExporter(exporter: Exporter): void {
  if (activeExporters.delete(exporter) && activeExporters.size === 0 && !sigtermHandled) removeShutdownHooks();
}

function isTruthyFlag(value: string | undefined): boolean {
  return value === '1' || value?.toLowerCase() === 'true';
}

/**
 * Starts pushing Prometheus metrics to Forte Metrics. Outside Forte (no token or project id) it logs one line
 * and returns an exporter that does nothing.
 */
export function startForteMetrics(options: ForteMetricsOptions): ForteMetricsExporter {
  const { registry, scrapeUrl } = options;
  if (!registry === !scrapeUrl) {
    throw new Error('startForteMetrics needs exactly one of `registry` or `scrapeUrl`.');
  }
  const logger = options.logger ?? consoleLogger;
  const env = process.env;
  const apiToken = options.apiToken ?? env.FORTE_API_TOKEN;
  const projectId = options.projectId ?? env.FORTE_PROJECT_ID;

  let offReason: string | undefined;
  if (options.enabled === false) offReason = 'disabled by the enabled option';
  else if (isTruthyFlag(env.FORTE_METRICS_DISABLED)) offReason = 'FORTE_METRICS_DISABLED is set';
  else if (!apiToken) offReason = 'FORTE_API_TOKEN is not set (not running on Forte)';
  else if (!projectId) offReason = 'FORTE_PROJECT_ID is not set (not running on Forte)';
  if (offReason || !apiToken || !projectId) {
    logger.info(`Metrics push is off: ${offReason}.`);
    return noopExporter;
  }

  const apiUrl = (options.apiUrl ?? env.FORTE_API_URL ?? DEFAULT_API_URL).replace(/\/+$/, '');
  const interval = Number.isFinite(options.flushIntervalMs)
    ? Math.min(MAX_FLUSH_INTERVAL_MS, Math.max(MIN_FLUSH_INTERVAL_MS, options.flushIntervalMs!))
    : DEFAULT_FLUSH_INTERVAL_MS;
  const exporter = new Exporter(
    registry ? { registry } : { scrapeUrl: scrapeUrl! },
    `${apiUrl}/api/v1/projects/${encodeURIComponent(projectId)}/metric-data`,
    apiToken,
    options.serviceId ?? env.FORTE_SERVICE_ID,
    interval,
    logger,
  );
  registerExporter(exporter);
  logger.info(`Pushing metrics to Forte every ${interval / 1000}s.`);
  return exporter;
}
