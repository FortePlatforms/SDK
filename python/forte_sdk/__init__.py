import os
import threading

from forte_sdk.generated import ApiClient, Configuration
from forte_sdk.generated.api import ProjectMetricsServerApi, ProjectsServerApi, UsersServerApi
from forte_sdk._instruments import Counter, Gauge, Histogram
from forte_sdk._meter import Meter, create_meter
from forte_sdk._transport import RetryingApiClient


class ForteClient:
    """Official Python client for the Forte Platforms API."""

    def __init__(
        self,
        api_token: str | None = None,
        base_url: str | None = None,
        project_id: str | None = None,
        service_id: str | None = None,
        metrics_enabled: bool | None = None,
        metrics_flush_interval_seconds: float = 15,
    ):
        # Falls back to FORTE_API_TOKEN env var. No token is OK for BFF usage where the
        # caller passes `authorization` per-call to users.* operations.
        token = api_token or os.environ.get("FORTE_API_TOKEN")

        # FORTE_API_URL is an optional override for calling a non-production Forte API.
        config = Configuration(
            host=base_url or os.environ.get("FORTE_API_URL") or "https://api.forteplatforms.com"
        )
        client = RetryingApiClient(config)
        if token:
            client.default_headers["Authorization"] = f"Bearer {token}"

        self.projects = ProjectsServerApi(client)
        self.metrics = ProjectMetricsServerApi(client)
        self.users = UsersServerApi(client)

        self._meter_options = (token, project_id, service_id, metrics_enabled, metrics_flush_interval_seconds)
        self._meter: Meter | None = None
        self._meter_lock = threading.Lock()

    @property
    def meter(self) -> Meter:
        """Counters, gauges and histograms pushed to Forte Metrics. Created on first access."""
        if self._meter is None:
            with self._meter_lock:
                if self._meter is None:
                    # The meter resends a failed batch on its next flush. Transport retries on top would
                    # multiply the timeout of every push, including the one at shutdown.
                    api_client = ApiClient(self.metrics.api_client.configuration)
                    api_client.default_headers.update(self.metrics.api_client.default_headers)
                    self._meter = create_meter(ProjectMetricsServerApi(api_client), *self._meter_options)
        return self._meter


__all__ = ["ForteClient", "Meter", "Counter", "Gauge", "Histogram"]
