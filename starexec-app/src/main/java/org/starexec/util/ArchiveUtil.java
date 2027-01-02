package org.starexec.util;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.*;
import org.apache.commons.compress.archivers.ArchiveEntry;
import org.apache.commons.compress.archivers.ArchiveInputStream;
import org.apache.commons.compress.archivers.ArchiveStreamFactory;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.compress.utils.IOUtils;
import org.starexec.config.EnvironmentConfig;
import org.starexec.constants.R;
import org.starexec.logger.StarLogger;

/**
 * Contains helper methods for dealing with .zip files
 */
public class ArchiveUtil {

    private static final StarLogger log = StarLogger.getLogger(
        ArchiveUtil.class
    );

    /**
     * What a space or job XML upload tells its user when {@link #extractArchive(String)} could not extract the
     * archive.
     */
    public static final String NOT_EXTRACTED =
        "StarExec has failed to extract your uploaded file. It may be damaged, or it may have been refused for " +
        "safety.";

    /**
     * Gets the uncompressed size of an archive
     *
     * @param filePath The path to the file to get the size of
     * @return The size of the uncompressed archive, in bytes
     * @author Eric Burns
     */
    public static long getArchiveSize(String filePath) {
        if (filePath.endsWith(".zip")) {
            return getZipSize(filePath);
        } else if (filePath.endsWith(".tar")) {
            return getTarSize(filePath);
        } else if (filePath.endsWith(".tgz") || filePath.endsWith(".tar.gz")) {
            return getTarGzSize(filePath);
        } else {
            log.warn(
                String.format(
                    "Unsupported file extension for [%s] attempted to uncompress",
                    filePath
                )
            );
            return -1;
        }
    }

    /**
     * Gets the uncompressed size of a zip archive
     *
     * @param fileName The path to the file to get the size of
     * @return The size of the uncompressed zip archive, in bytes
     * @author Eric Burns
     */
    private static long getZipSize(String fileName) {
        try (ZipFile temp = new ZipFile(fileName)) {
            long answer = 0;
            Enumeration<ZipArchiveEntry> x = temp.getEntries();
            while (x.hasMoreElements()) {
                answer += x.nextElement().getSize();
            }
            return answer;
        } catch (Exception e) {
            log.error("getZipSize", e);
            return -1;
        }
    }

    /**
     * Gets the uncompressed size of a tar archive
     *
     * @param fileName The path to the file to get the size of
     * @return The size of the uncompressed tar archive, in bytes
     * @author Eric Burns
     */
    private static long getTarSize(String fileName) {
        try (
            InputStream is = new FileInputStream(fileName);
            BufferedInputStream bis = new BufferedInputStream(is);
            ArchiveInputStream ais =
                new ArchiveStreamFactory().createArchiveInputStream("tar", bis)
        ) {
            long answer = 0;
            ArchiveEntry entry;
            while ((entry = ais.getNextEntry()) != null) {
                answer += entry.getSize();
            }
            return answer;
        } catch (Exception e) {
            log.error("getTarSize", e);
            return -1;
        }
    }

    /**
     * Gets the APPROXIMATE uncompressed size of a tarGz archive. The actual value returned
     * is the size of the TAR file, which will be slightly larger than the size of the completely
     * unarchived file.
     *
     * @param fileName The path to the file to get the size of
     * @return The size of the uncompressed TAR file, in bytes
     * @author Eric Burns
     */
    //Returns the size of the TAR file and not the size of the un-archived files within
    private static long getTarGzSize(String fileName) {
        File archiveFile = new File(fileName);
        long compressedSize = archiveFile.length();
        long envMax = EnvironmentConfig.getUploadExtractionMaxUncompressedBytes();
        long hardCap = envMax > 0 ? envMax : 100L * 1024 * 1024 * 1024;
        long ratioCap = (compressedSize > 0 && compressedSize <= Long.MAX_VALUE / 1001L)
            ? compressedSize * 1001L + 1L
            : hardCap;
        long scanLimit = Math.min(hardCap, ratioCap);

        try (
            FileInputStream instream = new FileInputStream(archiveFile);
            GzipCompressorInputStream ginstream = new GzipCompressorInputStream(
                instream
            )
        ) {
            byte[] discard = new byte[8192];
            long answer = 0;
            int read;
            while ((read = ginstream.read(discard)) != -1) {
                answer += read;
                if (answer > scanLimit) {
                    return answer;
                }
            }
            return answer;
        } catch (Exception e) {
            log.error("getTarGzSize", e);
            return -1;
        }
    }

    private static long maxStreamingUncompressedBytes(long compressedSize) {
        long envMax = EnvironmentConfig.getUploadExtractionMaxUncompressedBytes();
        long hardCap = envMax > 0 ? envMax : 100L * 1024 * 1024 * 1024;
        if (compressedSize > 0 && compressedSize <= Long.MAX_VALUE / 1000L) {
            long ratioCap = Math.max(compressedSize * 1000L, 1024L * 1024L);
            return Math.min(hardCap, ratioCap);
        }
        return hardCap;
    }

    private static void validateArchiveRatio(String fileName, File archiveFile) {
        long compressedSize = archiveFile.length();
        long uncompressedSize = getArchiveSize(fileName);

        if (uncompressedSize > 0 && compressedSize > 0) {
            long compressionRatio = uncompressedSize / compressedSize;
            if (compressionRatio > 1000) {
                log.error(
                    String.format(
                        "Zip bomb detected: compression ratio %d:1 (compressed: %d bytes, uncompressed: %d bytes)",
                        compressionRatio,
                        compressedSize,
                        uncompressedSize
                    )
                );
                throw new SecurityException(
                    "Excessive compression ratio detected - possible zip bomb attack"
                );
            } else if (compressionRatio > 100) {
                log.warn(
                    String.format(
                        "High compression ratio detected: %d:1 (compressed: %d bytes, uncompressed: %d bytes)",
                        compressionRatio,
                        compressedSize,
                        uncompressedSize
                    )
                );
            }
        } else if (uncompressedSize < 0) {
            log.warn(
                "Could not determine uncompressed size for archive: " +
                    fileName +
                    " - enforcing streaming size cap"
            );
        }
    }

    private static Path resolveSafeTargetPath(File destDir, String entryName) throws IOException {
        if (entryName == null || entryName.isEmpty() || entryName.indexOf('\0') >= 0 || entryName.contains("..")) {
            log.warn("Path traversal attempt detected in archive entry: " + entryName);
            throw new SecurityException("Archive contains invalid path entry: " + entryName);
        }
        Path destPath = destDir.toPath().toAbsolutePath().normalize();
        Path targetPath = destPath.resolve(entryName).normalize();
        if (!targetPath.startsWith(destPath)) {
            throw new SecurityException(
                "Archive entry attempts to write outside destination directory: " + entryName
            );
        }
        String destCanonicalPath = destDir.getCanonicalPath();
        File outputFile = targetPath.toFile();
        String outputCanonicalPath = outputFile.getCanonicalPath();
        if (
            !outputCanonicalPath.startsWith(destCanonicalPath + File.separator) &&
            !outputCanonicalPath.equals(destCanonicalPath)
        ) {
            log.error(
                "Path traversal attack blocked: Entry '" +
                    entryName +
                    "' resolves to '" +
                    outputCanonicalPath +
                    "' outside destination '" +
                    destCanonicalPath +
                    "'"
            );
            throw new SecurityException(
                "Archive entry attempts to write outside destination directory: " + entryName
            );
        }
        return targetPath;
    }

    private static long copyBounded(
        InputStream in,
        File targetFile,
        long bytesWrittenSoFar,
        long maxTotalBytes,
        String entryName
    ) throws IOException {
        byte[] buffer = new byte[8192];
        long written = 0L;
        try (OutputStream out = new BufferedOutputStream(new FileOutputStream(targetFile))) {
            int read;
            while ((read = in.read(buffer)) != -1) {
                if (bytesWrittenSoFar + written + read > maxTotalBytes) {
                    throw new SecurityException(
                        "Archive uncompressed size limit exceeded at entry: " + entryName
                    );
                }
                out.write(buffer, 0, read);
                written += read;
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(targetFile.toPath());
            throw e;
        }
        return written;
    }

    private static void extractZipSafely(File archiveFile, File destDir, long maxTotalBytes) throws IOException {
        extractZipSafely(archiveFile, destDir, maxTotalBytes, ArchiveExtractor.MAX_ENTRIES);
    }

    static void extractZipSafely(File archiveFile, File destDir, long maxTotalBytes, int maxEntries) throws IOException {
        long totalWritten = 0L;
        int entryCount = 0;
        try (ZipFile zipFile = new ZipFile(archiveFile)) {
            Enumeration<ZipArchiveEntry> entries = zipFile.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                entryCount++;
                validateEntryCount(entryCount, maxEntries);
                String entryName = entry.getName();
                if (entry.isUnixSymlink()) {
                    log.warn("Symbolic link detected in archive: " + entryName);
                    throw new SecurityException("Archive contains symbolic link, which is not allowed: " + entryName);
                }
                Path targetPath = resolveSafeTargetPath(destDir, entryName);
                if (entry.isDirectory()) {
                    Files.createDirectories(targetPath);
                    applyPosixPermissions(targetPath, entry.getUnixMode());
                    continue;
                }
                Path parent = targetPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (Files.isSymbolicLink(targetPath)) {
                    throw new SecurityException("Target path is a symbolic link: " + entryName);
                }
                try (InputStream is = zipFile.getInputStream(entry)) {
                    totalWritten += copyBounded(is, targetPath.toFile(), totalWritten, maxTotalBytes, entryName);
                }
                applyPosixPermissions(targetPath, entry.getUnixMode());
            }
        }
    }

    private static void extractTarSafely(File archiveFile, File destDir, boolean gzip, long maxTotalBytes)
        throws IOException {
        extractTarSafely(archiveFile, destDir, gzip, maxTotalBytes, ArchiveExtractor.MAX_ENTRIES);
    }

    static void extractTarSafely(File archiveFile, File destDir, boolean gzip, long maxTotalBytes, int maxEntries)
        throws IOException {
        long totalWritten = 0L;
        int entryCount = 0;
        try (
            InputStream fis = new BufferedInputStream(Files.newInputStream(archiveFile.toPath()));
            InputStream decompressed = gzip ? new GzipCompressorInputStream(fis) : fis;
            TarArchiveInputStream tis = new TarArchiveInputStream(decompressed)
        ) {
            TarArchiveEntry entry;
            while ((entry = tis.getNextTarEntry()) != null) {
                entryCount++;
                validateEntryCount(entryCount, maxEntries);
                String entryName = entry.getName();
                if (entry.isSymbolicLink() || entry.isLink()) {
                    log.warn("Link entry detected in archive: " + entryName);
                    throw new SecurityException("Archive contains symbolic or hard link, which is not allowed: " + entryName);
                }
                if (!entry.isDirectory() && !entry.isFile()) {
                    throw new SecurityException("Archive contains unsupported special entry: " + entryName);
                }
                Path targetPath = resolveSafeTargetPath(destDir, entryName);
                if (entry.isDirectory()) {
                    Files.createDirectories(targetPath);
                    applyPosixPermissions(targetPath, entry.getMode());
                    continue;
                }
                Path parent = targetPath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                if (Files.isSymbolicLink(targetPath)) {
                    throw new SecurityException("Target path is a symbolic link: " + entryName);
                }
                totalWritten += copyBounded(tis, targetPath.toFile(), totalWritten, maxTotalBytes, entryName);
                applyPosixPermissions(targetPath, entry.getMode());
            }
        }
    }

    private static void validateEntryCount(int entryCount, int maxEntries) {
        int limit = maxEntries > 0 ? maxEntries : ArchiveExtractor.MAX_ENTRIES;
        if (entryCount > limit) {
            throw new SecurityException("Archive contains more than " + limit + " entries");
        }
    }

    /**
     * Restores standard 0777 POSIX permission bits (including executable bits) without setuid/setgid/sticky.
     */
    static void applyPosixPermissions(Path targetPath, int unixMode) throws IOException {
        if (Files.isSymbolicLink(targetPath)) {
            return;
        }
        int masked = unixMode & 0777;
        if (masked == 0) {
            return;
        }
        int safeMode = masked | 0600;
        if (Files.isDirectory(targetPath)) {
            safeMode |= 0700;
        }
        Set<PosixFilePermission> perms = EnumSet.noneOf(PosixFilePermission.class);
        if ((safeMode & 0400) != 0) perms.add(PosixFilePermission.OWNER_READ);
        if ((safeMode & 0200) != 0) perms.add(PosixFilePermission.OWNER_WRITE);
        if ((safeMode & 0100) != 0) perms.add(PosixFilePermission.OWNER_EXECUTE);
        if ((safeMode & 0040) != 0) perms.add(PosixFilePermission.GROUP_READ);
        if ((safeMode & 0020) != 0) perms.add(PosixFilePermission.GROUP_WRITE);
        if ((safeMode & 0010) != 0) perms.add(PosixFilePermission.GROUP_EXECUTE);
        if ((safeMode & 0004) != 0) perms.add(PosixFilePermission.OTHERS_READ);
        if ((safeMode & 0002) != 0) perms.add(PosixFilePermission.OTHERS_WRITE);
        if ((safeMode & 0001) != 0) perms.add(PosixFilePermission.OTHERS_EXECUTE);
        try {
            Files.setPosixFilePermissions(targetPath, perms);
        } catch (UnsupportedOperationException ignored) {
            if ((safeMode & 0100) != 0) {
                targetPath.toFile().setExecutable(true, (safeMode & 0011) == 0);
            }
        }
    }

    /**
     * Extracts an archive as the sandbox user, meaning the files extracted
     * will be owned by the sandbox user
     *
     * @param fileName The absolute path to the archive
     * @param destination The directory to place the output in
     * @return True on success and false otherwise
     */
    public static Boolean extractArchiveAsSandbox(
        String fileName,
        String destination
    ) {
        log.debug("ExtractingArchive for " + fileName);
        try {
            File archiveFile = new File(fileName);
            validateArchiveRatio(fileName, archiveFile);
            long maxTotalBytes = maxStreamingUncompressedBytes(archiveFile.length());

            File destDir = new File(destination);
            if (!destDir.exists()) {
                destDir.mkdirs();
                log.debug("Created destination directory: " + destination);
            }

            if (fileName.endsWith(".zip")) {
                log.debug("Extracting ZIP using pure Java (Apache Commons Compress)");
                extractZipSafely(archiveFile, destDir, maxTotalBytes);

                log.debug("Setting group permissions for extracted files");
                String[] chmodCmd = new String[] {
                    "chmod",
                    "-R",
                    "u+rwx,g+rwx",
                    destination,
                };
                String chmodResult = Util.executeCommand(chmodCmd);
                log.debug("chmod result: " + chmodResult);

                log.debug("Removing archive file: " + fileName);
                ArchiveUtil.removeArchive(fileName);
            } else if (fileName.endsWith(".tar")) {
                extractTarSafely(archiveFile, destDir, false, maxTotalBytes);
                ArchiveUtil.removeArchive(fileName);
                Util.chmodDirectory(destination, false);
            } else if (fileName.endsWith(".tar.gz") || fileName.endsWith(".tgz")) {
                extractTarSafely(archiveFile, destDir, true, maxTotalBytes);
                ArchiveUtil.removeArchive(fileName);
                Util.chmodDirectory(destination, false);
            } else {
                log.warn(
                    String.format(
                        "Unsupported file extension for [%s] attempted to uncompress",
                        fileName
                    )
                );
                return false;
            }

            log.debug(
                String.format(
                    "Successfully extracted [%s] to [%s]",
                    fileName,
                    destination
                )
            );
            return true;
        } catch (Exception e) {
            log.error("extractArchiveAsSandbox", e);
        }

        return false;
    }

    /**
     * Extracts/unpacks/uncompresses an archive file to a folder with the same name at the given destination.
     * This method supports .zip, .tar and .tar.gz files. Once the contents are extracted the original archive file
     * is deleted. Note if the extraction failed, some files/folders may have been partially created.
     *
     * @param fileName The full file path to the archive file
     * @param destination The full path to the folder to extract the file to
     * @return True if extraction was successful, false otherwise.
     * @author Tyler Jensen
     */
    public static Boolean extractArchive(String fileName, String destination) {
        log.debug("ExtractingArchive for " + fileName);
        try {
            File archiveFile = new File(fileName);
            validateArchiveRatio(fileName, archiveFile);
            long maxTotalBytes = maxStreamingUncompressedBytes(archiveFile.length());

            File destDir = new File(destination);
            if (!destDir.exists()) {
                destDir.mkdirs();
            }

            if (fileName.endsWith(".zip")) {
                extractZipSafely(archiveFile, destDir, maxTotalBytes);
                ArchiveUtil.removeArchive(fileName);
            } else if (fileName.endsWith(".tar")) {
                extractTarSafely(archiveFile, destDir, false, maxTotalBytes);
                ArchiveUtil.removeArchive(fileName);
            } else if (
                fileName.endsWith(".tar.gz") || fileName.endsWith(".tgz")
            ) {
                extractTarSafely(archiveFile, destDir, true, maxTotalBytes);
                ArchiveUtil.removeArchive(fileName);
                Util.chmodDirectory(destination, true);
            } else {
                log.warn(
                    String.format(
                        "Unsupported file extension for [%s] attempted to uncompress",
                        fileName
                    )
                );
                return false;
            }

            log.debug(
                String.format(
                    "Successfully extracted [%s] to [%s]",
                    fileName,
                    destination
                )
            );
            return true;
        } catch (Exception e) {
            log.error("extractArchive", e);
        }

        return false;
    }

    /**
     * Extracts/unpacks/uncompresses an archive file to the same folder the archive file exists within.
     * This method supports .zip, .tar and .tar.gz files. Once the contents are extracted the original archive file
     * is deleted. Note if the extraction failed, some files/folders may have been partially created.
     *
     * @param fileName The full file path to the archive file
     * @return true if the archive was extracted; false if it was not, for a reason this logs
     * @author Tyler Jensen
     */
    public static boolean extractArchive(String fileName) {
        try {
            String parent =
                new File(fileName).getParentFile().getCanonicalPath() +
                File.separator;
            return ArchiveUtil.extractArchive(fileName, parent);
        } catch (Exception e) {
            log.error("extractArchive", e);
            return false;
        }
    }

    /**
     * Checks the global remove archive setting and removes the archive file if the setting is true.
     *
     * @param fileName The path to the archive file to remove
     */
    private static void removeArchive(String fileName) {
        if (R.REMOVE_ARCHIVES) {
            if (new File(fileName).delete()) {
                log.debug("Cleaned up archive file: " + fileName);
            } else {
                log.warn("Failed to cleanup archive file: " + fileName);
            }
        }
    }

    /**
     * Adds a raw string to a zip archive, saving the string in a file specified by zipFileName
     *
     * @param zos
     * @param str
     * @param zipFileName
     * @throws Exception
     */
    public static void addStringToArchive(
        ZipArchiveOutputStream zos,
        String str,
        String zipFileName
    ) throws Exception {
        final byte[] data = str.getBytes(zos.getEncoding());
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(data);
        ZipArchiveEntry entry = new ZipArchiveEntry(zipFileName);
        entry.setSize(data.length);
        entry.setCrc(crc.getValue());
        entry.setMethod(ZipArchiveEntry.STORED);
        entry.setInternalAttributes(1);
        zos.putArchiveEntry(entry);
        zos.write(data, 0, data.length);
        zos.closeArchiveEntry();
    }

    /**
     * Adds the given file to the given output stream if and only if it was modified after some timestamp
     *
     * @param zos
     * @param srcFile
     * @param zipFileName
     * @param earlyDate Milliseconds since the epoch. Only get files modified after this (non-inclusive)
     * @return max of timestamp and earlyDate
     * @throws IOException
     */
    public static long addFileToArchive(
        ZipArchiveOutputStream zos,
        File srcFile,
        String zipFileName,
        long earlyDate
    ) throws IOException {
        long timestamp = srcFile.lastModified();
        if (timestamp > earlyDate) {
            addFileToArchive(zos, srcFile, zipFileName);
            return timestamp;
        }
        return earlyDate;
    }

    /**
     * Calculate Unix file permissions for file f
     * @param f File to calculate permissions for
     * @return Unix file permissions
     */
    private static int getUnixMode(File f) throws IOException {
        return (Integer) Files.getAttribute(f.toPath(), "unix:mode");
    }

    /**
     * Adds the given source file to the given zip output stream using the given name
     *
     * @param zos
     * @param srcFile
     * @param zipFileName
     * @return timestamp of file added
     * @throws IOException
     */
    public static long addFileToArchive(
        ZipArchiveOutputStream zos,
        File srcFile,
        String zipFileName
    ) throws IOException {
        ZipArchiveEntry entry = new ZipArchiveEntry(srcFile, zipFileName);
        try {
            long timestamp = srcFile.lastModified();
            zos.putArchiveEntry(entry);
            entry.setUnixMode(getUnixMode(srcFile));
            entry.setSize(srcFile.length());
            //entry.setInternalAttributes(Util.isBinaryFile(srcFile)?0:1);
            try (FileInputStream input = new FileInputStream(srcFile)) {
                IOUtils.copy(input, zos);
            }
            zos.closeArchiveEntry();
            return timestamp;
        } catch (java.io.FileNotFoundException e) {
            if (srcFile.getCanonicalPath().equals(srcFile.getAbsolutePath())) {
                throw e;
            }
            log.debug(
                "File not found exception probably broken symlink for: " +
                    srcFile.getAbsolutePath()
            );
            return -1;
        }
    }

    /**
     * Recursively adds the given directory to the given zipoutputstream, using the given name as the prefix
     * for all files that get added. Only add files that were modified after the specified time.
     *
     * @param zos
     * @param srcFile
     * @param zipFileName
     * @param earlyDate
     * @return max of earlyDate and timestamp of most recently modified file
     * @throws IOException
     */
    public static long addDirToArchive(
        ZipArchiveOutputStream zos,
        File srcFile,
        String zipFileName,
        long earlyDate
    ) throws IOException {
        long maxTime = earlyDate;
        final File[] files = srcFile.listFiles();
        if (files == null) {
            return maxTime;
        }
        for (File file : files) {
            final long t;
            final String fileName =
                zipFileName + File.separator + file.getName();
            if (file.isDirectory()) {
                t = addDirToArchive(zos, file, fileName, earlyDate);
            } else {
                t = addFileToArchive(zos, file, fileName, earlyDate);
            }

            if (t > maxTime) {
                maxTime = t;
            }
        }
        return maxTime;
    }

    /**
     * See addDirToArchive overload. All files are included with no date filter
     *
     * @param zos
     * @param srcFile
     * @param zipFileName
     * @throws IOException
     */
    public static long addDirToArchive(
        ZipArchiveOutputStream zos,
        File srcFile,
        String zipFileName
    ) throws IOException {
        return addDirToArchive(zos, srcFile, zipFileName, -1);
    }

    /**
     * Writes several files to one zip file at the location indicated by the given outputstream
     *
     * @param paths The list of files to add to the zip
     * @param output The outputstream to write to
     * @param baseName If not null or empty, all files will be in one directory with this name
     * @throws IOException
     */
    public static void createAndOutputZip(
        Iterable<File> paths,
        OutputStream output,
        String baseName
    ) throws IOException {
        createAndOutputZip(paths, output, baseName, false);
    }

    /**
     * Writes several files to one zip file at the location indicated by the given outputstream.
     * If uniquify is true, make sure all file names are unique by appending a number to each.
     *
     * @param paths The list of files to add to the zip
     * @param output The outputstream to write to
     * @param baseName If not null or empty, all files will be in one directory with this name
     * @throws IOException
     */
    public static void createAndOutputZip(
        Iterable<File> paths,
        OutputStream output,
        String baseName,
        boolean uniquify
    ) throws IOException {
        String newFileName = baseName;
        ZipArchiveOutputStream stream = new ZipArchiveOutputStream(output);
        Map<String, Integer> pathsSeen = new HashMap<>();
        for (File f : paths) {
            log.debug("adding new file to zip = " + f.getAbsolutePath());
            log.debug("directory status = " + f.isDirectory());
            if (Util.isNullOrEmpty(baseName)) {
                newFileName = f.getName();
            } else {
                newFileName = baseName + File.separator + f.getName();
            }

            if (pathsSeen.containsKey(newFileName)) {
                pathsSeen.put(newFileName, pathsSeen.get(newFileName) + 1);
            } else {
                pathsSeen.put(newFileName, 0);
            }

            if (uniquify) {
                newFileName = newFileName + "_" + pathsSeen.get(newFileName);
            }

            if (f.isDirectory()) {
                addDirToArchive(stream, f, newFileName);
            } else {
                addFileToArchive(stream, f, newFileName);
            }
        }
        stream.finish();
        stream.flush();
        stream.close();
    }

    /**
     * Writes a directory recursively to a zip file at the location indicated by the given output stream.
     *
     * @param path The directory or file to zip
     * @param output The outputstream to write to
     * @param baseName If not null or empty, all files will be in one directory with this name
     * @param removeTopLevel If true, includes all files in the given directory but not the directory itself. Basename
     * will
     * be IGNORED if this is true. It should be set to false if the desire is to simply rename the top level.
     * @throws Exception
     */
    public static void createAndOutputZip(
        File path,
        OutputStream output,
        String baseName,
        boolean removeTopLevel
    ) throws IOException {
        log.debug("Creating and outputting .zip file...");
        if (removeTopLevel) {
            File[] files = path.listFiles();
            List<File> f = Arrays.asList(files);
            createAndOutputZip(f, output, "");
            return;
        }
        ZipArchiveOutputStream stream = new ZipArchiveOutputStream(output);
        boolean dir = path.isDirectory();
        if (!Util.isNullOrEmpty(baseName)) {
            if (dir) {
                addDirToArchive(stream, path, baseName);
            } else {
                addFileToArchive(
                    stream,
                    path,
                    baseName + File.separator + path.getName()
                );
            }
        } else {
            if (dir) {
                addDirToArchive(stream, path, path.getName());
            } else {
                addFileToArchive(stream, path, path.getName());
            }
        }
        stream.close();
    }
}
