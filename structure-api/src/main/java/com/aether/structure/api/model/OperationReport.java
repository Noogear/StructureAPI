package com.aether.structure.api.model;

/**
 * Immutable metrics describing one committed mutation batch.
 *
 * @param totalChunks  number of chunks the scope covered
 * @param hotModified  chunks mutated in memory while loaded
 * @param coldModified chunks mutated on disk without being loaded
 * @param racePromoted chunks that were loaded by someone else mid-flight and were therefore
 *                     re-applied against the live {@code ChunkAccess} instead of the disk copy
 * @param skipped      chunks the strategy intentionally left untouched (e.g. COLD chunks under
 *                     {@link ExecutionStrategy#MEMORY_ONLY})
 * @param elapsedMs    wall-clock duration of the batch in milliseconds
 */
public record OperationReport(
        int totalChunks,
        int hotModified,
        int coldModified,
        int racePromoted,
        int skipped,
        long elapsedMs
) {
    /**
     * Throughput of this batch.
     *
     * @return chunks modified per second, or {@code totalChunks * 1000.0} when the elapsed time
     *         is zero or negative
     */
    public double chunksPerSecond() {
        return elapsedMs <= 0 ? totalChunks * 1000.0 : (totalChunks * 1000.0) / elapsedMs;
    }

    /**
     * Adds another report into this one, summing every counter.
     *
     * @param o report to accumulate; must not be {@code null}
     * @return a new merged report
     */
    public OperationReport merge(OperationReport o) {
        return new OperationReport(
                totalChunks + o.totalChunks,
                hotModified + o.hotModified,
                coldModified + o.coldModified,
                racePromoted + o.racePromoted,
                skipped + o.skipped,
                elapsedMs + o.elapsedMs
        );
    }

    /**
     * Neutral report carrying no work.
     *
     * @return a report with every counter set to zero
     */
    public static OperationReport empty() { return new OperationReport(0, 0, 0, 0, 0, 0); }
}
