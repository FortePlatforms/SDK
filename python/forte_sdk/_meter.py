"""ForteClient.meter: records custom metrics in process and pushes them to Forte Metrics in batches."""

from __future__ import annotations

import atexit
import bisect
import json
import logging
import os
import signal
import threading
import time
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Callable, Dict, Hashable, List, Optional, Sequence, Set, Tuple, TypeVar, Union

from forte_sdk._instruments import (
    DEFAULT_BUCKETS,
    MAX_DIMENSIONS,
    Counter,
    DimensionKey,
    Dimensions,
    Gauge,
    Histogram,
    normalize_dimensions,
    validate_buckets,
    validate_metric_name,
)
from forte_sdk.generated.api import ProjectMetricsServerApi
from forte_sdk.generated.models import CreateProjectMetricDataRequest

MAX_SERIES_PER_BATCH = 2000
# The server keeps at most this many active series per metric and rejects the rest, so more aren't held here.
MAX_SERIES_PER_METRIC = 1000
# The server caps the body at 1 MiB.
MAX_BATCH_BYTES = 900_000
# The server rejects datapoints older than 1 hour, so give up on an unsent batch before that.
MAX_PENDING_AGE_SECONDS = 55 * 60
GAUGE_TTL_SECONDS = 60 * 60
EARLY_FLUSH_DELAY_SECONDS = 1.5
MIN_EARLY_FLUSH_SPACING_SECONDS = 5.0
SHUTDOWN_TIMEOUT_SECONDS = 5.0
BACKGROUND_FLUSH_TIMEOUT_SECONDS = 60.0
HTTP_TIMEOUT_SECONDS = 10.0
ACCESS_REQUIRED_ERROR = "FORTE_METRICS_ACCESS_REQUIRED"

_LOGGER = logging.getLogger("forte_sdk.metrics")

Instrument = Union[Counter, Gauge, Histogram]
InstrumentT = TypeVar("InstrumentT", Counter, Gauge, Histogram)
SeriesKey = Tuple[str, DimensionKey]

_ACCEPTED = "accepted"
_DROPPED = "dropped"
_RETRY = "retry"
_DISABLED = "disabled"


class _HistogramSeries:
    __slots__ = ("instrument", "counts", "sum", "count", "min", "max")

    def __init__(self, instrument: Histogram) -> None:
        self.instrument = instrument
        self.counts = [0] * (len(instrument.buckets) + 1)  # per bucket; the last slot is above every bound
        self.sum = 0.0
        self.count = 0
        self.min = float("inf")
        self.max = float("-inf")


@dataclass
class _Batch:
    idempotency_key: str
    # Never changed after it is built: the server dedupes a retry on the key plus the exact body.
    request: CreateProjectMetricDataRequest
    series_count: int
    created_at: float


class Meter:
    """Creates counters, gauges and histograms, and pushes what they record to Forte Metrics.

    Outside Forte (no API token or project id) every recording call is ignored.
    """

    def __init__(
        self,
        api: ProjectMetricsServerApi,
        project_id: str,
        service_id: Optional[str],
        flush_interval_seconds: float,
        disabled_reason: Optional[str],
    ) -> None:
        self._api = api
        self._project_id = project_id
        self._service_id = service_id
        self._interval = flush_interval_seconds
        self._disabled_reason = disabled_reason
        self._disabled_logged = False
        # The server counts a stamped serviceId toward the dimension limit.
        self._max_dimensions = MAX_DIMENSIONS - (1 if service_id else 0)
        self._instruments: Dict[str, Instrument] = {}
        self._counters: Dict[SeriesKey, float] = {}
        self._gauges: Dict[SeriesKey, Tuple[float, float]] = {}  # value, monotonic time it was set
        self._histograms: Dict[SeriesKey, _HistogramSeries] = {}
        self._series_counts: Dict[str, int] = {}  # metric name -> series held for it in the three dicts above
        self._pending: List[_Batch] = []
        self._warned: Set[Hashable] = set()
        self._flush_failing = False
        self._push_failing = False
        self._recorded_since_flush = False
        self._early_flush_at: Optional[float] = None
        self._next_flush_at = 0.0
        self._last_push_started_at = float("-inf")
        self._last_data_batch_at = float("-inf")
        self._recorded_since_build = False
        self._init_threading()

    def _init_threading(self) -> None:
        self._lock = threading.Lock()  # guards instruments, accumulators and flush scheduling
        self._flush_lock = threading.Lock()  # one push at a time
        self._stop_event = threading.Event()
        self._wake = threading.Event()
        self._thread: Optional[threading.Thread] = None

    def counter(self, name: str) -> Counter:
        return self._get_or_create_instrument(name, Counter, lambda: Counter(self, name))

    def gauge(self, name: str) -> Gauge:
        return self._get_or_create_instrument(name, Gauge, lambda: Gauge(self, name))

    def histogram(self, name: str, buckets: Optional[Sequence[float]] = None) -> Histogram:
        """Bucket upper bounds default to DEFAULT_BUCKETS, which suit milliseconds."""
        bounds = validate_buckets(DEFAULT_BUCKETS if buckets is None else buckets)
        histogram = self._get_or_create_instrument(name, Histogram, lambda: Histogram(self, name, bounds))
        if buckets is not None and histogram.buckets != bounds:
            raise ValueError(f"Histogram {name} already exists with buckets {list(histogram.buckets)}")
        return histogram

    def flush(self, timeout: float = 30.0) -> None:
        """Pushes what has been recorded and waits for the result. Never raises."""
        self._flush(timeout)

    def shutdown(self, timeout: float = SHUTDOWN_TIMEOUT_SECONDS) -> None:
        """Stops the background thread and pushes what is left. Later recording is ignored. Never raises."""
        deadline = time.monotonic() + timeout
        _unregister_meter(self)
        self._stop_event.set()
        self._wake.set()
        thread = self._thread
        if thread is not None and thread is not threading.current_thread():
            thread.join(max(0.0, deadline - time.monotonic()))
        self._flush(max(0.0, deadline - time.monotonic()))

    def _get_or_create_instrument(
        self, name: str, kind: type[InstrumentT], create: Callable[[], InstrumentT]
    ) -> InstrumentT:
        with self._lock:
            existing = self._instruments.get(name)
            if existing is None:
                validate_metric_name(name)
                instrument = create()
                self._instruments[name] = instrument
            elif not isinstance(existing, kind):
                raise ValueError(f"Metric {name} is already a {type(existing).__name__.lower()}")
            else:
                instrument = existing
        if self._disabled_reason is None:
            # Instruments are usually created at import, on the main thread, where a signal handler can be set.
            _install_sigterm_handler()
        return instrument

    def _record(self, instrument: Instrument, value: float, dimensions: Dimensions) -> None:
        key = (instrument.name, normalize_dimensions(dimensions, self._max_dimensions))
        if self._disabled_reason is not None:
            if not self._disabled_logged:
                self._disabled_logged = True
                _LOGGER.info("Forte metrics are off, so recorded values are ignored: %s", self._disabled_reason)
            return
        if self._stop_event.is_set():
            return

        now = time.monotonic()
        wake = False
        start_thread = False
        with self._lock:
            # A metric name belongs to one instrument, so the key is in at most one of these.
            is_new = key not in self._counters and key not in self._gauges and key not in self._histograms
            series_count = self._series_counts.get(instrument.name, 0)
            over_limit = is_new and series_count >= MAX_SERIES_PER_METRIC
            if not over_limit:
                if is_new:
                    self._series_counts[instrument.name] = series_count + 1
                if isinstance(instrument, Counter):
                    self._counters[key] = self._counters.get(key, 0.0) + value
                elif isinstance(instrument, Gauge):
                    self._gauges[key] = (value, now)
                else:
                    series = self._histograms.get(key)
                    if series is None:
                        series = self._histograms[key] = _HistogramSeries(instrument)
                    series.counts[bisect.bisect_left(instrument.buckets, value)] += 1
                    series.sum += value
                    series.count += 1
                    series.min = min(series.min, value)
                    series.max = max(series.max, value)
                self._recorded_since_build = True
                if not self._recorded_since_flush:
                    self._recorded_since_flush = True
                    # After an idle stretch, push soon, before an idle host slows the CPU. Under steady
                    # traffic, and while pushes fail, the interval timer alone pushes.
                    if not self._push_failing and now - self._last_data_batch_at >= self._interval:
                        self._early_flush_at = max(
                            now + EARLY_FLUSH_DELAY_SECONDS,
                            self._last_push_started_at + MIN_EARLY_FLUSH_SPACING_SECONDS,
                        )
                        wake = True
                if self._thread is None:
                    self._next_flush_at = now + self._interval
                    self._thread = threading.Thread(target=self._run, name="forte-metrics-meter", daemon=True)
                    start_thread = True
        if over_limit:
            # Logged outside the lock: a logging handler may itself record a metric.
            self._warn_once(
                ("series-limit", instrument.name),
                f"Metric {instrument.name} has {MAX_SERIES_PER_METRIC} series, the most Forte keeps for one metric. "
                "Values for other dimension combinations are dropped. A dimension with unbounded values, such as "
                "a user or request id, usually causes this.",
            )
        elif start_thread:
            self._thread.start()
            _register_meter(self)
        elif wake:
            self._wake.set()

    def _run(self) -> None:
        while not self._stop_event.is_set() and self._disabled_reason is None:
            try:
                with self._lock:
                    early = self._early_flush_at
                    wake_at = self._next_flush_at if early is None else min(self._next_flush_at, early)
                delay = wake_at - time.monotonic()
                if delay > 0:
                    self._wake.wait(delay)
                    self._wake.clear()
                    continue
                self._flush(BACKGROUND_FLUSH_TIMEOUT_SECONDS)
            except Exception:  # keep the thread alive whatever happens
                time.sleep(1.0)

    def _flush(self, timeout: float) -> None:
        if self._disabled_reason is not None:
            return
        deadline = time.monotonic() + timeout
        with self._lock:
            now = time.monotonic()
            self._next_flush_at = now + self._interval
            self._early_flush_at = None
            self._recorded_since_flush = False
        if not self._flush_lock.acquire(timeout=max(0.0, timeout)):
            return
        try:
            self._flush_locked(deadline)
            if self._flush_failing:
                self._flush_failing = False
                _LOGGER.info("Forte metrics push recovered")
        except Exception as error:  # a failed flush must never reach the app
            if not self._flush_failing:
                self._flush_failing = True
                _LOGGER.warning("Forte metrics flush failed, will keep trying: %r", error)
        finally:
            self._flush_lock.release()

    def _flush_locked(self, deadline: float) -> None:
        now = time.monotonic()
        fresh: List[_Batch] = []
        for batch in self._pending:
            if now - batch.created_at > MAX_PENDING_AGE_SECONDS:
                _LOGGER.warning(
                    "Dropping metric batch %s (%d series): Forte did not accept it within 55 minutes",
                    batch.idempotency_key,
                    batch.series_count,
                )
            else:
                fresh.append(batch)
        self._pending = fresh

        # Resend a failed batch before building a new one; values recorded meanwhile stay in the accumulators.
        if self._pending:
            self._send_pending(deadline)
        if not self._pending and self._disabled_reason is None:
            self._pending = self._build_batches()
            self._send_pending(deadline)

    def _send_pending(self, deadline: float) -> None:
        while self._pending:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return
            # Empty flushes send nothing, so the early-flush spacing counts only real pushes.
            self._last_push_started_at = time.monotonic()
            outcome = self._send_batch(self._pending[0], max(0.5, min(HTTP_TIMEOUT_SECONDS, remaining)))
            if outcome == _RETRY:
                return
            if outcome == _DISABLED:
                self._pending = []
                return
            self._pending.pop(0)

    def _build_batches(self) -> List[_Batch]:
        now = time.monotonic()
        with self._lock:
            counters, self._counters = self._counters, {}
            histograms, self._histograms = self._histograms, {}
            self._gauges = {k: v for k, v in self._gauges.items() if now - v[1] <= GAUGE_TTL_SECONDS}
            gauges = list(self._gauges.items())
            # Counters and histograms start over; the gauges that were kept still hold their series.
            self._series_counts = {}
            for name, _ in self._gauges:
                self._series_counts[name] = self._series_counts.get(name, 0) + 1
            # Resending unchanged gauges doesn't count as activity.
            if self._recorded_since_build:
                self._recorded_since_build = False
                self._last_data_batch_at = now

        timestamp = datetime.now(timezone.utc).isoformat()
        series: List[Dict[str, Any]] = []

        def add_series(name: str, dimensions: DimensionKey, datapoint: Dict[str, Any]) -> None:
            dims = dict(dimensions)
            if self._service_id:
                dims["serviceId"] = self._service_id
            series.append(
                {"metricName": name, "dimensions": dims, "datapoints": [{"timestamp": timestamp, **datapoint}]}
            )

        for (name, dims), delta in counters.items():
            if delta:
                add_series(name, dims, {"value": float(delta)})
        for (name, dims), (value, _) in gauges:
            add_series(name, dims, {"value": float(value)})
        for (name, dims), hist in histograms.items():
            if not hist.count:
                continue
            # The bucket above every bound has no bound to report, so it reports the largest observation,
            # which is in that bucket whenever the bucket isn't empty.
            bounds = hist.instrument.buckets + (hist.max,)
            filled = [(bound, count) for bound, count in zip(bounds, hist.counts) if count]
            add_series(
                name,
                dims,
                {
                    "sum": hist.sum,
                    "count": hist.count,
                    "min": hist.min,
                    "max": hist.max,
                    "values": [bound for bound, _ in filled],
                    "counts": [count for _, count in filled],
                },
            )

        batches: List[_Batch] = []
        parts: List[Dict[str, Any]] = []
        size = 0
        for part in series:
            part_size = len(json.dumps(part)) + 2
            if parts and (len(parts) >= MAX_SERIES_PER_BATCH or size + part_size > MAX_BATCH_BYTES):
                batches.append(_create_batch(parts))
                parts, size = [], 0
            parts.append(part)
            size += part_size
        if parts:
            batches.append(_create_batch(parts))
        return batches

    def _send_batch(self, batch: _Batch, timeout: float) -> str:
        # The raw-response variant keeps an unknown enum in a 2xx body from failing an accepted push.
        # Passing the batch's key stops the generated client from making a new one per call, so the SDK's own
        # quick retries and a later resend from here all send the same key and body.
        try:
            response = self._api.create_project_metric_data_without_preload_content(
                self._project_id,
                batch.request,
                _request_timeout=float(timeout),
                _headers={"Idempotency-Key": batch.idempotency_key},
            )
            status = response.status
        except Exception as error:  # connection errors, timeouts, resets
            self._report_push_failure(f"could not reach Forte ({error!r})")
            return _RETRY
        # The status decides what happens to the batch, so a body that is cut short or isn't JSON can't fail it.
        payload: Any = None
        try:
            payload = json.loads(response.data or b"{}")
        except Exception:
            pass
        # 409: Forte is still processing an earlier attempt of this batch, so resend it later.
        if status in (409, 429) or status >= 500:
            self._report_push_failure(f"Forte returned HTTP {status}")
            return _RETRY
        self._report_push_recovery()

        if 200 <= status < 300:
            # Forte has stored the batch, so a response this SDK can't read must not cause a resend.
            try:
                rejections = payload.get("rejectedSeries") or []
                for rejection in rejections:
                    name = rejection.get("metricName")
                    reason = rejection.get("reason")
                    self._warn_once(
                        ("rejected", name, reason),
                        f"Forte rejected metric {name} ({reason}): {rejection.get('message')}",
                    )
                # The response lists only the first 100 rejections.
                rejected_count = payload.get("rejectedSeriesCount")
                if isinstance(rejected_count, int) and rejected_count > len(rejections):
                    self._warn_once(
                        ("rejected-total",),
                        f"Forte rejected {rejected_count} series in one metric batch; "
                        f"only the first {len(rejections)} are reported",
                    )
            except Exception:
                self._warn_once(
                    ("unreadable-response",),
                    "Forte accepted a metric batch, but its response could not be read, "
                    "so any series it rejected are not reported",
                )
            return _ACCEPTED

        if not isinstance(payload, dict):
            payload = {}
        error_code = payload.get("errorCode")
        if status == 400 and error_code == ACCESS_REQUIRED_ERROR:
            self._disabled_reason = "Forte Metrics is not enabled for this account"
            self._disabled_logged = True
            self._stop_event.set()
            self._wake.set()
            with self._lock:
                self._counters, self._gauges, self._histograms = {}, {}, {}
            _LOGGER.warning(
                "Forte Metrics is not enabled for this account, so metrics are off until the process restarts. "
                "Request Forte Metrics access in the Forte console."
            )
            return _DISABLED
        self._warn_once(
            ("http", status, error_code),
            f"Forte rejected a metric batch with HTTP {status} {error_code or ''}: {payload.get('message') or ''} "
            f"(dropped {batch.series_count} series; later batches are still sent)",
        )
        return _DROPPED

    def _report_push_failure(self, reason: str) -> None:
        if not self._push_failing:
            self._push_failing = True
            _LOGGER.warning("Metric push failed, %s; retrying the same batch on the next flush", reason)

    def _report_push_recovery(self) -> None:
        if self._push_failing:
            self._push_failing = False
            _LOGGER.info("Metric push to Forte recovered")

    def _warn_once(self, key: Hashable, message: str) -> None:
        if key not in self._warned:
            self._warned.add(key)
            _LOGGER.warning(message)

    def _reset_after_fork(self) -> None:
        # Threads and locks don't survive fork(). Values recorded before the fork belong to the parent,
        # which pushes them; the child starts empty and restarts its thread on its first record.
        self._init_threading()
        self._counters, self._gauges, self._histograms, self._pending = {}, {}, {}, []
        self._series_counts = {}
        self._recorded_since_build = False
        self._recorded_since_flush = False
        self._early_flush_at = None


def create_meter(
    api: ProjectMetricsServerApi,
    api_token: Optional[str],
    project_id: Optional[str],
    service_id: Optional[str],
    enabled: Optional[bool],
    flush_interval_seconds: float,
) -> Meter:
    project = project_id or os.environ.get("FORTE_PROJECT_ID")
    reason: Optional[str] = None
    if enabled is False:
        reason = "metrics_enabled=False was passed"
    elif enabled is None and os.environ.get("FORTE_METRICS_DISABLED", "").strip().lower() in ("1", "true"):
        reason = "FORTE_METRICS_DISABLED is set"
    elif not api_token:
        reason = "FORTE_API_TOKEN is not set"
    elif not project:
        reason = "FORTE_PROJECT_ID is not set"
    return Meter(
        api=api,
        project_id=project or "",
        service_id=service_id or os.environ.get("FORTE_SERVICE_ID") or None,
        flush_interval_seconds=max(5.0, min(60.0, float(flush_interval_seconds))),
        disabled_reason=reason,
    )


def _create_batch(parts: List[Dict[str, Any]]) -> _Batch:
    # Not from_dict: it marks every unused datapoint field as set, and each would be sent as an explicit null.
    request = CreateProjectMetricDataRequest.model_validate({"series": parts})
    return _Batch(str(uuid.uuid4()), request, len(parts), time.monotonic())


_live_meters: List[Meter] = []
_hooks_lock = threading.Lock()
_process_hooks_registered = False
_sigterm_installed = False
_previous_sigterm: Any = None


def _register_meter(meter: Meter) -> None:
    global _process_hooks_registered
    with _hooks_lock:
        if meter not in _live_meters:
            _live_meters.append(meter)
        if not _process_hooks_registered:
            _process_hooks_registered = True
            atexit.register(_shutdown_all_meters)
            if hasattr(os, "register_at_fork"):
                os.register_at_fork(after_in_child=_reset_meters_after_fork)
    _install_sigterm_handler()


def _unregister_meter(meter: Meter) -> None:
    with _hooks_lock:
        if meter in _live_meters:
            _live_meters.remove(meter)


def _install_sigterm_handler() -> None:
    global _sigterm_installed, _previous_sigterm
    # signal.signal only works from the main thread.
    if _sigterm_installed or threading.current_thread() is not threading.main_thread():
        return
    with _hooks_lock:
        if _sigterm_installed:
            return
        try:
            _previous_sigterm = signal.getsignal(signal.SIGTERM)
            signal.signal(signal.SIGTERM, _handle_sigterm)
            _sigterm_installed = True
        except (AttributeError, OSError, ValueError):
            pass


def _shutdown_all_meters() -> None:
    deadline = time.monotonic() + SHUTDOWN_TIMEOUT_SECONDS
    for meter in list(_live_meters):
        meter.shutdown(max(0.0, deadline - time.monotonic()))


def _handle_sigterm(signum: int, frame: Any) -> None:
    # Flush only: a chained graceful-shutdown handler may keep serving, and atexit does the final shutdown.
    def flush_meters() -> None:
        deadline = time.monotonic() + SHUTDOWN_TIMEOUT_SECONDS
        for meter in list(_live_meters):
            meter.flush(max(0.0, deadline - time.monotonic()))

    # A handler runs on the main thread, which the signal may have interrupted while it held a meter's
    # lock. Flushing on another thread keeps the wait bounded instead of deadlocking on that lock.
    flusher = threading.Thread(target=flush_meters, name="forte-metrics-sigterm-flush", daemon=True)
    flusher.start()
    flusher.join(SHUTDOWN_TIMEOUT_SECONDS)
    previous = _previous_sigterm
    if callable(previous):
        previous(signum, frame)
    elif previous == signal.SIG_IGN:
        return
    else:
        # SIG_DFL, or a handler installed outside Python: terminate as the default action would.
        signal.signal(signal.SIGTERM, signal.SIG_DFL)
        os.kill(os.getpid(), signal.SIGTERM)


def _reset_meters_after_fork() -> None:
    global _hooks_lock
    _hooks_lock = threading.Lock()
    for meter in list(_live_meters):
        meter._reset_after_fork()
