package com.forteplatforms.sdk;

import com.forteplatforms.sdk.generated.ProjectMetricsServerApi;
import com.forteplatforms.sdk.generated.ProjectsServerApi;
import com.forteplatforms.sdk.generated.UsersServerApi;
import com.forteplatforms.sdk.generated.invoker.ApiClient;
import java.net.URI;
import java.time.Duration;

public class ForteClient {

    private static final String DEFAULT_BASE_URL = "https://api.forteplatforms.com";
    private static final Duration METER_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration METER_REQUEST_TIMEOUT = Duration.ofSeconds(10);

    private final ProjectsServerApi projects;
    private final ProjectMetricsServerApi metrics;
    private final UsersServerApi users;
    private final String apiToken;
    private final String baseUrl;
    private final String projectId;
    private final String serviceId;
    private final Duration metricsFlushInterval;
    private final Boolean metricsEnabled;
    private volatile ForteMeter meter;

    public ForteClient() {
        this(System.getenv("FORTE_API_TOKEN"), defaultBaseUrl());
    }

    public ForteClient(String apiToken) {
        this(apiToken, defaultBaseUrl());
    }

    public ForteClient(String apiToken, String baseUrl) {
        this(apiToken, baseUrl, null, null, null, null);
    }

    private ForteClient(
            String apiToken,
            String baseUrl,
            String projectId,
            String serviceId,
            Duration metricsFlushInterval,
            Boolean metricsEnabled) {
        this.apiToken = apiToken;
        this.baseUrl = baseUrl != null ? baseUrl : defaultBaseUrl();
        this.projectId = projectId;
        this.serviceId = serviceId;
        this.metricsFlushInterval = metricsFlushInterval;
        this.metricsEnabled = metricsEnabled;

        ApiClient client = createApiClient(apiToken, this.baseUrl);
        this.projects = new ProjectsServerApi(client);
        this.metrics = new ProjectMetricsServerApi(client);
        this.users = new UsersServerApi(client);
    }

    public static Builder builder() {
        return new Builder();
    }

    public ProjectsServerApi projects() {
        return projects;
    }

    public UsersServerApi users() {
        return users;
    }

    public ProjectMetricsServerApi metrics() {
        return metrics;
    }

    /** Custom metric instruments (counters, gauges, histograms), pushed to Forte Metrics in the background. */
    public ForteMeter meter() {
        ForteMeter current = meter;
        if (current == null) {
            synchronized (this) {
                current = meter;
                if (current == null) {
                    // A bounded timeout so a hung push can't stall the meter's flushes.
                    ApiClient client = createApiClient(apiToken, baseUrl)
                            .setConnectTimeout(METER_CONNECT_TIMEOUT)
                            .setReadTimeout(METER_REQUEST_TIMEOUT);
                    current = new ForteMeter(
                            new ProjectMetricsServerApi(client),
                            hasToken(apiToken),
                            projectId,
                            serviceId,
                            metricsFlushInterval,
                            metricsEnabled);
                    meter = current;
                }
            }
        }
        return current;
    }

    private static ApiClient createApiClient(String apiToken, String baseUrl) {
        // No token is OK: BFFs pass `authorization` per-call to users.* operations.
        // Inside a Forte-hosted service FORTE_API_TOKEN is set automatically; outside,
        // either pass it explicitly here or rely on the per-call authorization parameter.
        final boolean hasToken = hasToken(apiToken);

        ApiClient client = new RetryingApiClient();
        client.updateBaseUri(baseUrl);
        client.setRequestInterceptor(builder -> {
            if (hasToken) {
                builder.header("Authorization", "Bearer " + apiToken);
            }
            URI uri = builder.build().uri();
            String path = uri.getRawPath();
            if (path != null && path.contains("//")) {
                throw new IllegalArgumentException(
                        "Request URL contains an empty path segment ("
                                + path
                                + "). A required path parameter (such as projectId or userId) "
                                + "was null or blank.");
            }
        });
        return client;
    }

    private static boolean hasToken(String apiToken) {
        return apiToken != null && !apiToken.isBlank();
    }

    // FORTE_API_URL is an optional override for calling a non-production Forte API.
    private static String defaultBaseUrl() {
        final String fromEnv = System.getenv("FORTE_API_URL");
        return fromEnv != null && !fromEnv.isBlank() ? fromEnv : DEFAULT_BASE_URL;
    }

    /** Builds a {@link ForteClient}. Unset options fall back to the same environment variables as the constructors. */
    public static final class Builder {
        private String apiToken;
        private boolean apiTokenSet;
        private String baseUrl;
        private String projectId;
        private String serviceId;
        private Duration metricsFlushInterval;
        private Boolean metricsEnabled;

        private Builder() {}

        /** Defaults to FORTE_API_TOKEN. Pass null for no token. */
        public Builder apiToken(String apiToken) {
            this.apiToken = apiToken;
            this.apiTokenSet = true;
            return this;
        }

        /** Defaults to FORTE_API_URL, then https://api.forteplatforms.com. */
        public Builder baseUrl(String baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        /** Project that {@link ForteClient#meter()} pushes to. Defaults to FORTE_PROJECT_ID. */
        public Builder projectId(String projectId) {
            this.projectId = projectId;
            return this;
        }

        /** Stamped as the serviceId dimension on custom metrics. Defaults to FORTE_SERVICE_ID. */
        public Builder serviceId(String serviceId) {
            this.serviceId = serviceId;
            return this;
        }

        /** How often the meter pushes. Defaults to 15 seconds; clamped to 5-60 seconds. */
        public Builder metricsFlushInterval(Duration metricsFlushInterval) {
            this.metricsFlushInterval = metricsFlushInterval;
            return this;
        }

        /** Turns custom metrics on or off. Defaults to on unless FORTE_METRICS_DISABLED=1. */
        public Builder metricsEnabled(boolean metricsEnabled) {
            this.metricsEnabled = metricsEnabled;
            return this;
        }

        public ForteClient build() {
            return new ForteClient(
                    apiTokenSet ? apiToken : System.getenv("FORTE_API_TOKEN"),
                    baseUrl,
                    projectId,
                    serviceId,
                    metricsFlushInterval,
                    metricsEnabled);
        }
    }
}
