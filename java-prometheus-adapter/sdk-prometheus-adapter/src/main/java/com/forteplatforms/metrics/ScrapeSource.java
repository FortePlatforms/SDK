package com.forteplatforms.metrics;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Fetches and parses a Prometheus text exposition (0.0.4, and the OpenMetrics subset it overlaps with). */
final class ScrapeSource implements MetricsSource {
    private static final String[] FAMILY_SUFFIXES = {"_bucket", "_count", "_sum", "_created", "_total", "_gcount", "_gsum", "_info"};

    private final URI uri;
    private final HttpClient http;

    ScrapeSource(String url) {
        this.uri = URI.create(url);
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    @Override
    public List<Sample> collect() throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                // Ask for the classic text format; endpoints that also speak OpenMetrics or protobuf honor this.
                .header("Accept", "text/plain; version=0.0.4; charset=utf-8")
                .GET()
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            throw new IOException("GET " + uri + " returned HTTP " + response.statusCode());
        }
        return parse(response.body());
    }

    static List<Sample> parse(String text) {
        Map<String, String> familyTypes = new HashMap<>();
        List<Sample> samples = new ArrayList<>();
        for (String rawLine : text.split("\n")) {
            String line = rawLine.trim();
            if (line.isEmpty()) {
                continue;
            }
            if (line.startsWith("#")) {
                String[] parts = line.split("\\s+", 4);
                if (parts.length >= 4 && "TYPE".equals(parts[1])) {
                    familyTypes.put(parts[2], parts[3].trim().toLowerCase(Locale.ROOT));
                }
                continue;
            }
            try {
                Sample sample = parseSample(line, familyTypes);
                if (sample != null) {
                    samples.add(sample);
                }
            } catch (RuntimeException ignored) {
                // Skip a malformed line rather than the whole scrape.
            }
        }
        return samples;
    }

    private static Sample parseSample(String line, Map<String, String> familyTypes) {
        int pos = 0;
        while (pos < line.length() && line.charAt(pos) != '{' && !Character.isWhitespace(line.charAt(pos))) {
            pos++;
        }
        String name = line.substring(0, pos);
        Map<String, String> labels = new LinkedHashMap<>();
        if (pos < line.length() && line.charAt(pos) == '{') {
            pos = parseLabels(line, pos + 1, labels);
        }
        while (pos < line.length() && Character.isWhitespace(line.charAt(pos))) {
            pos++;
        }
        int valueStart = pos;
        while (pos < line.length() && !Character.isWhitespace(line.charAt(pos))) {
            pos++;
        }
        // Anything after the value (a timestamp, an OpenMetrics exemplar) is ignored; the flush time is used.
        double value = parseValue(line.substring(valueStart, pos));

        String family = name;
        String suffix = "";
        String type = familyTypes.get(name);
        if (type == null) {
            for (String candidate : FAMILY_SUFFIXES) {
                if (name.endsWith(candidate)) {
                    String base = name.substring(0, name.length() - candidate.length());
                    if (familyTypes.containsKey(base)) {
                        family = base;
                        suffix = candidate;
                        type = familyTypes.get(base);
                        break;
                    }
                }
            }
        }
        if ("_created".equals(suffix)) {
            return null;
        }
        if (type == null) {
            return new Sample(name, SampleKind.GAUGE, labels, value);
        }
        switch (type) {
            case "counter":
                return new Sample(name, SampleKind.COUNTER, labels, value);
            case "histogram":
            case "summary":
                return toDistributionSample(name, family, suffix, labels, value);
            default:
                return new Sample(name, SampleKind.GAUGE, labels, value);
        }
    }

    /** The buckets, sum and count of a histogram or summary all go to one series named after the family. */
    private static Sample toDistributionSample(
            String name, String family, String suffix, Map<String, String> labels, double value) {
        switch (suffix) {
            case "_bucket":
                return new Sample(family, SampleKind.DISTRIBUTION_BUCKET, labels, value);
            case "_sum":
                return new Sample(family, SampleKind.DISTRIBUTION_SUM, labels, value);
            case "_count":
                return new Sample(family, SampleKind.DISTRIBUTION_COUNT, labels, value);
            default:
                // A summary's precomputed quantiles can't be combined with its sum and count, so they get a series
                // of their own.
                String quantileName = labels.containsKey("quantile") ? family + "_quantile" : name;
                return new Sample(quantileName, SampleKind.GAUGE, labels, value);
        }
    }

    /** Parses {@code key="value",...}} starting after the opening brace; returns the index after the closing brace. */
    private static int parseLabels(String line, int pos, Map<String, String> labels) {
        while (true) {
            while (line.charAt(pos) == ',' || Character.isWhitespace(line.charAt(pos))) {
                pos++;
            }
            if (line.charAt(pos) == '}') {
                return pos + 1;
            }
            int eq = line.indexOf('=', pos);
            String key = line.substring(pos, eq).trim();
            pos = eq + 1;
            while (Character.isWhitespace(line.charAt(pos))) {
                pos++;
            }
            if (line.charAt(pos) != '"') {
                throw new IllegalArgumentException("Expected a quoted label value");
            }
            pos++;
            StringBuilder value = new StringBuilder();
            while (true) {
                char c = line.charAt(pos++);
                if (c == '"') {
                    break;
                }
                if (c == '\\') {
                    char escaped = line.charAt(pos++);
                    value.append(escaped == 'n' ? '\n' : escaped);
                } else {
                    value.append(c);
                }
            }
            labels.put(key, value.toString());
        }
    }

    private static double parseValue(String token) {
        switch (token) {
            case "+Inf":
            case "Inf":
                return Double.POSITIVE_INFINITY;
            case "-Inf":
                return Double.NEGATIVE_INFINITY;
            case "NaN":
                return Double.NaN;
            default:
                return Double.parseDouble(token);
        }
    }
}
