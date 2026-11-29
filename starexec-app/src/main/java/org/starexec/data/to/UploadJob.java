package org.starexec.data.to;

import java.io.Serializable;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Represents an asynchronous upload job in the queue.
 */
public class UploadJob {
    /**
     * Immutable request object for enqueuing a new upload job.
     * Uses the Builder pattern to handle the many parameters of an upload.
     */
    public static class UploadJobRequest implements Serializable {
        private static final long serialVersionUID = 1L;

        private final String archivePath;
        private final int userId;
        private final int spaceId;
        private final String uploadMethod;
        private final int benchmarkTypeId;
        private final boolean downloadable;
        private final int priority;
        private final long archiveSize;
        private final boolean hasDependencies;
        private final Integer depRootSpaceId; // Nullable internally
        private final boolean linked;
        private final Long uploadSessionId;
        private final String sourceUrl; // Set only for an upload by URL
        // Encoded, so the request stays serializable: Permission is not.
        private final String spacePermissions;

        private UploadJobRequest(Builder builder) {
            this.archivePath = builder.archivePath;
            this.userId = builder.userId;
            this.spaceId = builder.spaceId;
            this.uploadMethod = builder.uploadMethod;
            this.benchmarkTypeId = builder.benchmarkTypeId;
            this.downloadable = builder.downloadable;
            this.priority = builder.priority;
            this.archiveSize = builder.archiveSize;
            this.hasDependencies = builder.hasDependencies;
            this.depRootSpaceId = builder.depRootSpaceId;
            this.linked = builder.linked;
            this.uploadSessionId = builder.uploadSessionId;
            this.sourceUrl = builder.sourceUrl;
            this.spacePermissions = builder.spacePermissions;
        }

        public String getArchivePath() { return archivePath; }
        public int getUserId() { return userId; }
        public int getSpaceId() { return spaceId; }
        public String getUploadMethod() { return uploadMethod; }
        public int getBenchmarkTypeId() { return benchmarkTypeId; }
        public boolean isDownloadable() { return downloadable; }
        public int getPriority() { return priority; }
        public long getArchiveSize() { return archiveSize; }
        public boolean isHasDependencies() { return hasDependencies; }
        public Optional<Integer> getDepRootSpaceId() { return Optional.ofNullable(depRootSpaceId); }
        public boolean isLinked() { return linked; }
        public Optional<Long> getUploadSessionId() { return Optional.ofNullable(uploadSessionId); }
        public Optional<String> getSourceUrl() { return Optional.ofNullable(sourceUrl); }
        /** The upload form's permissions for the spaces the upload creates, as stored. */
        public Optional<String> getSpacePermissions() { return Optional.ofNullable(spacePermissions); }

        public static class Builder {
            private String archivePath;
            private int userId;
            private int spaceId;
            private String uploadMethod = "convert";
            private int benchmarkTypeId;
            private boolean downloadable = true;
            private int priority = 0;
            private long archiveSize;
            private boolean hasDependencies = false;
            private Integer depRootSpaceId;
            private boolean linked = false;
            private Long uploadSessionId;
            private String sourceUrl;
            private String spacePermissions;

            public Builder archivePath(String val) { this.archivePath = val; return this; }
            public Builder userId(int val) { this.userId = val; return this; }
            public Builder spaceId(int val) { this.spaceId = val; return this; }
            public Builder uploadMethod(String val) { this.uploadMethod = val; return this; }
            public Builder benchmarkTypeId(int val) { this.benchmarkTypeId = val; return this; }
            public Builder downloadable(boolean val) { this.downloadable = val; return this; }
            public Builder priority(int val) { this.priority = val; return this; }
            public Builder archiveSize(long val) { this.archiveSize = val; return this; }
            public Builder hasDependencies(boolean val) { this.hasDependencies = val; return this; }
            public Builder depRootSpaceId(Integer val) { this.depRootSpaceId = val; return this; }
            public Builder linked(boolean val) { this.linked = val; return this; }
            public Builder uploadSessionId(Long val) { this.uploadSessionId = val; return this; }
            public Builder sourceUrl(String val) { this.sourceUrl = val; return this; }
            public Builder spacePermissions(Permission val) {
                this.spacePermissions = encodeSpacePermissions(val);
                return this;
            }

            public UploadJobRequest build() {
                if (archivePath == null) throw new IllegalStateException("archivePath required");
                if (userId <= 0) throw new IllegalStateException("valid userId required");
                if (spaceId <= 0) throw new IllegalStateException("valid spaceId required");
                return new UploadJobRequest(this);
            }
        }
    }

    private long id;
    private String archivePath;
    private int userId;
    private int spaceId;
    private String uploadMethod; // 'convert' or 'dump'
    private int benchmarkTypeId;
    private boolean downloadable;
    private boolean hasDependencies;
    private Integer depRootSpaceId;
    private boolean linked;
    private Long uploadSessionId;
    private String sourceUrl;
    private Permission spacePermissions;

    public static final String PHASE_QUEUED = "QUEUED";
    public static final String PHASE_EXTRACTING = "EXTRACTING";
    public static final String PHASE_PROCESSING = "PROCESSING";
    public static final String PHASE_COMPLETED = "COMPLETED";
    public static final String PHASE_FAILED = "FAILED";
    public static final String PHASE_CANCELLED = "CANCELLED";

    private String status; // PENDING, PROCESSING, COMPLETED, FAILED, CANCELLED
    private String phase; // QUEUED, EXTRACTING, PROCESSING, COMPLETED, FAILED, CANCELLED
    private long archiveBytesRead;
    private long archiveSize;
    private int totalFilesFound;
    private int totalFilesProcessed;
    private int totalSpacesCreated;
    private String errorMessage;
    private int retryCount;
    private int maxRetries;
    
    private Timestamp createdAt;
    private Timestamp startedAt;
    private Timestamp completedAt;
    private Timestamp lastHeartbeat;
    private int priority;
    private Timestamp scheduledAfter;
    
    // Idempotency tracking
    private String lastProcessedPath;
    private int lastProcessedIndex;
    private String extractPath;
    private boolean cancelRequested;
    
    // Getters and setters
    public long getId() { return id; }
    public void setId(long id) { this.id = id; }
    
    public String getArchivePath() { return archivePath; }
    public void setArchivePath(String archivePath) { this.archivePath = archivePath; }
    
    public int getUserId() { return userId; }
    public void setUserId(int userId) { this.userId = userId; }
    
    public int getSpaceId() { return spaceId; }
    public void setSpaceId(int spaceId) { this.spaceId = spaceId; }
    
    public String getUploadMethod() { return uploadMethod; }
    public void setUploadMethod(String uploadMethod) { this.uploadMethod = uploadMethod; }
    
    public int getBenchmarkTypeId() { return benchmarkTypeId; }
    public void setBenchmarkTypeId(int benchmarkTypeId) { this.benchmarkTypeId = benchmarkTypeId; }
    
    public boolean isDownloadable() { return downloadable; }
    public void setDownloadable(boolean downloadable) { this.downloadable = downloadable; }
    
    public boolean isHasDependencies() { return hasDependencies; }
    public void setHasDependencies(boolean hasDependencies) { this.hasDependencies = hasDependencies; }
    
    public Integer getDepRootSpaceId() { return depRootSpaceId; }
    public void setDepRootSpaceId(Integer depRootSpaceId) { this.depRootSpaceId = depRootSpaceId; }
    
    public boolean isLinked() { return linked; }
    public void setLinked(boolean linked) { this.linked = linked; }

    public Long getUploadSessionId() { return uploadSessionId; }
    public void setUploadSessionId(Long uploadSessionId) { this.uploadSessionId = uploadSessionId; }
    /** Where an upload by URL is downloaded from; null for every other upload. */
    public String getSourceUrl() { return sourceUrl; }
    public void setSourceUrl(String sourceUrl) { this.sourceUrl = sourceUrl; }
    /**
     * The default permissions the upload form chose for the spaces this upload creates; null for a
     * job queued before they were stored, which keeps the old default.
     */
    public Permission getSpacePermissions() { return spacePermissions; }
    public void setSpacePermissions(Permission spacePermissions) { this.spacePermissions = spacePermissions; }

    /**
     * Encodes permissions as the upload_jobs.space_permissions column stores them: the granted
     * names as {@link Permission#getOnPermissions()} gives them, sorted and comma-separated. An
     * empty string grants none.
     *
     * @param permissions The permissions to store, or null
     * @return The stored form, or null for null
     */
    public static String encodeSpacePermissions(Permission permissions) {
        if (permissions == null) {
            return null;
        }
        List<String> granted = new ArrayList<>(permissions.getOnPermissions());
        Collections.sort(granted);
        return String.join(",", granted);
    }

    /**
     * Encodes permissions given by name, as the upload form's checkboxes name them. A name that is
     * not a permission grants nothing, so only the ten known names are ever stored.
     *
     * @param names The granted names, or null when none were sent
     * @return The stored form, or null for null
     */
    public static String encodeSpacePermissionNames(Collection<String> names) {
        if (names == null) {
            return null;
        }
        Permission permissions = new Permission();
        for (String name : names) {
            if (name != null) {
                permissions.setPermissionOn(name);
            }
        }
        return encodeSpacePermissions(permissions);
    }

    /**
     * The reverse of {@link #encodeSpacePermissions(Permission)}.
     *
     * @param stored The column's value
     * @return The permissions it grants, or null for a job queued before the column existed
     */
    public static Permission decodeSpacePermissions(String stored) {
        if (stored == null) {
            return null;
        }
        Permission permissions = new Permission();
        for (String name : stored.split(",")) {
            if (!name.isEmpty()) {
                permissions.setPermissionOn(name);
            }
        }
        return permissions;
    }
    
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }

    public String getPhase() { return phase; }
    public void setPhase(String phase) { this.phase = phase; }

    /**
     * Returns the explicit phase when recorded, or derives a consistent fallback from
     * {@link #getStatus()} for rows written before the {@code phase} column existed.
     */
    public String getEffectivePhase() {
        if (phase != null && !phase.isBlank()) {
            return phase;
        }
        if ("COMPLETED".equals(status) || "COMPLETED_WITH_ERRORS".equals(status)) {
            return PHASE_COMPLETED;
        }
        if ("FAILED".equals(status)) {
            return PHASE_FAILED;
        }
        if ("CANCELLED".equals(status)) {
            return PHASE_CANCELLED;
        }
        if ("PROCESSING".equals(status)) {
            return PHASE_PROCESSING;
        }
        return PHASE_QUEUED;
    }

    public long getArchiveBytesRead() { return archiveBytesRead; }
    public void setArchiveBytesRead(long archiveBytesRead) { this.archiveBytesRead = archiveBytesRead; }

    public long getArchiveSize() { return archiveSize; }
    public void setArchiveSize(long archiveSize) { this.archiveSize = archiveSize; }
    
    public int getTotalFilesFound() { return totalFilesFound; }
    public void setTotalFilesFound(int totalFilesFound) { this.totalFilesFound = totalFilesFound; }
    
    public int getTotalFilesProcessed() { return totalFilesProcessed; }
    public void setTotalFilesProcessed(int totalFilesProcessed) { this.totalFilesProcessed = totalFilesProcessed; }
    
    public int getTotalSpacesCreated() { return totalSpacesCreated; }
    public void setTotalSpacesCreated(int totalSpacesCreated) { this.totalSpacesCreated = totalSpacesCreated; }
    
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    
    public int getRetryCount() { return retryCount; }
    public void setRetryCount(int retryCount) { this.retryCount = retryCount; }
    
    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    
    public Timestamp getCreatedAt() { return createdAt; }
    public void setCreatedAt(Timestamp createdAt) { this.createdAt = createdAt; }
    
    public Timestamp getStartedAt() { return startedAt; }
    public void setStartedAt(Timestamp startedAt) { this.startedAt = startedAt; }
    
    public Timestamp getCompletedAt() { return completedAt; }
    public void setCompletedAt(Timestamp completedAt) { this.completedAt = completedAt; }
    
    public Timestamp getLastHeartbeat() { return lastHeartbeat; }
    public void setLastHeartbeat(Timestamp lastHeartbeat) { this.lastHeartbeat = lastHeartbeat; }
    
    public int getPriority() { return priority; }
    public void setPriority(int priority) { this.priority = priority; }
    
    public Timestamp getScheduledAfter() { return scheduledAfter; }
    public void setScheduledAfter(Timestamp scheduledAfter) { this.scheduledAfter = scheduledAfter; }
    
    public String getLastProcessedPath() { return lastProcessedPath; }
    public void setLastProcessedPath(String lastProcessedPath) { this.lastProcessedPath = lastProcessedPath; }
    
    public int getLastProcessedIndex() { return lastProcessedIndex; }
    public void setLastProcessedIndex(int lastProcessedIndex) { this.lastProcessedIndex = lastProcessedIndex; }
    
    public String getExtractPath() { return extractPath; }
    public void setExtractPath(String extractPath) { this.extractPath = extractPath; }

    public boolean isCancelRequested() { return cancelRequested; }
    public void setCancelRequested(boolean cancelRequested) { this.cancelRequested = cancelRequested; }
    
    /**
     * Checks if this is a retry (has previous progress).
     */
    public boolean isRetry() {
        return lastProcessedIndex > 0 || (lastProcessedPath != null && !lastProcessedPath.isEmpty());
    }
    
    /**
     * Checks if the job is in a terminal state.
     */
    public boolean isTerminal() {
        // COMPLETED_WITH_ERRORS is as final as COMPLETED -- the run finished and some
        // files were skipped. Omitting it let callers that gate on this method treat a
        // finished upload as still cancellable: RESTServices.cancelUploadJob would wave
        // the request past its guard, fail to cancel an immutable state, and report
        // "Unable to cancel upload job". The status only became storable when its column
        // was widened, which is why the gap went unnoticed.
        return "COMPLETED".equals(status)
                || "COMPLETED_WITH_ERRORS".equals(status)
                || "FAILED".equals(status)
                || "CANCELLED".equals(status);
    }

    public boolean canRetry() {
        return retryCount < maxRetries && ("FAILED".equals(status) || "CANCELLED".equals(status));
    }
    
    /**
     * Checks if the job appears to be stuck (no heartbeat in 5 minutes).
     */
    public boolean isStuck() {
        if (lastHeartbeat == null || !"PROCESSING".equals(status)) {
            return false;
        }
        long minutesSinceHeartbeat = (System.currentTimeMillis() - lastHeartbeat.getTime()) / (1000 * 60);
        return minutesSinceHeartbeat > 5;
    }
    
    /**
     * Gets the progress percentage (0-100) for the current upload phase.
     */
    public int getProgressPercentage() {
        String effectivePhase = getEffectivePhase();
        if ("COMPLETED".equals(status) || "COMPLETED_WITH_ERRORS".equals(status) || PHASE_COMPLETED.equals(effectivePhase)) {
            return 100;
        }
        if (PHASE_EXTRACTING.equals(effectivePhase)) {
            if (archiveSize <= 0L || archiveBytesRead <= 0L) {
                return 0;
            }
            long bounded = Math.min(archiveBytesRead, archiveSize);
            return (int) Math.min(100L, Math.round((bounded * 100.0) / archiveSize));
        }
        if (totalFilesFound <= 0) {
            return 0;
        }
        int safeProcessed = Math.max(0, Math.min(totalFilesProcessed, totalFilesFound));
        return (int) Math.min(100, Math.round((safeProcessed * 100.0) / totalFilesFound));
    }
    
    @Override
    public String toString() {
        return String.format(
            "UploadJob{id=%d, user=%d, space=%d, status=%s, progress=%d/%d (%d%%)}",
            id, userId, spaceId, status, totalFilesProcessed, totalFilesFound, getProgressPercentage()
        );
    }
}
