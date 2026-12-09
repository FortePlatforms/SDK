import { Configuration } from './generated/runtime';
import { ProjectsServerApi } from './generated/apis/ProjectsServerApi';
import { ProjectMetricsServerApi } from './generated/apis/ProjectMetricsServerApi';
import { UsersServerApi } from './generated/apis/UsersServerApi';
import { withRetries } from './transport';
import { ForteMeter } from './meter';
import type { ForteMeterOptions } from './meter';

// TODO(auth-sdk): Add a high-level authentication orchestrator/UI-neutral state machine for sign-up, contact
// verification, MFA challenge/enrollment, recovery, and session renewal. Keep the generated endpoint clients available
// as the low-level escape hatch.

declare var process: { env: Record<string, string | undefined> } | undefined;

export * from './generated/models';
export { ForteMeter, DEFAULT_HISTOGRAM_BUCKETS } from './meter';
export type {
  Counter, Gauge, Histogram, HistogramOptions, MetricDimensions, ForteMeterLogger, ForteMeterOptions,
} from './meter';

export interface ForteClientOptions {
  apiToken?: string;
  baseUrl?: string;
  /** Project that `meter` pushes custom metrics to. Defaults to `FORTE_PROJECT_ID`. */
  projectId?: string;
  /** Added to every custom metric series as the `serviceId` dimension. Defaults to `FORTE_SERVICE_ID`. */
  serviceId?: string;
  /** Options for `meter`. */
  meter?: ForteMeterOptions;
}

export class ForteClient {
  public readonly projects: ProjectsServerApi;
  public readonly metrics: ProjectMetricsServerApi;
  public readonly users: UsersServerApi;
  private readonly options: ForteClientOptions;
  private readonly hasApiToken: boolean;
  private meterInstance: ForteMeter | undefined;

  constructor(options: ForteClientOptions = {}) {
    this.options = options;
    // Falls back to FORTE_API_TOKEN env var in Node.js; safe in browsers where process is undefined.
    // No token is OK: in browsers the Forte-User-Session-Token cookie authenticates users.*;
    // in BFFs the caller passes `authorization` per-call to users.*.
    const token = options.apiToken
      ?? (typeof process !== 'undefined' ? process.env?.FORTE_API_TOKEN : undefined);

    this.hasApiToken = !!token;

    const headers: Record<string, string> = {};
    if (token) {
      headers.Authorization = `Bearer ${token}`;
    }

    const config = new Configuration({
      // FORTE_API_URL is an optional override for calling a non-production Forte API.
      basePath: options.baseUrl
        ?? (typeof process !== 'undefined' ? process.env?.FORTE_API_URL : undefined)
        ?? 'https://api.forteplatforms.com',
      headers,
      // Always include credentials so browsers send the Forte-User-Session-Token cookie
      // cross-origin. No-op for Node.js fetch.
      credentials: 'include',
      // Quick automatic retries on network / 5xx failures. Only GET/HEAD and requests carrying an
      // Idempotency-Key (idempotent endpoints) are retried; the same key is reused on every attempt.
      fetchApi: withRetries((input, init) => fetch(input, init)),
    });

    this.projects = new ProjectsServerApi(config);
    this.metrics = new ProjectMetricsServerApi(config);
    this.users = new UsersServerApi(config);
  }

  /** Custom counters, gauges and histograms, pushed to Forte Metrics in the background. Created on first access. */
  get meter(): ForteMeter {
    if (!this.meterInstance) {
      this.meterInstance = new ForteMeter({
        api: this.metrics,
        hasApiToken: this.hasApiToken,
        projectId: this.options.projectId,
        serviceId: this.options.serviceId,
        options: this.options.meter,
      });
    }
    return this.meterInstance;
  }
}
