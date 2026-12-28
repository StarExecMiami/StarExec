package org.starexec.data.to;

import java.io.Serializable;

/**
 * Immutable summary of a user's active (non-deleted) recycled primitives in the trash bin.
 */
public final class TrashSummary implements Serializable {
	private static final long serialVersionUID = 1L;

	public static final TrashSummary EMPTY = new TrashSummary(0L, 0L, 0L);

	private final long solverCount;
	private final long benchmarkCount;
	private final long totalBytes;

	public TrashSummary(long solverCount, long benchmarkCount, long totalBytes) {
		this.solverCount = Math.max(0L, solverCount);
		this.benchmarkCount = Math.max(0L, benchmarkCount);
		this.totalBytes = Math.max(0L, totalBytes);
	}

	public long getSolverCount() {
		return solverCount;
	}

	public long getBenchmarkCount() {
		return benchmarkCount;
	}

	public long getTotalItemCount() {
		return solverCount + benchmarkCount;
	}

	public long getTotalBytes() {
		return totalBytes;
	}

	public boolean isEmpty() {
		return totalBytes <= 0L && getTotalItemCount() <= 0L;
	}
}
