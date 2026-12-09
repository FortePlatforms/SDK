package com.forteplatforms.metrics;

import java.util.List;

/** Supplies the current state of a metrics registry once per flush. */
@FunctionalInterface
public interface MetricsSource {
    /**
     * Returns cumulative values for counters, histograms and summaries and current values for gauges. Throwing skips
     * this flush without touching baselines, so a failed read never turns into a double-counted increment.
     */
    List<Sample> collect() throws Exception;
}
