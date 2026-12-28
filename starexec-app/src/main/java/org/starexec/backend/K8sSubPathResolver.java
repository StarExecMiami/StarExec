package org.starexec.backend;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Resolves a {@link PairMountManifest} into scoped Kubernetes {@code subPath} volume mounts
 * backed by the shared {@code starexec-data} PVC while enforcing strict security invariants:
 *
 * <ul>
 *   <li>No mount ever exposes the root {@code /app/data} volume or empty {@code subPath}.</li>
 *   <li>All inputs, control scripts, solvers, benchmarks, and processors are mounted
 *       {@code readOnly: true}, and verified to exist without following symlinks so kubelet
 *       never synthesizes ghost directories on NFS.</li>
 *   <li>All writable pair directories ({@code monitorDir}, {@code pairOutputDir}, optional
 *       {@code buildStagingDir}) are pre-created as real non-symlink directories from the
 *       application container before Job submission.</li>
 *   <li>Benchmark secondary dependencies follow a deterministic 3-level strategy:
 *       exact file mounts ({@code <= 16}), upload-scoped parent directory mounts
 *       ({@code <= 32} distinct dirs at depth {@code >= 3} under {@code Benchmarks/}),
 *       or a dedicated read-only sibling staging directory ({@code jobin/deps_<pairId>})
 *       outside any writable mount.</li>
 *   <li>Redundant child read-only mounts covered by a mounted read-only ancestor are pruned,
 *       and any overlap between read-only and writable mounts fails closed.</li>
 * </ul>
 */
public final class K8sSubPathResolver {

    public static final int MAX_EXACT_DEPENDENCY_MOUNTS = 16;
    public static final int MAX_GROUPED_DEPENDENCY_PARENT_DIRS = 32;
    public static final int MIN_BENCHMARK_GROUP_DEPTH = 3;
    public static final int MIN_WRITABLE_MOUNT_DEPTH = 2;
    public static final int MAX_STAGED_DEPENDENCY_FILES = 10_000;
    public static final long MAX_STAGED_DEPENDENCY_BYTES = 2L * 1024L * 1024L * 1024L;

    private static final String DEPEND_SEPARATOR = ",,,";

    private K8sSubPathResolver() {}

    public record ResolvedMount(String mountPath, String subPath, boolean readOnly) {}

    public record ResolvedMountPlan(List<ResolvedMount> mounts, Path stagedDepsDir, Path stagedDependFile) {}

    private record CandidateMount(String mountPath, String subPath, boolean directory, boolean fixedTarget) {}

    /**
     * Converts {@code target} into a normalized POSIX relative {@code subPath} under
     * {@code dataRoot}, rejecting null bytes, traversal segments, non-absolute paths,
     * the data root itself, or paths outside {@code dataRoot}.
     */
    public static String toRelativeSubPath(Path dataRoot, Path target) {
        Objects.requireNonNull(dataRoot, "dataRoot");
        if (target == null) {
            throw new IllegalArgumentException("Mount target path must not be null");
        }
        String raw = target.toString();
        if (raw.isEmpty() || raw.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("Mount target path is empty or contains null byte");
        }
        if (!dataRoot.isAbsolute() || !target.isAbsolute()) {
            throw new IllegalArgumentException("Mount paths must be absolute: " + target);
        }
        for (Path part : target) {
            String name = part.toString();
            if ("..".equals(name) || ".".equals(name)) {
                throw new IllegalArgumentException("Mount path must not contain traversal segments: " + target);
            }
        }
        Path normRoot = dataRoot.normalize();
        Path normTarget = target.normalize();
        if (normTarget.equals(normRoot)) {
            throw new IllegalArgumentException("Refusing to mount shared data root without subPath: " + target);
        }
        if (!normTarget.startsWith(normRoot)) {
            throw new IllegalArgumentException(
                    "Mount path escapes data root (" + normRoot + "): " + target);
        }
        Path rel = normRoot.relativize(normTarget);
        StringBuilder sb = new StringBuilder();
        for (Path part : rel) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(part.toString());
        }
        String subPath = sb.toString();
        if (subPath.isEmpty()) {
            throw new IllegalArgumentException("Resolved subPath must not be empty for " + target);
        }
        return subPath;
    }

    /**
     * Resolves {@code manifest} against {@code dataRoot}, pre-creating writable pair
     * directories and validating every read-only mount without following symlinks.
     */
    public static ResolvedMountPlan resolve(Path dataRoot, String containerMountRoot, PairMountManifest manifest)
            throws IOException {
        Objects.requireNonNull(dataRoot, "dataRoot");
        Objects.requireNonNull(manifest, "manifest");
        String normContainerRoot = normalizeContainerRoot(containerMountRoot);
        Path normRoot = dataRoot.toAbsolutePath().normalize();

        // 1. Pre-create and validate writable pair directories (fail-closed on symlink or non-dir).
        List<ResolvedMount> rwMounts = new ArrayList<>();
        Set<String> seenRwMountPaths = new LinkedHashSet<>();
        addWritableDir(normRoot, normContainerRoot, manifest.monitorDir(), rwMounts, seenRwMountPaths);
        addWritableDir(normRoot, normContainerRoot, manifest.pairOutputDir(), rwMounts, seenRwMountPaths);
        if (manifest.buildStagingDir() != null) {
            addWritableDir(normRoot, normContainerRoot, manifest.buildStagingDir(), rwMounts, seenRwMountPaths);
        }

        // 2. Validate mandatory read-only control/input paths (NOFOLLOW_LINKS, no ghost subPaths).
        List<CandidateMount> roCandidates = new ArrayList<>();
        roCandidates.add(validateRoMount(normRoot, normContainerRoot, manifest.sgeScriptsDir(), true));
        roCandidates.add(validateRoMount(normRoot, normContainerRoot, manifest.scriptPath(), false));
        roCandidates.add(validateRoMount(normRoot, normContainerRoot, manifest.primaryBenchPath(), false));

        for (Path solverDir : deduplicatePaths(manifest.solverDirs())) {
            roCandidates.add(validateRoMount(normRoot, normContainerRoot, solverDir, true));
        }
        for (Path procDir : deduplicatePaths(manifest.processorDirs())) {
            roCandidates.add(validateRoMount(normRoot, normContainerRoot, procDir, true));
        }

        // 3. Resolve optional depend file and 3-level secondary benchmark dependencies.
        Path dependFile = manifest.dependFilePath();
        boolean dependFilePresent = false;
        if (dependFile != null && Files.exists(dependFile, LinkOption.NOFOLLOW_LINKS)) {
            validateNoSymlinkChain(normRoot, dependFile);
            BasicFileAttributes attrs = Files.readAttributes(
                    dependFile, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                throw new IOException("Dependency file is not a regular non-symlink file: " + dependFile);
            }
            dependFilePresent = true;
        }

        List<Path> secondaryDeps = deduplicatePaths(manifest.secondaryBenchPaths());
        Path stagedDepsDir = null;
        Path stagedDependFile = null;

        if (secondaryDeps.isEmpty()) {
            if (dependFilePresent) {
                roCandidates.add(validateRoMount(normRoot, normContainerRoot, dependFile, false));
            }
        } else if (secondaryDeps.size() <= MAX_EXACT_DEPENDENCY_MOUNTS) {
            // Level 1: exact file read-only subPath mounts.
            if (dependFilePresent) {
                roCandidates.add(validateRoMount(normRoot, normContainerRoot, dependFile, false));
            }
            for (Path dep : secondaryDeps) {
                roCandidates.add(validateRoMount(normRoot, normContainerRoot, dep, false));
            }
        } else {
            // Level 2: attempt to group into <= 32 distinct valid upload-scoped parent directories.
            List<Path> groupedDirs = tryGroupBenchmarkParentDirs(normRoot, secondaryDeps);
            if (groupedDirs != null && groupedDirs.size() <= MAX_GROUPED_DEPENDENCY_PARENT_DIRS) {
                if (dependFilePresent) {
                    roCandidates.add(validateRoMount(normRoot, normContainerRoot, dependFile, false));
                }
                for (Path dir : groupedDirs) {
                    roCandidates.add(validateRoMount(normRoot, normContainerRoot, dir, true));
                }
            } else {
                // Level 3: stage into dedicated read-only sibling directory outside monitorDir RW.
                StagedDependencies staged = stageSecondaryDependencies(
                        normRoot, normContainerRoot, manifest.pairId(), secondaryDeps,
                        dependFilePresent ? dependFile : null);
                stagedDepsDir = staged.stagedDepsDir();
                stagedDependFile = staged.stagedDependFile();

                String stagedDirSub = toRelativeSubPath(normRoot, stagedDepsDir);
                roCandidates.add(new CandidateMount(
                        normContainerRoot + "/" + stagedDirSub, stagedDirSub, true, true));
                if (dependFilePresent && stagedDependFile != null) {
                    String origDependSub = toRelativeSubPath(normRoot, dependFile);
                    String stagedDependSub = toRelativeSubPath(normRoot, stagedDependFile);
                    roCandidates.add(new CandidateMount(
                            normContainerRoot + "/" + origDependSub, stagedDependSub, false, true));
                }
            }
        }

        // 4. Prune redundant child read-only mounts covered by a kept read-only directory ancestor.
        List<ResolvedMount> prunedRo = pruneRedundantReadOnlyMounts(roCandidates);

        // 5. Enforce zero RO/RW overlap and zero duplicate mountPaths (fail-closed).
        validateZeroOverlapAndDuplicates(normContainerRoot, prunedRo, rwMounts);

        List<ResolvedMount> allMounts = new ArrayList<>(prunedRo.size() + rwMounts.size());
        allMounts.addAll(prunedRo);
        allMounts.addAll(rwMounts);
        return new ResolvedMountPlan(List.copyOf(allMounts), stagedDepsDir, stagedDependFile);
    }

    /**
     * Best-effort cleanup of Level 3 staged dependency artifacts ({@code jobin/deps_<pairId>}
     * and {@code jobin/depend_<pairId>.isolated.txt}) without following symlinks.
     */
    public static void cleanupStagedDependencies(Path dataRoot, int pairId) {
        if (dataRoot == null || pairId <= 0) {
            return;
        }
        Path normRoot = dataRoot.toAbsolutePath().normalize();
        Path jobin = normRoot.resolve("jobin");
        Path stagedDir = jobin.resolve("deps_" + pairId);
        Path stagedDependFile = jobin.resolve("depend_" + pairId + ".isolated.txt");

        try {
            if (Files.exists(stagedDependFile, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(stagedDependFile);
            }
        } catch (IOException ignored) {
            // Best-effort cleanup.
        }

        try {
            if (Files.exists(stagedDir, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(
                        stagedDir, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink() || !attrs.isDirectory()) {
                    Files.deleteIfExists(stagedDir);
                } else {
                    Files.walkFileTree(stagedDir, new SimpleFileVisitor<>() {
                        @Override
                        public FileVisitResult visitFile(Path file, BasicFileAttributes fileAttrs)
                                throws IOException {
                            Files.deleteIfExists(file);
                            return FileVisitResult.CONTINUE;
                        }

                        @Override
                        public FileVisitResult postVisitDirectory(Path dir, IOException exc)
                                throws IOException {
                            Files.deleteIfExists(dir);
                            return FileVisitResult.CONTINUE;
                        }
                    });
                }
            }
        } catch (IOException ignored) {
            // Best-effort cleanup.
        }
    }

    private static String normalizeContainerRoot(String containerMountRoot) {
        if (containerMountRoot == null || containerMountRoot.isBlank() || !containerMountRoot.startsWith("/")) {
            throw new IllegalArgumentException("Invalid containerMountRoot: " + containerMountRoot);
        }
        String trimmed = containerMountRoot;
        while (trimmed.length() > 1 && trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed;
    }

    private static void addWritableDir(Path normRoot, String normContainerRoot, Path dir,
                                       List<ResolvedMount> rwMounts, Set<String> seenRwMountPaths)
            throws IOException {
        String subPath = toRelativeSubPath(normRoot, dir);
        if (Path.of(subPath).getNameCount() < MIN_WRITABLE_MOUNT_DEPTH) {
            throw new IllegalArgumentException(
                    "Refusing to mount top-level shared directory writable: " + subPath);
        }
        Path resolved = normRoot.resolve(subPath);
        ensureRealWritableDirectory(normRoot, resolved);
        String mountPath = normContainerRoot + "/" + subPath;
        if (seenRwMountPaths.add(mountPath)) {
            rwMounts.add(new ResolvedMount(mountPath, subPath, false));
        }
    }

    private static void ensureRealWritableDirectory(Path normRoot, Path targetDir) throws IOException {
        Path rel = normRoot.relativize(targetDir);
        Path cursor = normRoot;
        for (Path part : rel) {
            cursor = cursor.resolve(part);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)) {
                BasicFileAttributes attrs = Files.readAttributes(
                        cursor, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                if (attrs.isSymbolicLink()) {
                    throw new IOException("Refusing to use symlink as writable mount directory: " + cursor);
                }
                if (!attrs.isDirectory()) {
                    throw new IOException("Writable mount path exists as non-directory: " + cursor);
                }
            } else {
                Files.createDirectory(cursor);
            }
        }
    }

    private static CandidateMount validateRoMount(Path normRoot, String normContainerRoot,
                                                  Path target, boolean requireDirectory) throws IOException {
        String subPath = toRelativeSubPath(normRoot, target);
        Path resolved = normRoot.resolve(subPath);
        validateNoSymlinkChain(normRoot, resolved);
        if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Mandatory read-only mount target does not exist: " + resolved);
        }
        BasicFileAttributes attrs = Files.readAttributes(
                resolved, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink()) {
            throw new IOException("Refusing to mount symlink read-only target: " + resolved);
        }
        if (requireDirectory && !attrs.isDirectory()) {
            throw new IOException("Expected directory for read-only mount target: " + resolved);
        }
        if (!requireDirectory && !attrs.isRegularFile() && !attrs.isDirectory()) {
            throw new IOException("Unsupported file type for read-only mount target: " + resolved);
        }
        return new CandidateMount(normContainerRoot + "/" + subPath, subPath, attrs.isDirectory(), false);
    }

    private static void validateNoSymlinkChain(Path normRoot, Path target) throws IOException {
        Path normTarget = target.toAbsolutePath().normalize();
        if (!normTarget.startsWith(normRoot)) {
            throw new IllegalArgumentException("Path escapes data root: " + target);
        }
        Path rel = normRoot.relativize(normTarget);
        Path cursor = normRoot;
        for (Path part : rel) {
            cursor = cursor.resolve(part);
            if (Files.exists(cursor, LinkOption.NOFOLLOW_LINKS)
                    && Files.isSymbolicLink(cursor)) {
                throw new IOException("Refusing to traverse symbolic link component: " + cursor);
            }
        }
    }

    /**
     * Attempts to collapse secondary benchmark files into their immediate parent directories,
     * requiring every parent directory to stay at depth >= 3 under {@code Benchmarks/}
     * ({@code Benchmarks/<ownerId>/<uploadDir>/...}). Returns {@code null} if any dependency
     * cannot be safely grouped at upload depth.
     */
    private static List<Path> tryGroupBenchmarkParentDirs(Path normRoot, List<Path> secondaryDeps)
            throws IOException {
        Set<Path> parentDirs = new LinkedHashSet<>();
        for (Path dep : secondaryDeps) {
            String subPath = toRelativeSubPath(normRoot, dep);
            Path resolved = normRoot.resolve(subPath);
            validateNoSymlinkChain(normRoot, resolved);
            if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(resolved)) {
                throw new IOException("Secondary benchmark dependency is missing or symlink: " + resolved);
            }
            Path rel = Path.of(subPath);
            Path parentRel = rel.getParent();
            if (parentRel == null || parentRel.getNameCount() < MIN_BENCHMARK_GROUP_DEPTH
                    || !"Benchmarks".equals(parentRel.getName(0).toString())) {
                return null;
            }
            parentDirs.add(normRoot.resolve(parentRel));
        }

        // Prune subdirectories already covered by an ancestor directory within the same upload.
        List<Path> sorted = new ArrayList<>(parentDirs);
        sorted.sort(Comparator.comparingInt(Path::getNameCount));
        List<Path> pruned = new ArrayList<>();
        for (Path dir : sorted) {
            boolean covered = false;
            for (Path kept : pruned) {
                if (dir.startsWith(kept)) {
                    covered = true;
                    break;
                }
            }
            if (!covered) {
                pruned.add(dir);
            }
        }
        return pruned;
    }

    private record StagedDependencies(Path stagedDepsDir, Path stagedDependFile) {}

    private static StagedDependencies stageSecondaryDependencies(
            Path normRoot, String normContainerRoot, int pairId,
            List<Path> secondaryDeps, Path originalDependFile) throws IOException {
        if (secondaryDeps.size() > MAX_STAGED_DEPENDENCY_FILES) {
            throw new IOException("Secondary benchmark dependency count (" + secondaryDeps.size()
                    + ") exceeds staging limit (" + MAX_STAGED_DEPENDENCY_FILES + ")");
        }

        // Clean any stale staging from a prior attempt before recreating.
        cleanupStagedDependencies(normRoot, pairId);

        Path jobin = normRoot.resolve("jobin");
        ensureRealWritableDirectory(normRoot, jobin);
        Path stagedDir = jobin.resolve("deps_" + pairId);
        ensureRealWritableDirectory(normRoot, stagedDir);

        Map<Path, String> sourceToContainerPath = new LinkedHashMap<>();
        long totalBytes = 0L;
        int index = 0;
        for (Path dep : secondaryDeps) {
            String subPath = toRelativeSubPath(normRoot, dep);
            Path resolved = normRoot.resolve(subPath);
            validateNoSymlinkChain(normRoot, resolved);
            if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Secondary benchmark dependency does not exist: " + resolved);
            }
            BasicFileAttributes attrs = Files.readAttributes(
                    resolved, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || !attrs.isRegularFile()) {
                throw new IOException("Secondary benchmark dependency is not a regular file: " + resolved);
            }
            totalBytes += attrs.size();
            if (totalBytes > MAX_STAGED_DEPENDENCY_BYTES) {
                cleanupStagedDependencies(normRoot, pairId);
                throw new IOException("Secondary benchmark dependencies exceed staging byte limit ("
                        + MAX_STAGED_DEPENDENCY_BYTES + " bytes)");
            }
            String safeBaseName = sanitizeFileName(resolved.getFileName().toString());
            String stagedName = String.format("%05d_%s", index++, safeBaseName);
            Path dest = stagedDir.resolve(stagedName);
            try {
                Files.createLink(dest, resolved);
            } catch (IOException | UnsupportedOperationException e) {
                Files.copy(resolved, dest, StandardCopyOption.REPLACE_EXISTING, LinkOption.NOFOLLOW_LINKS);
            }
            String stagedContainerPath = normContainerRoot + "/jobin/deps_" + pairId + "/" + stagedName;
            sourceToContainerPath.put(resolved, stagedContainerPath);
        }

        Path stagedDependFile = null;
        if (originalDependFile != null) {
            stagedDependFile = jobin.resolve("depend_" + pairId + ".isolated.txt");
            List<String> origLines = Files.readAllLines(originalDependFile, StandardCharsets.UTF_8);
            StringBuilder rewritten = new StringBuilder();
            for (String line : origLines) {
                if (line.isEmpty()) {
                    continue;
                }
                int sepIdx = line.indexOf(DEPEND_SEPARATOR);
                if (sepIdx <= 0) {
                    throw new IOException("Malformed dependency file line in " + originalDependFile);
                }
                Path origSrc = Path.of(line.substring(0, sepIdx)).toAbsolutePath().normalize();
                String relDest = line.substring(sepIdx + DEPEND_SEPARATOR.length());
                String stagedContainerPath = sourceToContainerPath.get(origSrc);
                if (stagedContainerPath == null) {
                    throw new IOException("Dependency entry missing from staged set: " + origSrc);
                }
                rewritten.append(stagedContainerPath).append(DEPEND_SEPARATOR).append(relDest).append('\n');
            }
            Files.writeString(stagedDependFile, rewritten.toString(), StandardCharsets.UTF_8);
        }

        return new StagedDependencies(stagedDir, stagedDependFile);
    }

    private static String sanitizeFileName(String name) {
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (cleaned.isEmpty() || ".".equals(cleaned) || "..".equals(cleaned)) {
            return "dep";
        }
        return cleaned.length() > 120 ? cleaned.substring(cleaned.length() - 120) : cleaned;
    }

    private static List<ResolvedMount> pruneRedundantReadOnlyMounts(List<CandidateMount> candidates) {
        // Sort shallowest paths first, directories before files at identical path.
        List<CandidateMount> sorted = new ArrayList<>(candidates);
        sorted.sort(Comparator
                .comparingInt((CandidateMount c) -> Path.of(c.mountPath()).getNameCount())
                .thenComparing(c -> !c.directory()));

        List<CandidateMount> kept = new ArrayList<>();
        for (CandidateMount candidate : sorted) {
            Path candPath = Path.of(candidate.mountPath());
            boolean redundant = false;
            for (CandidateMount existing : kept) {
                Path existPath = Path.of(existing.mountPath());
                if (candPath.equals(existPath)) {
                    // Exact duplicate mountPath: keep first unless fixedTarget overrides subPath.
                    redundant = true;
                    break;
                }
                if (!candidate.fixedTarget() && existing.directory() && candPath.startsWith(existPath)) {
                    redundant = true;
                    break;
                }
            }
            if (!redundant) {
                kept.add(candidate);
            }
        }
        return kept.stream()
                .map(c -> new ResolvedMount(c.mountPath(), c.subPath(), true))
                .toList();
    }

    private static void validateZeroOverlapAndDuplicates(
            String normContainerRoot, List<ResolvedMount> roMounts, List<ResolvedMount> rwMounts) {
        Set<String> allMountPaths = new LinkedHashSet<>();
        for (ResolvedMount m : roMounts) {
            validateSingleMount(normContainerRoot, m, allMountPaths);
        }
        for (ResolvedMount m : rwMounts) {
            validateSingleMount(normContainerRoot, m, allMountPaths);
        }

        for (ResolvedMount ro : roMounts) {
            Path roPath = Path.of(ro.mountPath());
            for (ResolvedMount rw : rwMounts) {
                Path rwPath = Path.of(rw.mountPath());
                if (roPath.equals(rwPath) || roPath.startsWith(rwPath) || rwPath.startsWith(roPath)) {
                    throw new IllegalArgumentException(
                            "Read-only mount (" + ro.mountPath()
                                    + ") overlaps writable mount (" + rw.mountPath() + ")");
                }
            }
        }

        // Also reject overlapping writable mounts pointing at nested paths unless distinct.
        for (int i = 0; i < rwMounts.size(); i++) {
            Path a = Path.of(rwMounts.get(i).mountPath());
            for (int j = i + 1; j < rwMounts.size(); j++) {
                Path b = Path.of(rwMounts.get(j).mountPath());
                if (a.equals(b)) {
                    throw new IllegalArgumentException("Duplicate writable mount path: " + a);
                }
            }
        }
    }

    private static void validateSingleMount(String normContainerRoot, ResolvedMount m, Set<String> seen) {
        if (m.subPath() == null || m.subPath().isEmpty() || normContainerRoot.equals(m.mountPath())) {
            throw new IllegalArgumentException("Refusing root/empty subPath mount: " + m);
        }
        if (!seen.add(m.mountPath())) {
            throw new IllegalArgumentException("Duplicate container mountPath: " + m.mountPath());
        }
    }

    private static List<Path> deduplicatePaths(List<Path> paths) {
        if (paths == null || paths.isEmpty()) {
            return List.of();
        }
        Set<Path> unique = new LinkedHashSet<>();
        for (Path p : paths) {
            if (p != null) {
                unique.add(p);
            }
        }
        return List.copyOf(unique);
    }
}
