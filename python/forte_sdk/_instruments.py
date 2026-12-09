"""Counter, gauge and histogram instruments returned by ForteClient.meter, plus their input validation."""

from __future__ import annotations

import math
import numbers
import re
from typing import TYPE_CHECKING, Mapping, Optional, Sequence, Tuple

if TYPE_CHECKING:
    from forte_sdk._meter import Meter

DimensionKey = Tuple[Tuple[str, str], ...]
Dimensions = Optional[Mapping[str, object]]

# Suits values in milliseconds.
DEFAULT_BUCKETS: Tuple[float, ...] = (5, 10, 25, 50, 100, 250, 500, 1000, 2500, 5000, 10000)
MAX_DIMENSIONS = 20
# A datapoint holds at most 100 distribution entries: one per bound, plus one for values above the highest bound.
MAX_BUCKET_BOUNDS = 99

_METRIC_NAME = re.compile(r"[a-zA-Z_:][a-zA-Z0-9_:]*")
_DIMENSION_KEY = re.compile(r"[a-zA-Z_][a-zA-Z0-9_]*")
_MAX_METRIC_NAME_LENGTH = 200
_MAX_DIMENSION_KEY_LENGTH = 64
# The server measures values in UTF-16 code units (Java String.length()).
_MAX_DIMENSION_VALUE_UTF16_BYTES = 256 * 2
_RESERVED_DIMENSION_KEYS = frozenset({"projectId", "serviceId", "webAppId", "databaseId"})
_RESERVED_PREFIX = "forte_"
# Matches Java's Character.isISOControl, which is what the server rejects.
_CONTROL_CHARS = re.compile("[\x00-\x1f\x7f-\x9f]")


def validate_metric_name(name: str) -> None:
    if not isinstance(name, str) or len(name) > _MAX_METRIC_NAME_LENGTH or not _METRIC_NAME.fullmatch(name):
        raise ValueError(
            f"Invalid metric name {name!r}: use [a-zA-Z_:][a-zA-Z0-9_:]*, "
            f"at most {_MAX_METRIC_NAME_LENGTH} characters"
        )
    if name.startswith(_RESERVED_PREFIX):
        raise ValueError(f"Invalid metric name {name!r}: the forte_ prefix is reserved for built-in metrics")


def validate_buckets(buckets: Sequence[float]) -> Tuple[float, ...]:
    bounds = tuple(float(_require_number(b)) for b in buckets)
    if any(not math.isfinite(b) for b in bounds) or any(a >= b for a, b in zip(bounds, bounds[1:])):
        raise ValueError("Histogram buckets must be finite, unique and sorted ascending")
    if len(bounds) > MAX_BUCKET_BOUNDS:
        raise ValueError(f"A histogram can have at most {MAX_BUCKET_BOUNDS} bucket bounds, got {len(bounds)}")
    return bounds


def normalize_dimensions(dimensions: Dimensions, max_dimensions: int) -> DimensionKey:
    if not dimensions:
        return ()
    result = {}
    for key, value in dimensions.items():
        if (
            not isinstance(key, str)
            or len(key) > _MAX_DIMENSION_KEY_LENGTH
            or not _DIMENSION_KEY.fullmatch(key)
        ):
            raise ValueError(f"Invalid dimension key {key!r}: use [a-zA-Z_][a-zA-Z0-9_]*, at most 64 characters")
        if key in _RESERVED_DIMENSION_KEYS or key.startswith(_RESERVED_PREFIX):
            raise ValueError(f"Dimension key {key!r} is reserved")
        if value is None:
            continue
        text = _CONTROL_CHARS.sub(" ", value if isinstance(value, str) else str(value))
        if len(text) > 128:  # only a string this long can exceed 256 UTF-16 code units
            encoded = text.encode("utf-16-le")
            if len(encoded) > _MAX_DIMENSION_VALUE_UTF16_BYTES:
                # "ignore" drops a surrogate pair split by the cut.
                text = encoded[:_MAX_DIMENSION_VALUE_UTF16_BYTES].decode("utf-16-le", errors="ignore")
        if text:
            result[key] = text
    if len(result) > max_dimensions:
        raise ValueError(f"A series can have at most {max_dimensions} dimensions here, got {len(result)}")
    return tuple(sorted(result.items()))


def _require_number(value: object) -> float:
    if isinstance(value, bool) or not isinstance(value, numbers.Real):
        raise TypeError(f"Metric values must be numbers, got {type(value).__name__}")
    return float(value)


def require_finite(value: object, non_negative: bool = False) -> float:
    number = _require_number(value)
    if not math.isfinite(number) or (non_negative and number < 0):
        raise ValueError(f"Metric value must be finite{' and at least 0' if non_negative else ''}, got {value!r}")
    return number


class Counter:
    """A count that only goes up. Each push sends the increase since the previous push."""

    def __init__(self, meter: Meter, name: str) -> None:
        self.name = name
        self._meter = meter

    def inc(self, value: float = 1, dimensions: Dimensions = None) -> None:
        self._meter._record(self, require_finite(value, non_negative=True), dimensions)


class Gauge:
    """A value that goes up and down. Each push sends the last value set for every series."""

    def __init__(self, meter: Meter, name: str) -> None:
        self.name = name
        self._meter = meter

    def set(self, value: float, dimensions: Dimensions = None) -> None:
        self._meter._record(self, require_finite(value), dimensions)


class Histogram:
    """A distribution of observed values, such as request durations, counted into buckets.

    Each push sends one summary of the values observed since the previous push.
    """

    def __init__(self, meter: Meter, name: str, buckets: Tuple[float, ...]) -> None:
        self.name = name
        self.buckets = buckets
        self._meter = meter

    def observe(self, value: float, dimensions: Dimensions = None) -> None:
        self._meter._record(self, require_finite(value), dimensions)
