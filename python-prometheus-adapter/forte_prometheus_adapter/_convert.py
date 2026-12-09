"""Maps Prometheus metric families to Forte series points and datapoints."""

from __future__ import annotations

import math
from dataclasses import dataclass, field
from typing import Any, Callable, Dict, Hashable, Iterable, List, NamedTuple, Optional, Tuple, Union

RESERVED_PREFIX = "forte_"
# Forte accepts at most this many values/counts entries in one datapoint.
MAX_DISTRIBUTION_ENTRIES = 100

_GAUGE = "gauge"
_COUNTER = "counter"
_SUM = "sum"
_COUNT = "count"
_BUCKET = "bucket"


class ValuePoint(NamedTuple):
    metric_name: str
    labels: Dict[str, str]
    value: float
    # True for counters: value is a running total and the exporter sends its increase.
    cumulative: bool


class Totals(NamedTuple):
    """Running totals of one histogram or summary series, as Prometheus exposes them."""

    sum: Optional[float]
    count: Optional[float]
    # (upper bound, cumulative count) sorted by bound, so +Inf is last. Empty for summaries.
    buckets: Tuple[Tuple[float, float], ...]


class DistributionPoint(NamedTuple):
    metric_name: str
    labels: Dict[str, str]
    totals: Totals


Point = Union[ValuePoint, DistributionPoint]

_NO_TOTALS = Totals(None, None, ())


@dataclass
class _DistributionParts:
    """The _sum, _count and _bucket samples of one label set, gathered while reading a family."""

    labels: Dict[str, str]
    sum: Optional[float] = None
    count: Optional[float] = None
    buckets: Dict[float, float] = field(default_factory=dict)


def convert_families(families: Iterable[Any], warn_once: Callable[[Hashable, str], None]) -> List[Point]:
    """Accepts prometheus_client Metric objects from registry.collect() or the exposition parser."""
    family_list = list(families)
    # The text exposition format emits <name>_created as a separate gauge family, so match by name.
    created_names = {
        family.name + "_created"
        for family in family_list
        if family.type in ("counter", "histogram", "summary", "gaugehistogram")
    }
    points: List[Point] = []
    for family in family_list:
        distributions: Dict[Tuple[Tuple[str, str], ...], _DistributionParts] = {}
        for sample in family.samples:
            if sample.name in created_names:
                continue
            value = float(sample.value)
            if not math.isfinite(value):
                continue

            metric_name, role = _classify_sample(family, sample)
            if metric_name.startswith(RESERVED_PREFIX):
                warn_once(
                    ("metric", metric_name),
                    f"Skipping metric {metric_name}: names starting with forte_ are reserved for built-in metrics",
                )
                continue

            labels: Dict[str, str] = {}
            for key, label_value in sample.labels.items():
                if key.startswith(RESERVED_PREFIX):
                    warn_once(("label", key), f"Dropping label {key}: label names starting with forte_ are reserved")
                elif label_value != "":
                    labels[key] = str(label_value)

            if role in (_GAUGE, _COUNTER):
                points.append(ValuePoint(metric_name, labels, value, role == _COUNTER))
                continue
            # A histogram is one series per label set, so `le` selects a bucket instead of a series.
            upper_bound = _parse_upper_bound(labels.pop("le")) if role == _BUCKET else None
            parts = distributions.setdefault(tuple(sorted(labels.items())), _DistributionParts(labels))
            if role == _SUM:
                parts.sum = value
            elif role == _COUNT:
                parts.count = value
            elif upper_bound is not None:
                parts.buckets[upper_bound] = value
        for parts in distributions.values():
            totals = Totals(parts.sum, parts.count, tuple(sorted(parts.buckets.items())))
            points.append(DistributionPoint(family.name, parts.labels, totals))
    return points


def _classify_sample(family: Any, sample: Any) -> Tuple[str, str]:
    """Returns the Forte metric name a sample belongs to and the role it plays there."""
    base = family.name
    if family.type == "counter":
        return sample.name, _COUNTER
    if family.type in ("histogram", "summary"):
        if sample.name == base + "_sum":
            return base, _SUM
        if sample.name == base + "_count":
            return base, _COUNT
        if family.type == "histogram" and sample.name == base + "_bucket" and sample.labels.get("le"):
            return base, _BUCKET
        if family.type == "summary" and sample.name == base and "quantile" in sample.labels:
            # The family name carries the sum and count, so precomputed quantiles get their own metric.
            return base + "_quantile", _GAUGE
    # gauge, info, stateset, unknown, gaugehistogram
    return sample.name, _GAUGE


def _parse_upper_bound(le: str) -> Optional[float]:
    try:
        bound = float(le)
    except ValueError:
        return None
    return bound if math.isfinite(bound) or bound == math.inf else None


def get_increase(current: float, previous: Optional[float]) -> float:
    """Increase of a counter's running total since the previous reading."""
    if previous is not None and current >= previous:
        return current - previous
    # current < previous means the counter reset, so the current value is the increase.
    return max(current, 0.0)


def create_distribution_datapoint(current: Totals, previous: Optional[Totals]) -> Optional[Dict[str, Any]]:
    """Summarizes the observations made between two readings, or returns None when there were none."""
    if previous is None or _was_reset(current, previous):
        previous = _NO_TOTALS
    count = _get_count_increase(current, previous)
    if count <= 0:
        return None
    entries = _count_observations_per_bound(current, previous)
    if current.sum is not None:
        total = current.sum - (previous.sum or 0.0)
    elif entries:
        # No usable _sum sample: estimate it from the bucket bounds.
        total = sum(bound * observations for bound, observations in entries)
    else:
        return None
    datapoint: Dict[str, Any] = {"sum": total, "count": count}
    if entries and len(entries) <= MAX_DISTRIBUTION_ENTRIES:
        datapoint["values"] = [bound for bound, _ in entries]
        datapoint["counts"] = [observations for _, observations in entries]
    return datapoint


def _was_reset(current: Totals, previous: Totals) -> bool:
    # Counts only grow, so a drop means the source started over (e.g. a scraped process restarted).
    if current.count is not None and previous.count is not None and current.count < previous.count:
        return True
    previous_buckets = dict(previous.buckets)
    return any(cumulative < previous_buckets.get(bound, 0.0) for bound, cumulative in current.buckets)


def _get_count_increase(current: Totals, previous: Totals) -> int:
    if current.count is not None:
        return round(current.count - (previous.count or 0.0))
    if not current.buckets:
        return 0
    # No _count sample: the highest bucket (+Inf) is cumulative over every observation.
    bound, cumulative = current.buckets[-1]
    return round(cumulative - dict(previous.buckets).get(bound, 0.0))


def _count_observations_per_bound(current: Totals, previous: Totals) -> List[Tuple[float, int]]:
    """New observations per finite upper bound, turning Prometheus' cumulative buckets into separate ones."""
    previous_buckets = dict(previous.buckets)
    bounds: List[float] = []
    counts: List[int] = []
    increase_below = 0.0
    for bound, cumulative in current.buckets:
        increase = cumulative - previous_buckets.get(bound, 0.0)
        observations = max(0, round(increase - increase_below))
        increase_below = increase
        if bound != math.inf:
            bounds.append(bound)
            counts.append(observations)
        elif counts:
            # +Inf has no value to report, so its observations count at the highest finite bound.
            counts[-1] += observations
    return [(bound, observations) for bound, observations in zip(bounds, counts) if observations > 0]
