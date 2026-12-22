"""Collects Prometheus metrics and pushes them to the Forte bulk write API."""

from __future__ import annotations

import atexit
import gzip
import json
import logging
import os
import signal
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import Any, Callable, Dict, Hashable, Iterable, List, Optional, Set, Tuple, Union

from ._convert import (
    DistributionPoint,
    Point,
    Totals,
    convert_families,
    create_distribution_datapoint,
    get_increase,
)
from ._middleware import wrap_asgi, wrap_wsgi
from ._version import __version__

DEFAULT_API_URL = "https://api.forteplatforms.com"
MAX_SERIES_PER_BATCH = 2000
# The server caps decompressed JSON at 1 MiB; stay comfortably under it.
MAX_BATCH_BYTES = 1_000_000
# The server rejects datapoints older than 1 hour, so give up on an unsent batch before that.
MAX_PENDING_AGE_SECONDS = 55 * 60
IDLE_FLUSH_DELAY_SECONDS = 1.5
SHUTDOWN_TIMEOUT_SECONDS = 5.0
BACKGROUND_FLUSH_TIMEOUT_SECONDS = 60.0
HTTP_TIMEOUT_SECONDS = 10.0
SCRAPE_TIMEOUT_SECONDS = 5.0
ACCESS_REQUIRED_ERROR = "FORTE_METRICS_ACCESS_REQUIRED"

_LOGGER = logging.getLogger("forte_prometheus_adapter")

SeriesKey = Tuple[str, Tuple[Tuple[str, str], ...]]
# Running total a series' increases are measured from: a counter's value, or a histogram's or summary's totals.
Baseline = Union[float, Totals]

_ACCEPTED = "accepted"
_DROPPED = "dropped"
_RETRY = "retry"
_DISABLED = "disabled"


@dataclass
class _Batch:
    idempotency_key: str
    # Gzipped JSON, encoded once: the server dedupes a retry on the key plus these exact bytes.
    body: bytes
    series_count: int
    created_at: float
    # Running totals this batch's increases run up to; committed once the batch is accepted or dropped.
    baselines: Dict[SeriesKey, Baseline]


class ForteMetricsExporter:
    """Returned by start_forte_metrics. When push is off, every method is a no-op."""

    def __init__(
        self,
        collect: Optional[Callable[[], Iterable[Any]]] = None,
        endpoint: str = "",
        api_token: str = "",
        service_id: Optional[str] = None,
        flush_interval_seconds: float = 15.0,
        logger: Optional[logging.Logger] = None,
    ) -> None:
        self._collect = collect
        self._endpoint = endpoint
        self._api_token = api_token
        self._service_id = service_id
        self._interval = flush_interval_seconds
        self._log = logger or _LOGGER
        self._baselines: Dict[SeriesKey, Baseline] = {}
        self._pending: List[_Batch] = []
        self._warned: Set[Hashable] = set()
        self._disabled = collect is None
        self._flush_failing = False
        self._push_failing = False
        self._idle_flush_at: Optional[float] = None
        self._init_threading()

    def _init_threading(self) -> None:
        self._flush_lock = threading.Lock()
        self._stop_event = threading.Event()
        self._wake = threading.Event()
        self._thread: Optional[threading.Thread] = None

    @property
    def enabled(self) -> bool:
        return not self._disabled

    def flush(self, timeout: float = 30.0) -> None:
        """Pushes now and waits for the result. Never raises."""
        self._flush(timeout, blocking=True)

    def stop(self, timeout: float = SHUTDOWN_TIMEOUT_SECONDS) -> None:
        """Stops the background thread, then pushes what is left. Never raises."""
        deadline = time.monotonic() + timeout
        _unregister_exporter(self)
        self._stop_event.set()
        self._wake.set()
        thread = self._thread
        if thread is not None and thread is not threading.current_thread():
            thread.join(max(0.0, deadline - time.monotonic()))
        self._flush(deadline - time.monotonic(), blocking=True)

    def notify_request_completed(self) -> None:
        """Schedules a flush shortly after the last request, before the platform throttles an idle CPU."""
        if self._disabled or self._stop_event.is_set():
            return
        already_scheduled = self._idle_flush_at is not None
        self._idle_flush_at = time.monotonic() + IDLE_FLUSH_DELAY_SECONDS
        if not already_scheduled:
            self._wake.set()

    def asgi_middleware(self, app: Any) -> Any:
        """Wraps an ASGI app. Also works as `app.add_middleware(exporter.asgi_middleware)` in Starlette/FastAPI."""
        return app if self._disabled else wrap_asgi(app, self.notify_request_completed)

    def wsgi_middleware(self, app: Any) -> Any:
        """Wraps a WSGI app, e.g. `app.wsgi_app = exporter.wsgi_middleware(app.wsgi_app)` in Flask."""
        return app if self._disabled else wrap_wsgi(app, self.notify_request_completed)

    def _start(self) -> None:
        self._thread = threading.Thread(target=self._run, name="forte-metrics-exporter", daemon=True)
        self._thread.start()

    def _restart_in_forked_child(self) -> None:
        # Locks and threads don't survive fork(); baselines do, and stay correct because the
        # child's registry starts from the parent's (already pushed) values.
        was_running = self._thread is not None and not self._stop_event.is_set()
        self._init_threading()
        if was_running and not self._disabled:
            self._start()

    def _run(self) -> None:
        next_flush_at = time.monotonic() + self._interval
        while not self._stop_event.is_set() and not self._disabled:
            try:
                now = time.monotonic()
                idle_flush_at = self._idle_flush_at
                wake_at = next_flush_at if idle_flush_at is None else min(next_flush_at, idle_flush_at)
                if now < wake_at:
                    self._wake.wait(wake_at - now)
                    self._wake.clear()
                    continue
                if idle_flush_at is not None and now >= idle_flush_at:
                    self._idle_flush_at = None
                if now >= next_flush_at:
                    next_flush_at = now + self._interval
                self._flush(BACKGROUND_FLUSH_TIMEOUT_SECONDS, blocking=False)
            except Exception:  # keep the thread alive whatever happens
                time.sleep(1.0)

    def _flush(self, timeout: float, blocking: bool) -> None:
        if self._disabled:
            return
        try:
            acquired = (
                self._flush_lock.acquire(timeout=max(0.0, timeout))
                if blocking
                else self._flush_lock.acquire(blocking=False)
            )
        except Exception:
            return
        if not acquired:
            return
        try:
            self._flush_locked(time.monotonic() + timeout)
            if self._flush_failing:
                self._flush_failing = False
                self._log.info("Forte metrics collection recovered")
        except Exception as error:  # a failed flush must never reach the app
            if not self._flush_failing:
                self._flush_failing = True
                self._log.warning("Forte metrics flush failed, will keep trying: %r", error)
        finally:
            self._flush_lock.release()

    def _flush_locked(self, deadline: float) -> None:
        now = time.monotonic()
        fresh: List[_Batch] = []
        for batch in self._pending:
            if now - batch.created_at > MAX_PENDING_AGE_SECONDS:
                self._baselines.update(batch.baselines)
                self._log.warning(
                    "Dropping metric batch %s (%d series): Forte did not accept it within 55 minutes",
                    batch.idempotency_key,
                    batch.series_count,
                )
            else:
                fresh.append(batch)
        self._pending = fresh

        # New increases (counters and histogram buckets alike) are computed from committed baselines,
        # so building while a batch is still pending would count its increases twice.
        if self._pending:
            self._send_pending(deadline)
        if not self._pending and not self._disabled:
            self._pending = self._build_batches()
            self._send_pending(deadline)

    def _send_pending(self, deadline: float) -> None:
        while self._pending:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                return
            batch = self._pending[0]
            outcome = self._send_batch(batch, max(0.5, min(HTTP_TIMEOUT_SECONDS, remaining)))
            if outcome == _RETRY:
                return
            if outcome == _DISABLED:
                self._pending = []
                return
            self._baselines.update(batch.baselines)
            self._pending.pop(0)

    def _build_batches(self) -> List[_Batch]:
        assert self._collect is not None
        points = convert_families(self._collect(), self._warn_once)
        now = datetime.now(timezone.utc)
        timestamp = now.strftime("%Y-%m-%dT%H:%M:%S.") + f"{now.microsecond // 1000:03d}Z"

        batches: List[_Batch] = []
        seen: Set[SeriesKey] = set()
        parts: List[str] = []
        baselines: Dict[SeriesKey, Baseline] = {}
        size = 0
        for point in points:
            key: SeriesKey = (point.metric_name, tuple(sorted(point.labels.items())))
            if key in seen:
                continue
            seen.add(key)
            datapoint = self._create_datapoint(key, point)
            if datapoint is None:
                continue
            dimensions = dict(point.labels)
            if self._service_id:
                dimensions["serviceId"] = self._service_id
            part = json.dumps(
                {
                    "metricName": point.metric_name,
                    "dimensions": dimensions,
                    "datapoints": [{"timestamp": timestamp, **datapoint}],
                },
                separators=(",", ":"),
            )
            if parts and (len(parts) >= MAX_SERIES_PER_BATCH or size + len(part) + 1 > MAX_BATCH_BYTES - 100):
                batches.append(_create_batch(parts, baselines))
                parts, baselines, size = [], {}, 0
            parts.append(part)
            size += len(part) + 1
            if isinstance(point, DistributionPoint):
                baselines[key] = point.totals
            elif point.cumulative:
                baselines[key] = point.value
        if parts:
            batches.append(_create_batch(parts, baselines))

        # A series that left the registry (e.g. Counter.remove) starts again from zero if it returns.
        self._baselines = {key: value for key, value in self._baselines.items() if key in seen}
        return batches

    def _create_datapoint(self, key: SeriesKey, point: Point) -> Optional[Dict[str, Any]]:
        """Returns what to send for a series, or None when it counted or observed nothing new."""
        previous = self._baselines.get(key)
        if isinstance(point, DistributionPoint):
            return create_distribution_datapoint(point.totals, previous if isinstance(previous, Totals) else None)
        if point.cumulative:
            increase = get_increase(point.value, previous if isinstance(previous, float) else None)
            if increase == 0:
                # An idle counter sends nothing, like the Forte SDK meter: a zero adds a stored datapoint and skews
                # Average and Count. No batch will acknowledge this reading, so a counter reset to zero lowers its
                # baseline here.
                self._baselines[key] = point.value
                return None
            return {"value": increase}
        return {"value": point.value}

    def _send_batch(self, batch: _Batch, timeout: float) -> str:
        request = urllib.request.Request(
            self._endpoint,
            data=batch.body,
            method="POST",
            headers={
                "Authorization": f"Bearer {self._api_token}",
                "Content-Type": "application/json",
                "Content-Encoding": "gzip",
                "Idempotency-Key": batch.idempotency_key,
                "Accept": "application/json",
                "User-Agent": f"forte-sdk-prometheus-adapter-python/{__version__}",
            },
        )
        try:
            with urllib.request.urlopen(request, timeout=timeout) as response:
                body = response.read()
        except urllib.error.HTTPError as error:
            return self._handle_http_error(batch, error)
        except Exception as error:  # connection errors, timeouts, resets
            self._report_push_failure(f"could not reach Forte ({error!r})")
            return _RETRY
        self._report_push_recovery()

        try:
            result = json.loads(body or b"{}")
            rejections = result.get("rejectedSeries") or []
        except Exception:
            rejections = []
        for rejection in rejections:
            name = rejection.get("metricName")
            reason = rejection.get("reason")
            self._warn_once(
                ("rejected", name, reason),
                f"Forte rejected metric {name} ({reason}): {rejection.get('message')}",
            )
        return _ACCEPTED

    def _handle_http_error(self, batch: _Batch, error: urllib.error.HTTPError) -> str:
        status = error.code
        # 409: Forte is still processing an earlier attempt of this batch, so resend it later.
        if status in (409, 429) or status >= 500:
            self._report_push_failure(f"Forte returned HTTP {status}")
            return _RETRY
        self._report_push_recovery()

        error_code: Optional[str] = None
        message = ""
        try:
            payload = json.loads(error.read() or b"{}")
            error_code = payload.get("errorCode")
            message = payload.get("message") or ""
        except Exception:
            pass
        if status == 400 and error_code == ACCESS_REQUIRED_ERROR:
            self._disabled = True
            self._wake.set()
            self._log.warning(
                "Forte Metrics is not enabled for this account, so metric push is off until the process restarts. "
                "Request access in the Forte console."
            )
            return _DISABLED
        self._warn_once(
            ("http", status, error_code),
            f"Forte rejected a metric batch with HTTP {status} {error_code or ''}: {message} "
            f"(dropped {batch.series_count} series; later batches are still sent)",
        )
        return _DROPPED

    def _report_push_failure(self, reason: str) -> None:
        if not self._push_failing:
            self._push_failing = True
            self._log.warning("Metric push failed, %s; retrying the same batch on the next flush", reason)

    def _report_push_recovery(self) -> None:
        if self._push_failing:
            self._push_failing = False
            self._log.info("Metric push to Forte recovered")

    def _warn_once(self, key: Hashable, message: str) -> None:
        if key not in self._warned:
            self._warned.add(key)
            self._log.warning(message)


def _create_batch(parts: List[str], baselines: Dict[SeriesKey, Baseline]) -> _Batch:
    body = '{"series":[' + ",".join(parts) + "]}"
    # mtime=0 keeps the gzip header free of a timestamp, so the same series always encode to the same bytes.
    encoded = gzip.compress(body.encode("utf-8"), mtime=0)
    return _Batch(str(uuid.uuid4()), encoded, len(parts), time.monotonic(), baselines)


def _create_scraper(scrape_url: str) -> Callable[[], Iterable[Any]]:
    try:
        from prometheus_client.parser import text_string_to_metric_families
    except ImportError as error:
        raise ImportError(
            "scrape_url needs prometheus_client to parse the exposition format. "
            'Install it with: pip install "forte-sdk-prometheus-adapter[prometheus]"'
        ) from error

    def scrape() -> Iterable[Any]:
        # Ask for the classic text format; the parser does not read OpenMetrics.
        request = urllib.request.Request(scrape_url, headers={"Accept": "text/plain; version=0.0.4"})
        with urllib.request.urlopen(request, timeout=SCRAPE_TIMEOUT_SECONDS) as response:
            text = response.read().decode("utf-8")
        return text_string_to_metric_families(text)

    return scrape


def start_forte_metrics(
    registry: Any = None,
    scrape_url: Optional[str] = None,
    api_token: Optional[str] = None,
    api_url: Optional[str] = None,
    project_id: Optional[str] = None,
    service_id: Optional[str] = None,
    flush_interval_seconds: float = 15,
    enabled: Optional[bool] = None,
    logger: Optional[logging.Logger] = None,
) -> ForteMetricsExporter:
    """Starts pushing a prometheus_client registry, or a local /metrics endpoint, to Forte Metrics.

    Pass exactly one of `registry` (e.g. prometheus_client.REGISTRY) or `scrape_url`. Outside Forte
    (no token or project id) this logs one line and returns an exporter that does nothing.
    """
    log = logger or _LOGGER
    if (registry is None) == (scrape_url is None):
        raise ValueError("Pass exactly one of registry= or scrape_url=")
    collect = registry.collect if registry is not None else _create_scraper(scrape_url or "")

    token = api_token or os.environ.get("FORTE_API_TOKEN")
    project = project_id or os.environ.get("FORTE_PROJECT_ID")
    reason: Optional[str] = None
    if enabled is False:
        reason = "enabled=False was passed"
    elif enabled is None and os.environ.get("FORTE_METRICS_DISABLED", "").strip().lower() in ("1", "true"):
        reason = "FORTE_METRICS_DISABLED is set"
    elif not token:
        reason = "FORTE_API_TOKEN is not set"
    elif not project:
        reason = "FORTE_PROJECT_ID is not set"
    if reason is not None:
        log.info("Forte metrics push is off: %s", reason)
        return ForteMetricsExporter(logger=log)

    # FORTE_API_URL is an optional override; Forte does not set it in services.
    base_url = (api_url or os.environ.get("FORTE_API_URL") or DEFAULT_API_URL).rstrip("/")
    exporter = ForteMetricsExporter(
        collect=collect,
        endpoint=f"{base_url}/api/v1/projects/{urllib.parse.quote(project or '', safe='')}/metric-data",
        api_token=token or "",
        service_id=service_id or os.environ.get("FORTE_SERVICE_ID") or None,
        flush_interval_seconds=max(5.0, min(60.0, float(flush_interval_seconds))),
        logger=log,
    )
    exporter._start()
    _register_exporter(exporter)
    return exporter


_live_exporters: List[ForteMetricsExporter] = []
_hooks_lock = threading.Lock()
_process_hooks_registered = False
_sigterm_installed = False
_previous_sigterm: Any = None


def _register_exporter(exporter: ForteMetricsExporter) -> None:
    global _process_hooks_registered, _sigterm_installed, _previous_sigterm
    with _hooks_lock:
        _live_exporters.append(exporter)
        if not _process_hooks_registered:
            _process_hooks_registered = True
            atexit.register(_stop_all_exporters)
            if hasattr(os, "register_at_fork"):
                os.register_at_fork(after_in_child=_restart_exporters_after_fork)
        # signal.signal only works from the main thread.
        if not _sigterm_installed and threading.current_thread() is threading.main_thread():
            try:
                _previous_sigterm = signal.getsignal(signal.SIGTERM)
                signal.signal(signal.SIGTERM, _handle_sigterm)
                _sigterm_installed = True
            except (AttributeError, OSError, ValueError):
                pass


def _unregister_exporter(exporter: ForteMetricsExporter) -> None:
    with _hooks_lock:
        if exporter in _live_exporters:
            _live_exporters.remove(exporter)


def _stop_all_exporters() -> None:
    deadline = time.monotonic() + SHUTDOWN_TIMEOUT_SECONDS
    for exporter in list(_live_exporters):
        exporter.stop(max(0.0, deadline - time.monotonic()))


def _handle_sigterm(signum: int, frame: Any) -> None:
    # Flush only: a chained graceful-shutdown handler may keep serving, and atexit does the final stop.
    deadline = time.monotonic() + SHUTDOWN_TIMEOUT_SECONDS
    for exporter in list(_live_exporters):
        exporter.flush(max(0.0, deadline - time.monotonic()))
    previous = _previous_sigterm
    if callable(previous):
        previous(signum, frame)
    elif previous == signal.SIG_IGN:
        return
    else:
        # SIG_DFL, or a handler installed outside Python: terminate as the default action would.
        signal.signal(signal.SIGTERM, signal.SIG_DFL)
        os.kill(os.getpid(), signal.SIGTERM)


def _restart_exporters_after_fork() -> None:
    global _hooks_lock
    _hooks_lock = threading.Lock()
    for exporter in list(_live_exporters):
        exporter._restart_in_forked_child()
