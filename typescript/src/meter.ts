import type { ProjectMetricsServerApi } from './generated/apis/ProjectMetricsServerApi';
import type { CreateProjectMetricDataRequest } from './generated/models/CreateProjectMetricDataRequest';
import type { MetricSeriesData } from './generated/models/MetricSeriesData';
import { ResponseError } from './generated/runtime';

// Node-only members are reached through this declaration, never imported, so browser bundles stay clean.
declare var process: {
  env: Record<string, string | undefined>;
  pid?: number;
  on?(event: string, listener: () => void): void;
  removeListener?(event: string, listener: () => void): void;
  listeners?(event: string): Function[];
  kill?(pid: number, signal: string): void;
} | undefined;

export type MetricDimensions = Record<string, string>;

export interface ForteMeterLogger {
  info(message: string): void;
  warn(message: string): void;
}

export interface ForteMeterOptions {
  /** Defaults to 15000. Clamped to 5000-60000. */
  flushIntervalMs?: number;
  /** Set to false to turn the meter off. `FORTE_METRICS_DISABLED=1` does the same. */
  enabled?: boolean;
  /** Defaults to console. */
  logger?: ForteMeterLogger;
}

export interface HistogramOptions {
  /** Sorted, unique, finite bucket upper bounds, at most 99. The default suits milliseconds. */
  buckets?: number[];
}

export interface Counter {
  /** Adds `value` (default 1, must be finite and at least 0). */
  inc(value?: number, dimensions?: MetricDimensions): void;
}

export interface Gauge {
  set(value: number, dimensions?: MetricDimensions): void;
}

export interface Histogram {
  observe(value: number, dimensions?: MetricDimensions): void;
}

/** Built by ForteClient: the token comes from its own lookup. */
export interface ForteMeterConfig {
  api: ProjectMetricsServerApi;
  hasApiToken: boolean;
  projectId?: string;
  serviceId?: string;
  options?: ForteMeterOptions;
}

export const DEFAULT_HISTOGRAM_BUCKETS = [5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000];

const DEFAULT_FLUSH_INTERVAL_MS = 15_000;
const MIN_FLUSH_INTERVAL_MS = 5_000;
const MAX_FLUSH_INTERVAL_MS = 60_000;
const SOON_FLUSH_DELAY_MS = 1_500;
// Writes are limited to 600 batches per minute per project, across all instances.
const MIN_FLUSH_SPACING_MS = 5_000;
const PUSH_TIMEOUT_MS = 10_000;
const SHUTDOWN_FLUSH_TIMEOUT_MS = 5_000;
// The API rejects datapoints older than 1 hour.
const MAX_PENDING_AGE_MS = 55 * 60_000;
const GAUGE_TTL_MS = 60 * 60_000;
const MAX_SERIES_PER_REQUEST = 2_000;
// The API keeps at most this many active series per metric and rejects the rest, so more aren't held here.
const MAX_SERIES_PER_METRIC = 1_000;
// Well under the API's 1 MiB body limit.
const MAX_REQUEST_BYTES = 900_000;
const MAX_DIMENSIONS = 20;
const MAX_DIMENSION_KEY_LENGTH = 64;
const MAX_DIMENSION_VALUE_LENGTH = 256;
const MAX_METRIC_NAME_LENGTH = 200;
const METRIC_NAME = /^[a-zA-Z_:][a-zA-Z0-9_:]*$/;
const DIMENSION_KEY = /^[a-zA-Z_][a-zA-Z0-9_]*$/;
// Matches Java's Character.isISOControl, which the API rejects.
const CONTROL_CHARS = /[\u0000-\u001f\u007f-\u009f]/g;
const RESERVED_PREFIX = 'forte_';
const RESERVED_DIMENSION_KEYS = ['projectId', 'serviceId', 'webAppId', 'databaseId'];
// A datapoint's distribution holds at most 100 entries: 99 bounds plus the overflow bucket.
const MAX_HISTOGRAM_BOUNDS = 99;

type InstrumentType = 'counter' | 'gauge' | 'histogram';
type SendResult = 'done' | 'retry' | 'disabled';

interface CounterSeries {
  name: string;
  dimensions: MetricDimensions;
  delta: number;
}

interface GaugeSeries {
  name: string;
  dimensions: MetricDimensions;
  value: number;
  updatedAt: number;
}

interface HistogramSeries {
  name: string;
  dimensions: MetricDimensions;
  bounds: number[];
  /** Per-bucket (not cumulative) counts; the last slot is the overflow bucket above the highest bound. */
  bucketCounts: number[];
  sum: number;
  count: number;
  min: number;
  max: number;
}

interface RegisteredInstrument {
  type: InstrumentType;
  instrument: Counter | Gauge | Histogram;
  buckets?: number[];
}

interface PendingRequest {
  createdAt: number;
  /** Sent as `Idempotency-Key` on every attempt, so the API ingests a resent batch only once. */
  idempotencyKey: string;
  /** Never changed after creation: a resend under the same key must have the same bytes. */
  body: CreateProjectMetricDataRequest;
}

const consoleLogger: ForteMeterLogger = {
  info: (message) => console.info(`[forte-metrics] ${message}`),
  warn: (message) => console.warn(`[forte-metrics] ${message}`),
};

const textEncoder = typeof TextEncoder !== 'undefined' ? new TextEncoder() : undefined;

/**
 * Records custom counters, gauges and histograms and pushes them to Forte Metrics in the background. Does nothing
 * without an API token and project id (for example outside Forte or in a browser).
 */
export class ForteMeter {
  private readonly api: ProjectMetricsServerApi;
  private readonly projectId: string | undefined;
  private readonly serviceId: string | undefined;
  private readonly logger: ForteMeterLogger;
  private readonly flushIntervalMs: number;
  private readonly offReason: string | undefined;
  private enabled: boolean;
  private offLogged = false;
  private readonly instruments = new Map<string, RegisteredInstrument>();
  private counters = new Map<string, CounterSeries>();
  private histograms = new Map<string, HistogramSeries>();
  private readonly gauges = new Map<string, GaugeSeries>();
  /** Metric name -> series held for it in the maps above. */
  private readonly seriesCounts = new Map<string, number>();
  private pending: PendingRequest[] = [];
  private readonly warned = new Set<string>();
  private intervalTimer: any;
  private soonTimer: any;
  private started = false;
  private stopped = false;
  private failing = false;
  private recordedSinceBatch = false;
  private lastFlushStartedAt = 0;
  /** Build time of the last batch holding values recorded since the batch before it; 0 before any. */
  private lastRecordedBatchAt = 0;
  private running: Promise<void> | null = null;
  private queued: Promise<void> | null = null;

  constructor(config: ForteMeterConfig) {
    const options = config.options ?? {};
    const env = typeof process !== 'undefined' && process.env ? process.env : undefined;
    this.api = config.api;
    this.logger = options.logger ?? consoleLogger;
    this.projectId = config.projectId ?? env?.FORTE_PROJECT_ID;
    this.serviceId = config.serviceId ?? env?.FORTE_SERVICE_ID;
    this.flushIntervalMs = typeof options.flushIntervalMs === 'number' && isFinite(options.flushIntervalMs)
      ? Math.min(MAX_FLUSH_INTERVAL_MS, Math.max(MIN_FLUSH_INTERVAL_MS, options.flushIntervalMs))
      : DEFAULT_FLUSH_INTERVAL_MS;

    const disabledFlag = env?.FORTE_METRICS_DISABLED?.trim().toLowerCase();
    if (!env) this.offReason = 'not running in Node.js';
    else if (options.enabled === false) this.offReason = 'disabled by the enabled option';
    else if (options.enabled !== true && (disabledFlag === '1' || disabledFlag === 'true')) {
      this.offReason = 'FORTE_METRICS_DISABLED is set';
    }
    else if (!config.hasApiToken) this.offReason = 'FORTE_API_TOKEN is not set (not running on Forte)';
    else if (!this.projectId) this.offReason = 'FORTE_PROJECT_ID is not set (not running on Forte)';
    this.enabled = !this.offReason;
  }

  counter(name: string): Counter {
    const existing = this.getInstrument(name, 'counter');
    if (existing) return existing.instrument as Counter;
    const instrument: Counter = {
      inc: (value = 1, dimensions) => {
        if (typeof value !== 'number' || !isFinite(value) || value < 0) {
          throw new Error(`Counter ${name}: value must be a finite number of at least 0, got ${value}.`);
        }
        const normalized = this.normalizeDimensions(dimensions);
        if (!this.prepareRecord()) return;
        const key = seriesKey(name, normalized);
        const series = this.counters.get(key);
        if (series) series.delta += value;
        else if (this.reserveSeries(name)) this.counters.set(key, { name, dimensions: normalized, delta: value });
      },
    };
    this.instruments.set(name, { type: 'counter', instrument });
    return instrument;
  }

  gauge(name: string): Gauge {
    const existing = this.getInstrument(name, 'gauge');
    if (existing) return existing.instrument as Gauge;
    const instrument: Gauge = {
      set: (value, dimensions) => {
        if (typeof value !== 'number' || !isFinite(value)) {
          throw new Error(`Gauge ${name}: value must be a finite number, got ${value}.`);
        }
        const normalized = this.normalizeDimensions(dimensions);
        if (!this.prepareRecord()) return;
        const key = seriesKey(name, normalized);
        if (!this.gauges.has(key) && !this.reserveSeries(name)) return;
        this.gauges.set(key, { name, dimensions: normalized, value, updatedAt: Date.now() });
      },
    };
    this.instruments.set(name, { type: 'gauge', instrument });
    return instrument;
  }

  /** Default buckets are `DEFAULT_HISTOGRAM_BUCKETS`, which suit milliseconds. */
  histogram(name: string, options: HistogramOptions = {}): Histogram {
    const existing = this.getInstrument(name, 'histogram');
    const buckets = options.buckets ?? DEFAULT_HISTOGRAM_BUCKETS;
    if (buckets.length > MAX_HISTOGRAM_BOUNDS) {
      throw new Error(`Histogram ${name}: at most ${MAX_HISTOGRAM_BOUNDS} buckets are allowed, got ${buckets.length}.`);
    }
    for (let i = 0; i < buckets.length; i++) {
      if (typeof buckets[i] !== 'number' || !isFinite(buckets[i]) || (i > 0 && buckets[i] <= buckets[i - 1])) {
        throw new Error(`Histogram ${name}: buckets must be finite, sorted and unique.`);
      }
    }
    if (existing) {
      if (options.buckets && options.buckets.join(',') !== existing.buckets!.join(',')) {
        throw new Error(`Histogram ${name} already exists with different buckets.`);
      }
      return existing.instrument as Histogram;
    }
    const bounds = buckets.slice();
    const instrument: Histogram = {
      observe: (value, dimensions) => {
        if (typeof value !== 'number' || !isFinite(value)) {
          throw new Error(`Histogram ${name}: value must be a finite number, got ${value}.`);
        }
        const normalized = this.normalizeDimensions(dimensions);
        if (!this.prepareRecord()) return;
        const key = seriesKey(name, normalized);
        let series = this.histograms.get(key);
        if (!series) {
          if (!this.reserveSeries(name)) return;
          const bucketCounts: number[] = [];
          for (let i = 0; i <= bounds.length; i++) bucketCounts.push(0);
          series = { name, dimensions: normalized, bounds, bucketCounts, sum: 0, count: 0, min: value, max: value };
          this.histograms.set(key, series);
        }
        let bucket = 0;
        while (bucket < bounds.length && value > bounds[bucket]) bucket++;
        series.bucketCounts[bucket]++;
        series.sum += value;
        series.count++;
        if (value < series.min) series.min = value;
        if (value > series.max) series.max = value;
      },
    };
    this.instruments.set(name, { type: 'histogram', instrument, buckets: bounds });
    return instrument;
  }

  /** Pushes recorded values now. Never rejects. */
  flush(): Promise<void> {
    if (!this.enabled) return Promise.resolve();
    if (this.queued) return this.queued;
    if (!this.running) {
      // runFlush rejects only if the logger throws; without the catch that would leave every later flush rejected.
      this.running = this.runFlush().catch(() => undefined).then(() => {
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

  /** Stops the timers and pushes one last time. Recording afterwards is ignored. Never rejects. */
  async shutdown(): Promise<void> {
    if (this.stopped) return;
    this.stopped = true;
    this.clearTimers();
    await this.flush();
    this.enabled = false;
    unregisterMeter(this);
  }

  /** Called from the process beforeExit hook. Skips while pushes fail so a dead API can't keep the process alive. */
  flushIfRecorded(): Promise<void> {
    return this.recordedSinceBatch && !this.failing ? this.flush() : Promise.resolve();
  }

  private getInstrument(name: string, type: InstrumentType): RegisteredInstrument | undefined {
    if (typeof name !== 'string' || name.length > MAX_METRIC_NAME_LENGTH || !METRIC_NAME.test(name)) {
      throw new Error(`Invalid metric name "${name}": use [a-zA-Z_:][a-zA-Z0-9_:]*, at most 200 characters.`);
    }
    if (name.indexOf(RESERVED_PREFIX) === 0) {
      throw new Error(`Invalid metric name "${name}": names starting with forte_ are reserved.`);
    }
    const existing = this.instruments.get(name);
    if (existing && existing.type !== type) {
      throw new Error(`Metric ${name} is already a ${existing.type}; it can't also be a ${type}.`);
    }
    return existing;
  }

  private normalizeDimensions(dimensions: MetricDimensions | undefined): MetricDimensions {
    const normalized: MetricDimensions = {};
    let count = 0;
    const keys = dimensions ? Object.keys(dimensions) : [];
    for (let i = 0; i < keys.length; i++) {
      const key = keys[i];
      if (key.length > MAX_DIMENSION_KEY_LENGTH || !DIMENSION_KEY.test(key)) {
        throw new Error(`Invalid dimension key "${key}": use [a-zA-Z_][a-zA-Z0-9_]*, at most 64 characters.`);
      }
      if (RESERVED_DIMENSION_KEYS.indexOf(key) >= 0 || key.indexOf(RESERVED_PREFIX) === 0) {
        throw new Error(`Dimension key "${key}" is reserved.`);
      }
      const raw = dimensions![key];
      const value = raw == null ? '' : String(raw).replace(CONTROL_CHARS, ' ').slice(0, MAX_DIMENSION_VALUE_LENGTH);
      if (!value) continue;
      normalized[key] = value;
      count++;
    }
    if (this.serviceId) {
      normalized.serviceId = this.serviceId;
      count++;
    }
    if (count > MAX_DIMENSIONS) {
      throw new Error(`A series can have at most ${MAX_DIMENSIONS} dimensions, including serviceId.`);
    }
    return normalized;
  }

  /** Returns false when the record should be ignored; otherwise starts the timers and schedules a prompt flush. */
  private prepareRecord(): boolean {
    if (!this.enabled || this.stopped) {
      if (!this.offLogged && this.offReason) {
        this.offLogged = true;
        this.logger.info(`Custom metrics are off: ${this.offReason}.`);
      }
      return false;
    }
    if (!this.started) {
      this.started = true;
      this.intervalTimer = setInterval(() => void this.flush(), this.flushIntervalMs);
      unrefTimer(this.intervalTimer);
      registerMeter(this);
    }
    if (!this.recordedSinceBatch) {
      this.recordedSinceBatch = true;
      // Push early only after an idle stretch (steady traffic rides the interval); while pushes fail, the interval
      // alone retries.
      const idle = Date.now() - this.lastRecordedBatchAt >= this.flushIntervalMs;
      if (idle && !this.failing && !this.soonTimer) {
        const delay = Math.max(SOON_FLUSH_DELAY_MS, this.lastFlushStartedAt + MIN_FLUSH_SPACING_MS - Date.now());
        this.soonTimer = setTimeout(() => {
          this.soonTimer = undefined;
          void this.flush();
        }, delay);
        unrefTimer(this.soonTimer);
      }
    }
    return true;
  }

  /** Counts one more series for the metric, or returns false when the metric is at its limit. */
  private reserveSeries(name: string): boolean {
    const count = this.seriesCounts.get(name) ?? 0;
    if (count >= MAX_SERIES_PER_METRIC) {
      this.warnOnce(
        `series-limit:${name}`,
        `Metric ${name} has ${MAX_SERIES_PER_METRIC} series, the most Forte keeps for one metric. Values for other ` +
          'dimension combinations are dropped. A dimension with unbounded values, such as a user or request id, ' +
          'usually causes this.',
      );
      return false;
    }
    this.seriesCounts.set(name, count + 1);
    return true;
  }

  private clearTimers(): void {
    if (this.intervalTimer) clearInterval(this.intervalTimer);
    if (this.soonTimer) clearTimeout(this.soonTimer);
    this.intervalTimer = undefined;
    this.soonTimer = undefined;
  }

  private warnOnce(key: string, message: string): void {
    if (this.warned.has(key)) return;
    this.warned.add(key);
    this.logger.warn(message);
  }

  private async runFlush(): Promise<void> {
    this.lastFlushStartedAt = Date.now();
    if (this.soonTimer) {
      clearTimeout(this.soonTimer);
      this.soonTimer = undefined;
    }
    try {
      this.dropExpiredRequests();
      // A failed batch is resent unchanged before anything new is built; the API dedups it by its Idempotency-Key.
      if (!(await this.sendPending())) return;
      this.pending = this.buildRequests();
      await this.sendPending();
    } catch (error) {
      this.warnOnce(`flush:${String(error)}`, `Metrics flush failed: ${String(error)}`);
    }
  }

  private dropExpiredRequests(): void {
    const cutoff = Date.now() - MAX_PENDING_AGE_MS;
    if (this.pending.length > 0 && this.pending[0].createdAt < cutoff) {
      this.logger.warn('Dropped metrics that could not be delivered within 55 minutes.');
      this.pending = [];
    }
  }

  /** Returns true when nothing is left pending. */
  private async sendPending(): Promise<boolean> {
    while (this.pending.length > 0) {
      const result = await this.sendRequest(this.pending[0]);
      if (result === 'retry') return false;
      if (result === 'disabled') {
        this.enabled = false;
        this.pending = [];
        this.counters.clear();
        this.histograms.clear();
        this.gauges.clear();
        this.clearTimers();
        unregisterMeter(this);
        return false;
      }
      this.pending.shift();
    }
    return true;
  }

  private buildRequests(): PendingRequest[] {
    const now = Date.now();
    const timestamp = new Date(now);
    const series: MetricSeriesData[] = [];
    const addSeries = (metricName: string, dimensions: MetricDimensions, value: number) => {
      series.push({ metricName, dimensions, datapoints: [{ timestamp, value }] });
    };

    const counters = this.counters;
    const histograms = this.histograms;
    this.counters = new Map();
    this.histograms = new Map();
    // Counters and histograms start over; the gauges kept below still hold their series.
    this.seriesCounts.clear();
    if (this.recordedSinceBatch) this.lastRecordedBatchAt = now;
    this.recordedSinceBatch = false;

    counters.forEach((counter) => {
      if (counter.delta !== 0) addSeries(counter.name, counter.dimensions, counter.delta);
    });
    histograms.forEach((histogram) => {
      if (histogram.count === 0) return;
      const values: number[] = [];
      const counts: number[] = [];
      for (let i = 0; i < histogram.bucketCounts.length; i++) {
        if (histogram.bucketCounts[i] === 0) continue;
        // The overflow bucket has no upper bound (the API takes finite values only), so it reports the exact max.
        values.push(i < histogram.bounds.length ? histogram.bounds[i] : histogram.max);
        counts.push(histogram.bucketCounts[i]);
      }
      const { sum, count, min, max } = histogram;
      series.push({
        metricName: histogram.name,
        dimensions: histogram.dimensions,
        datapoints: [{ timestamp, sum, count, min, max, values, counts }],
      });
    });
    this.gauges.forEach((gauge, key) => {
      if (now - gauge.updatedAt > GAUGE_TTL_MS) {
        this.gauges.delete(key);
        return;
      }
      this.seriesCounts.set(gauge.name, (this.seriesCounts.get(gauge.name) ?? 0) + 1);
      addSeries(gauge.name, gauge.dimensions, gauge.value);
    });

    const requests: PendingRequest[] = [];
    let current: MetricSeriesData[] = [];
    let bytes = 0;
    const finishRequest = () => {
      if (current.length === 0) return;
      requests.push({ createdAt: now, idempotencyKey: createUuid(), body: { series: current } });
      current = [];
      bytes = 0;
    };
    for (let i = 0; i < series.length; i++) {
      const json = JSON.stringify(series[i]);
      const size = (textEncoder ? textEncoder.encode(json).length : json.length * 3) + 1;
      if (current.length >= MAX_SERIES_PER_REQUEST || bytes + size > MAX_REQUEST_BYTES) finishRequest();
      current.push(series[i]);
      bytes += size;
    }
    finishRequest();
    return requests;
  }

  private async sendRequest(request: PendingRequest): Promise<SendResult> {
    const controller = typeof AbortController !== 'undefined' ? new AbortController() : undefined;
    const timeout = controller ? setTimeout(() => controller.abort(), PUSH_TIMEOUT_MS) : undefined;
    try {
      // Replaces the key the client generates per call, so every attempt at this batch carries the same one.
      const response = await this.api.createProjectMetricDataRaw(
        { projectId: this.projectId!, createProjectMetricDataRequest: request.body },
        async ({ init }) => {
          const overrides: RequestInit = { headers: { ...init.headers, 'Idempotency-Key': request.idempotencyKey } };
          if (controller) overrides.signal = controller.signal;
          return overrides;
        },
      );
      if (this.failing) {
        this.failing = false;
        this.logger.info('Metrics push recovered.');
      }
      try {
        const result = await response.value();
        for (let i = 0; i < result.rejectedSeries.length; i++) {
          const rejected = result.rejectedSeries[i];
          this.warnOnce(
            `rejected:${rejected.metricName}:${rejected.reason}`,
            `Forte rejected series of ${rejected.metricName} (${rejected.reason}): ${rejected.message}`,
          );
        }
        // The response lists the first rejections only.
        if (result.rejectedSeriesCount > result.rejectedSeries.length) {
          this.warnOnce(
            'rejected:total',
            `Forte rejected ${result.rejectedSeriesCount} series in one batch; the response lists only the first ` +
              `${result.rejectedSeries.length}.`,
          );
        }
      } catch {
        // Accepted; the body just couldn't be read.
      }
      return 'done';
    } catch (error) {
      if (!(error instanceof ResponseError)) {
        this.noteFailure(String(error));
        return 'retry';
      }
      const status = error.response.status;
      // 409: an earlier attempt at this batch is still being processed, so the outcome isn't known yet.
      if (status === 409 || status === 429 || status >= 500) {
        this.noteFailure(`HTTP ${status}`);
        return 'retry';
      }
      let errorCode: string | undefined;
      try {
        errorCode = JSON.parse(await error.response.text()).errorCode;
      } catch {
        // not JSON
      }
      if (status === 400 && errorCode === 'FORTE_METRICS_ACCESS_REQUIRED') {
        this.logger.warn(
          'Custom metrics are off: this account does not have Forte Metrics access. Request access in the Forte console.',
        );
        return 'disabled';
      }
      this.warnOnce(
        `http:${status}:${errorCode}`,
        `Forte rejected a metrics batch (HTTP ${status}${errorCode ? `, ${errorCode}` : ''}); dropping it.`,
      );
      return 'done';
    } finally {
      if (timeout) clearTimeout(timeout);
    }
  }

  private noteFailure(reason: string): void {
    // Log the first failure of a streak only; the batch is retried on every flush.
    if (this.failing) return;
    this.failing = true;
    this.logger.warn(`Metrics push failed (${reason}); will retry on the next flush.`);
  }
}

function seriesKey(name: string, dimensions: MetricDimensions): string {
  const keys = Object.keys(dimensions).sort();
  return JSON.stringify([name].concat(keys.map((key) => `${key}=${dimensions[key]}`)));
}

function unrefTimer(timer: any): void {
  if (timer && typeof timer.unref === 'function') timer.unref();
}

function createUuid(): string {
  const cryptoApi = typeof crypto !== 'undefined' ? (crypto as any) : undefined;
  if (cryptoApi && typeof cryptoApi.randomUUID === 'function') return cryptoApi.randomUUID();
  const bytes = new Uint8Array(16);
  if (cryptoApi && typeof cryptoApi.getRandomValues === 'function') cryptoApi.getRandomValues(bytes);
  else for (let i = 0; i < 16; i++) bytes[i] = Math.floor(Math.random() * 256);
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  let hex = '';
  for (let i = 0; i < 16; i++) hex += (bytes[i] + 0x100).toString(16).slice(1);
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

// Process-wide exit hooks, shared by every active meter and installed only while one exists.
const activeMeters = new Set<ForteMeter>();
let signalHandled = false;
const onSigterm = () => handleSignal('SIGTERM', onSigterm);
const onSigint = () => handleSignal('SIGINT', onSigint);
const onBeforeExit = () => {
  activeMeters.forEach((meter) => void meter.flushIfRecorded());
};

function handleSignal(signal: string, listener: () => void): void {
  const proc = process!;
  // Our listener replaced Node's default exit on this signal. If nobody else handles it, restore that.
  const exitIfUnhandled = () => {
    if (proc.listeners!(signal).every((l) => l === listener)) {
      removeExitHooks();
      proc.kill!(proc.pid!, signal);
    }
  };
  if (signalHandled) {
    exitIfUnhandled(); // a second signal while flushing exits right away
    return;
  }
  signalHandled = true;
  let done = false;
  const finish = () => {
    if (done) return;
    done = true;
    exitIfUnhandled();
  };
  const timer = setTimeout(finish, SHUTDOWN_FLUSH_TIMEOUT_MS);
  const flushes: Promise<void>[] = [];
  activeMeters.forEach((meter) => flushes.push(meter.flush()));
  void Promise.all(flushes).then(() => {
    clearTimeout(timer);
    finish();
  });
}

function removeExitHooks(): void {
  const proc = process!;
  proc.removeListener!('SIGTERM', onSigterm);
  proc.removeListener!('SIGINT', onSigint);
  proc.removeListener!('beforeExit', onBeforeExit);
}

function registerMeter(meter: ForteMeter): void {
  if (typeof process === 'undefined' || typeof process.on !== 'function') return;
  if (activeMeters.size === 0) {
    process.on('SIGTERM', onSigterm);
    process.on('SIGINT', onSigint);
    process.on('beforeExit', onBeforeExit);
  }
  activeMeters.add(meter);
}

function unregisterMeter(meter: ForteMeter): void {
  if (activeMeters.delete(meter) && activeMeters.size === 0 && !signalHandled) removeExitHooks();
}
