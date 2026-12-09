import type { FamilyType, MetricFamily, Sample } from './exposition';

/** The shape prom-client's `Registry.getMetricsAsJSON()` returns; typed structurally so prom-client stays optional. */
export interface RegistryMetricJSON {
  name: string;
  type: string;
  values: Array<{
    value: number;
    labels?: Record<string, string | number | undefined>;
    metricName?: string;
  }>;
}

export interface PromRegistryLike {
  getMetricsAsJSON(): Promise<RegistryMetricJSON[]> | RegistryMetricJSON[];
}

/** Running totals of one histogram or summary label set, as Prometheus exposes them. */
export interface DistributionTotals {
  sum?: number;
  count?: number;
  /** Cumulative observation count per bucket upper bound (`le`), +Inf included. Empty for summaries. */
  buckets: Map<number, number>;
}

/** The observations a distribution gained between two readings, in the shape of a Forte datapoint. */
export interface DistributionIncrease {
  sum: number;
  count: number;
  values?: number[];
  counts?: number[];
}

/** A gauge sample, or a counter's running total. */
export interface CollectedValue {
  kind: 'gauge' | 'counter';
  metricName: string;
  dimensions: Record<string, string>;
  value: number;
}

/** A histogram or summary label set with its running totals. */
export interface CollectedDistribution {
  kind: 'distribution';
  metricName: string;
  dimensions: Record<string, string>;
  totals: DistributionTotals;
}

export type CollectedSeries = CollectedValue | CollectedDistribution;

// The API accepts at most this many values per datapoint.
const MAX_DISTRIBUTION_VALUES = 100;

function formatLabelValue(key: string, value: string | number): string {
  if (typeof value === 'number' && key === 'le' && value === Infinity) return '+Inf';
  return String(value);
}

export function convertRegistryJson(metrics: RegistryMetricJSON[]): MetricFamily[] {
  return metrics.map((metric) => ({
    name: metric.name,
    type: (['counter', 'gauge', 'histogram', 'summary'].includes(metric.type) ? metric.type : 'untyped') as FamilyType,
    samples: metric.values.map((v): Sample => {
      const labels: Record<string, string> = {};
      for (const [key, value] of Object.entries(v.labels ?? {})) {
        if (value !== undefined) labels[key] = formatLabelValue(key, value);
      }
      return { name: v.metricName ?? metric.name, labels, value: v.value };
    }),
  }));
}

function parseUpperBound(le: string | undefined): number {
  if (le === '+Inf') return Infinity;
  return le ? Number(le) : NaN;
}

/**
 * Folds a histogram or summary family into one distribution per label set. A summary's quantiles can't be merged
 * into it, so they go out as plain values under `<family>_quantile`.
 */
function collectDistributionFamily(family: MetricFamily): CollectedSeries[] {
  const distributions = new Map<string, CollectedDistribution>();
  const quantiles: CollectedValue[] = [];

  const getTotals = (labels: Record<string, string>): DistributionTotals => {
    const key = JSON.stringify(Object.entries(labels).sort());
    let distribution = distributions.get(key);
    if (!distribution) {
      distribution = { kind: 'distribution', metricName: family.name, dimensions: labels, totals: { buckets: new Map() } };
      distributions.set(key, distribution);
    }
    return distribution.totals;
  };

  for (const { name, labels, value } of family.samples) {
    if (!Number.isFinite(value) || name.endsWith('_created')) continue;
    if (name === `${family.name}_sum`) {
      getTotals(labels).sum = value;
    } else if (name === `${family.name}_count`) {
      getTotals(labels).count = value;
    } else if (family.type === 'histogram' && name === `${family.name}_bucket`) {
      const { le, ...seriesLabels } = labels;
      const upperBound = parseUpperBound(le);
      if (!Number.isNaN(upperBound)) getTotals(seriesLabels).buckets.set(upperBound, value);
    } else if (family.type === 'summary') {
      const metricName = name === family.name ? `${family.name}_quantile` : name;
      quantiles.push({ kind: 'gauge', metricName, dimensions: labels, value });
    }
  }
  return [...distributions.values(), ...quantiles];
}

/** Flattens families into the series Forte receives. Non-finite values (NaN, ±Inf) are skipped: the API rejects them. */
export function collectSeries(families: MetricFamily[]): CollectedSeries[] {
  const out: CollectedSeries[] = [];
  for (const family of families) {
    if (family.type === 'histogram' || family.type === 'summary') {
      out.push(...collectDistributionFamily(family));
      continue;
    }
    const kind = family.type === 'counter' ? 'counter' : 'gauge';
    for (const sample of family.samples) {
      if (!Number.isFinite(sample.value) || sample.name.endsWith('_created')) continue;
      out.push({ kind, metricName: sample.name, dimensions: sample.labels, value: sample.value });
    }
  }
  return out;
}

/** True when a running total went down, which only happens after the metric was reset. */
function hasReset(current: DistributionTotals, baseline: DistributionTotals): boolean {
  // The sum is left out: negative observations lower it without a reset.
  if (current.count !== undefined && baseline.count !== undefined && current.count < baseline.count) return true;
  for (const [upperBound, cumulativeCount] of current.buckets) {
    if (cumulativeCount < (baseline.buckets.get(upperBound) ?? 0)) return true;
  }
  return false;
}

function toObservationCount(increase: number): number {
  return Math.max(0, Math.round(increase));
}

/**
 * Turns cumulative bucket totals into `[upperBound, observations]` pairs for the buckets that gained observations.
 * Observations above the highest finite bound have no value of their own, so they are counted at that bound.
 */
function countBucketObservations(
  current: DistributionTotals,
  baseline: DistributionTotals | undefined,
  count: number,
): Array<[number, number]> {
  const finiteBuckets = [...current.buckets].filter(([upperBound]) => Number.isFinite(upperBound)).sort((a, b) => a[0] - b[0]);
  if (finiteBuckets.length === 0) return [];

  const observations: Array<[number, number]> = [];
  let lowerBucketsIncrease = 0;
  for (const [upperBound, cumulativeCount] of finiteBuckets) {
    const increase = cumulativeCount - (baseline?.buckets.get(upperBound) ?? 0);
    observations.push([upperBound, toObservationCount(increase - lowerBucketsIncrease)]);
    lowerBucketsIncrease = increase;
  }
  observations[observations.length - 1][1] += toObservationCount(count - lowerBucketsIncrease);
  return observations.filter(([, observed]) => observed > 0);
}

/**
 * Summarizes the observations recorded since `baseline` (the totals Forte last acknowledged). Returns null when
 * there is nothing to send: no new observations, or totals too incomplete to state a count or a sum.
 */
export function summarizeIncrease(
  current: DistributionTotals,
  baseline: DistributionTotals | undefined,
): DistributionIncrease | null {
  // After a reset the totals started over from zero, so everything in them is new.
  const since = baseline && !hasReset(current, baseline) ? baseline : undefined;

  // Without `_count`, the +Inf bucket holds the same total.
  const hasCount = current.count !== undefined;
  const cumulativeCount = hasCount ? current.count : current.buckets.get(Infinity);
  if (cumulativeCount === undefined) return null;
  const acknowledgedCount = hasCount ? since?.count : since?.buckets.get(Infinity);
  const count = Math.round(cumulativeCount - (acknowledgedCount ?? 0));
  if (count <= 0) return null;

  const observations = countBucketObservations(current, since, count);
  let sum: number;
  if (current.sum !== undefined) {
    sum = current.sum - (since?.sum ?? 0);
  } else if (observations.length > 0) {
    // Without `_sum`, the bucket bounds give the closest estimate.
    sum = observations.reduce((total, [upperBound, observed]) => total + upperBound * observed, 0);
  } else {
    return null;
  }

  if (observations.length === 0 || observations.length > MAX_DISTRIBUTION_VALUES) return { sum, count };
  return {
    sum,
    count,
    values: observations.map(([upperBound]) => upperBound),
    counts: observations.map(([, observed]) => observed),
  };
}
