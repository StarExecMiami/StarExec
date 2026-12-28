package org.starexec.backend;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * Safely reads solver-writable backend artifact files (status.json, stats.json,
 * cpu-topology.json, var.out, watcher.out, attributes.txt) while refusing symlinks,
 * non-regular files (FIFOs/devices/directories), and payloads exceeding an explicit byte cap.
 */
public final class SafeArtifactFiles {

    public static final long MAX_STATUS_JSON_BYTES = 64L * 1024L;
    public static final long MAX_STATS_JSON_BYTES = 256L * 1024L;
    public static final long MAX_TOPOLOGY_JSON_BYTES = 512L * 1024L;
    public static final long MAX_ATTRIBUTES_BYTES = 1024L * 1024L;
    public static final long MAX_VAR_OUT_BYTES = 1024L * 1024L;
    public static final long MAX_WATCHER_OUT_BYTES = 2L * 1024L * 1024L;

    private SafeArtifactFiles() {}

    /** Raised when an artifact path is a symlink, non-regular file, or exceeds the size cap. */
    public static final class UnsafeArtifactException extends IOException {
        public UnsafeArtifactException(String message) {
            super(message);
        }
    }

    /**
     * Reads a regular non-symlink UTF-8 artifact file capped at {@code maxBytes}.
     *
     * @throws UnsafeArtifactException if the file is a symlink, not a regular file, or exceeds {@code maxBytes}
     * @throws IOException             on other I/O errors
     */
    public static String readBoundedUtf8(Path path, long maxBytes) throws IOException {
        byte[] bytes = readBoundedBytes(path, maxBytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    /**
     * Reads all UTF-8 lines of a regular non-symlink artifact file capped at {@code maxBytes}.
     */
    public static List<String> readBoundedLines(Path path, long maxBytes) throws IOException {
        byte[] bytes = readBoundedBytes(path, maxBytes);
        List<String> lines = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static byte[] readBoundedBytes(Path path, long maxBytes) throws IOException {
        if (path == null) {
            throw new UnsafeArtifactException("Artifact path is null");
        }
        BasicFileAttributes attrs = Files.readAttributes(
            path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attrs.isSymbolicLink()) {
            throw new UnsafeArtifactException("Refusing to read symbolic link artifact: " + path.getFileName());
        }
        if (!attrs.isRegularFile()) {
            throw new UnsafeArtifactException("Refusing to read non-regular artifact: " + path.getFileName());
        }
        if (attrs.size() > maxBytes) {
            throw new UnsafeArtifactException(
                "Refusing to read oversized artifact " + path.getFileName()
                    + " (" + attrs.size() + " bytes > " + maxBytes + " byte cap)");
        }

        // Open with LinkOption.NOFOLLOW_LINKS to avoid TOCTOU symlink replacement where supported,
        // and enforce maxBytes while streaming in case the file grows during the read.
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(attrs.size(), 8192L));
        byte[] buffer = new byte[8192];
        long total = 0L;
        try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new UnsafeArtifactException(
                        "Refusing to read artifact " + path.getFileName()
                            + ": exceeded " + maxBytes + " byte cap while reading");
                }
                out.write(buffer, 0, read);
            }
        }
        return out.toByteArray();
    }
}
