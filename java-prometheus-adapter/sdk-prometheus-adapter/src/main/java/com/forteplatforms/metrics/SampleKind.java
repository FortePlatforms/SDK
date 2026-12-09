package com.forteplatforms.metrics;

/** How the exporter turns a {@link Sample} into a datapoint. Forte metrics themselves have no type. */
public enum SampleKind {
    /** A current value, sent as-is on every flush. */
    GAUGE,
    /** A monotonic total. The exporter sends the increment since the last acknowledged batch. */
    COUNTER,
    /**
     * Cumulative count of one histogram bucket. The sample is named after the histogram and carries the bucket's
     * upper bound in an {@code le} label. The buckets of one label set are sent together as a single datapoint.
     */
    DISTRIBUTION_BUCKET,
    /** Running sum of the observations of a histogram, summary or timer. The sample is named after it. */
    DISTRIBUTION_SUM,
    /** Running number of observations of a histogram, summary or timer. The sample is named after it. */
    DISTRIBUTION_COUNT
}
