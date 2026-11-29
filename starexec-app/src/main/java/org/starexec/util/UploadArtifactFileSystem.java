package org.starexec.util;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * Symlink-safe filesystem operations for upload-owned artifacts.
 */
public final class UploadArtifactFileSystem {
    private UploadArtifactFileSystem() {}

    /**
     * Copies a regular, non-symlink file from an extraction tree into a persistent destination
     * tree, preserving its relative path without tripping over cross-filesystem moves (EXDEV).
     */
    public static Path copyRegularFileToRoot(Path sourceFile, Path extractRoot, Path destinationRoot)
        throws IOException {
        if (sourceFile == null || extractRoot == null || destinationRoot == null) {
            throw new IOException("sourceFile, extractRoot, and destinationRoot are required");
        }
        if (Files.isSymbolicLink(sourceFile) || !Files.isRegularFile(sourceFile, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("refusing to copy non-regular or symlink file: " + sourceFile);
        }
        Path normalizedExtractRoot = extractRoot.toAbsolutePath().normalize();
        Path normalizedSource = sourceFile.toAbsolutePath().normalize();
        if (!normalizedSource.startsWith(normalizedExtractRoot) || normalizedSource.equals(normalizedExtractRoot)) {
            throw new IOException("source file is outside extraction root: " + normalizedSource);
        }
        Path relative = normalizedExtractRoot.relativize(normalizedSource);
        Path normalizedDestRoot = destinationRoot.toAbsolutePath().normalize();
        Path target = normalizedDestRoot.resolve(relative).normalize();
        if (!target.startsWith(normalizedDestRoot) || target.equals(normalizedDestRoot)) {
            throw new IOException("target path escapes destination root: " + target);
        }
        if (target.getParent() != null) {
            Files.createDirectories(target.getParent());
        }
        Files.copy(normalizedSource, target, StandardCopyOption.REPLACE_EXISTING);
        return target;
    }

    /**
     * Moves a directory within a filesystem atomically when possible, falling back to a recursive
     * symlink-safe copy-and-delete when source and destination reside on different filesystems.
     */
    public static void moveDirectoryAcrossFilesystems(Path sourceDir, Path targetDir) throws IOException {
        try {
            Files.move(sourceDir, targetDir, StandardCopyOption.ATOMIC_MOVE);
            return;
        } catch (AtomicMoveNotSupportedException e) {
            // Fall through to plain move or cross-filesystem copy below.
        }
        try {
            Files.move(sourceDir, targetDir);
        } catch (FileSystemException exdevOrCrossDevice) {
            copyDirectoryWithoutFollowingLinks(sourceDir, targetDir);
            deleteDirectoryWithoutFollowingLinks(sourceDir);
        }
    }

    private static void copyDirectoryWithoutFollowingLinks(Path sourceDir, Path targetDir) throws IOException {
        Path normalizedSource = sourceDir.toAbsolutePath().normalize();
        Path normalizedTarget = targetDir.toAbsolutePath().normalize();
        Files.walkFileTree(normalizedSource, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("refusing to copy unsafe directory: " + dir);
                }
                Path relative = normalizedSource.relativize(dir);
                Files.createDirectories(normalizedTarget.resolve(relative));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("refusing to copy unsafe file: " + file);
                }
                Path relative = normalizedSource.relativize(file);
                Path dst = normalizedTarget.resolve(relative);
                if (dst.getParent() != null) {
                    Files.createDirectories(dst.getParent());
                }
                Files.copy(file, dst, StandardCopyOption.REPLACE_EXISTING);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    public static void deleteFileWithoutFollowingLinks(Path file) throws IOException {
        if (Files.isSymbolicLink(file)) {
            throw new IOException("refusing to delete symlink artifact: " + file);
        }
        Files.deleteIfExists(file);
    }

    public static void deleteDirectoryWithoutFollowingLinks(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(file)) {
                    throw new IOException("refusing to delete directory containing symlink: " + file);
                }
                Files.delete(file);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("refusing to delete unsafe directory: " + dir);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                if (exc != null) {
                    throw exc;
                }
                Files.delete(dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
