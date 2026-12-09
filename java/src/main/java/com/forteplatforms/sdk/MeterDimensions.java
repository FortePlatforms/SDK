package com.forteplatforms.sdk;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Name and dimension rules for {@link ForteMeter}, matching what the metric-data endpoint accepts. */
final class MeterDimensions {
    static final String SERVICE_DIMENSION = "serviceId";

    private static final Pattern METRIC_NAME = Pattern.compile("^[a-zA-Z_:][a-zA-Z0-9_:]*$");
    private static final Pattern DIMENSION_KEY = Pattern.compile("^[a-zA-Z_][a-zA-Z0-9_]*$");
    private static final int MAX_METRIC_NAME_LENGTH = 200;
    private static final int MAX_DIMENSION_KEY_LENGTH = 64;
    private static final int MAX_DIMENSION_VALUE_LENGTH = 256;
    // The server counts every dimension except projectId toward this limit, stamped ones included.
    private static final int MAX_DIMENSIONS = 20;
    private static final String RESERVED_PREFIX = "forte_";
    private static final Set<String> RESERVED_KEYS =
            Set.of("projectId", SERVICE_DIMENSION, "webAppId", "databaseId");

    private MeterDimensions() {}

    static void validateMetricName(String name) {
        if (name == null || name.length() > MAX_METRIC_NAME_LENGTH || !METRIC_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("Invalid metric name '" + name + "': names must match "
                    + METRIC_NAME.pattern() + " and be at most " + MAX_METRIC_NAME_LENGTH + " characters.");
        }
        if (name.startsWith(RESERVED_PREFIX)) {
            throw new IllegalArgumentException(
                    "Invalid metric name '" + name + "': the forte_ prefix is reserved for platform metrics.");
        }
    }

    /**
     * Validates keys, cleans values and stamps serviceId. {@code stampedSlots} is how many dimensions the meter adds
     * to each series (serviceId), so the total stays within the server's limit.
     */
    static Map<String, String> resolveDimensions(Map<String, String> dimensions, String serviceId, int stampedSlots) {
        TreeMap<String, String> result = new TreeMap<>();
        if (dimensions != null) {
            for (Map.Entry<String, String> entry : dimensions.entrySet()) {
                String key = entry.getKey();
                if (key == null || key.length() > MAX_DIMENSION_KEY_LENGTH || !DIMENSION_KEY.matcher(key).matches()) {
                    throw new IllegalArgumentException("Invalid dimension key '" + key + "': keys must match "
                            + DIMENSION_KEY.pattern() + " and be at most " + MAX_DIMENSION_KEY_LENGTH + " characters.");
                }
                if (RESERVED_KEYS.contains(key) || key.startsWith(RESERVED_PREFIX)) {
                    throw new IllegalArgumentException("Dimension key '" + key + "' is reserved.");
                }
                String value = cleanValue(entry.getValue());
                if (value != null) {
                    result.put(key, value);
                }
            }
        }
        if (result.size() + stampedSlots > MAX_DIMENSIONS) {
            throw new IllegalArgumentException("Too many dimensions: this series can have at most "
                    + (MAX_DIMENSIONS - stampedSlots) + " (" + MAX_DIMENSIONS
                    + " counting the ones the meter adds).");
        }
        if (serviceId != null) {
            result.put(SERVICE_DIMENSION, serviceId);
        }
        return Collections.unmodifiableMap(result);
    }

    private static String cleanValue(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        int length = Math.min(value.length(), MAX_DIMENSION_VALUE_LENGTH);
        // Don't split a surrogate pair at the cut.
        if (length < value.length() && Character.isHighSurrogate(value.charAt(length - 1))) {
            length--;
        }
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            sb.append(Character.isISOControl(c) ? ' ' : c);
        }
        return sb.toString();
    }

    /** Upper bound on the UTF-8 JSON size of a string, quotes included. */
    static int estimateJsonBytes(String value) {
        int bytes = 2;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"' || c == '\\') {
                bytes += 2;
            } else if (c < 0x80) {
                bytes += 1;
            } else if (c < 0x800) {
                bytes += 2;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }
}
