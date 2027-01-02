package org.starexec.test.unit.util;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream;
import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.starexec.util.ArchiveExtractor;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ArchiveExtractorTest {

    private Path tempDir;

    @BeforeEach
    public void setUp() throws IOException {
        tempDir = Files.createTempDirectory("archive-test-");
    }

    @AfterEach
    public void tearDown() {
        FileUtils.deleteQuietly(tempDir.toFile());
    }

    @Test
    public void cleanupRemovesExtractionDirectory() throws IOException {
        Path extractDir = tempDir.resolve("extract");
        Files.createDirectories(extractDir);
        Files.createFile(extractDir.resolve("test.txt"));

        assertTrue(ArchiveExtractor.cleanup(extractDir.toString()));
        assertFalse(Files.exists(extractDir));
    }

    @Test
    public void extractTarGzUsesInProcessExtraction() throws Exception {
        Path archive = createTarGzArchive("bench/file1.p", "content-1", "bench/file2.p", "content-2");
        Path extractDir = tempDir.resolve("out");
        AtomicInteger extractedCount = new AtomicInteger();

        ArchiveExtractor.extractWithCleanup(
            archive.toString(),
            extractDir,
            extractedCount,
            ArchiveExtractor.ExtractionSettings.defaults().withTimeoutSeconds(30)
        );

        assertTrue(Files.exists(extractDir.resolve("bench/file1.p")));
        assertTrue(Files.exists(extractDir.resolve("bench/file2.p")));
        assertEquals(2, extractedCount.get());
    }

    @Test
    public void extractTarGzAndZipTrackCompressedArchiveBytesRead() throws Exception {
        Path tgz = createTarGzArchive("bench/file1.p", "content-1", "bench/file2.p", "content-2");
        AtomicLong tgzBytesRead = new AtomicLong(0L);
        ArchiveExtractor.extractWithCleanup(
            tgz.toString(),
            tempDir.resolve("tgz-bytes-out"),
            new AtomicInteger(),
            ArchiveExtractor.ExtractionSettings.defaults()
                .withTimeoutSeconds(30)
                .withArchiveBytesRead(tgzBytesRead)
        );
        assertEquals(Files.size(tgz), tgzBytesRead.get());

        Path zip = tempDir.resolve("bytes.zip");
        try (OutputStream fileOutput = Files.newOutputStream(zip);
             ZipOutputStream zipOutput = new ZipOutputStream(fileOutput)) {
            zipOutput.putNextEntry(new ZipEntry("bench/file1.p"));
            zipOutput.write("zip-content-1".getBytes(StandardCharsets.UTF_8));
            zipOutput.closeEntry();
        }
        AtomicLong zipBytesRead = new AtomicLong(0L);
        ArchiveExtractor.extractWithCleanup(
            zip.toString(),
            tempDir.resolve("zip-bytes-out"),
            new AtomicInteger(),
            ArchiveExtractor.ExtractionSettings.defaults()
                .withTimeoutSeconds(30)
                .withArchiveBytesRead(zipBytesRead)
        );
        assertEquals(Files.size(zip), zipBytesRead.get());
    }

    @Test
    public void extractTarGzUpdatesExtractedCountBeforeProgressCallback() throws Exception {
        Path archive = createTarGzArchive("bench/file1.p", "content-1", "bench/file2.p", "content-2");
        Path extractDir = tempDir.resolve("progress-out");
        AtomicInteger extractedCount = new AtomicInteger();
        AtomicInteger largestProgressCount = new AtomicInteger();

        ArchiveExtractor.ExtractionSettings settings = ArchiveExtractor.ExtractionSettings.defaults()
            .withTimeoutSeconds(30)
            .withProgressCallback(() -> largestProgressCount.set(
                Math.max(largestProgressCount.get(), extractedCount.get())
            ));

        ArchiveExtractor.extractWithCleanup(archive.toString(), extractDir, extractedCount, settings);

        assertEquals(2, extractedCount.get());
        assertEquals(2, largestProgressCount.get());
    }

    @Test
    public void extractZipAcceptsTinyBenchmarkEntry() throws Exception {
        Path archive = tempDir.resolve("tiny.zip");
        byte[] content = "1234567890123".getBytes(StandardCharsets.UTF_8);
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             ZipOutputStream zipOutput = new ZipOutputStream(fileOutput)) {
            ZipEntry entry = new ZipEntry("Fake/FakeProblem.p");
            zipOutput.putNextEntry(entry);
            zipOutput.write(content);
            zipOutput.closeEntry();
        }

        AtomicInteger extractedCount = new AtomicInteger();
        Path extractDir = tempDir.resolve("tiny-out");

        ArchiveExtractor.extractWithCleanup(
            archive.toString(),
            extractDir,
            extractedCount,
            ArchiveExtractor.ExtractionSettings.defaults().withTimeoutSeconds(30)
        );

        assertTrue(Files.exists(extractDir.resolve("Fake/FakeProblem.p")));
        assertEquals(1, extractedCount.get());
        assertEquals(13, Files.size(extractDir.resolve("Fake/FakeProblem.p")));
    }

    @Test
    public void extractTarGzRejectsPathTraversal() throws Exception {
        Path archive = tempDir.resolve("evil.tgz");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             GzipCompressorOutputStream gzipOutput = new GzipCompressorOutputStream(fileOutput);
             TarArchiveOutputStream tarOutput = new TarArchiveOutputStream(gzipOutput)) {
            writeTarEntry(tarOutput, "../evil.txt", "boom");
            tarOutput.finish();
        }

        try {
            ArchiveExtractor.extractWithCleanup(archive.toString(), tempDir.resolve("evil-out"));
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("path traversal"));
            return;
        }

        throw new AssertionError("Expected extraction to reject path traversal");
    }

    @Test
    public void extractTarGzHonorsCancellationSetting() throws Exception {
        Path archive = createTarGzArchive("bench/file1.p", "slow-content", "bench/file2.p", "slow-content-2");
        ArchiveExtractor.ExtractionSettings settings = ArchiveExtractor.ExtractionSettings.defaults()
            .withTimeoutSeconds(1)
            .withCancellationRequested(() -> true);

        try {
            ArchiveExtractor.extractWithCleanup(archive.toString(), tempDir.resolve("cancelled"), null, settings);
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("cancelled"));
            // This message reaches the uploader, so it must name the archive, not its location.
            assertFalse(e.getMessage().contains(tempDir.toAbsolutePath().toString()),
                "cancellation must not disclose the server path, was: " + e.getMessage());
            return;
        }

        throw new AssertionError("Expected extraction cancellation");
    }

    @Test
    public void extractTarGzStopsWhenProjectedSizeExceedsLimit() throws Exception {
        Path archive = createTarGzArchive(
            "bench/file1.p",
            "0123456789",
            "bench/file2.p",
            "abcdefghij"
        );

        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                tempDir.resolve("quota-limited"),
                null,
                ArchiveExtractor.ExtractionSettings.defaults().withMaxUncompressedSizeBytes(5)
            );
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Total uncompressed size exceeds"));
            assertFalse(Files.exists(tempDir.resolve("quota-limited")));
            return;
        }

        throw new AssertionError("Expected extraction to stop when the configured size limit is exceeded");
    }

    @Test
    public void extractTarGzReportsQuotaExhaustionSeparatelyFromSafetyLimits() throws Exception {
        Path archive = createTarGzArchive(
            "bench/file1.p",
            "0123456789",
            "bench/file2.p",
            "abcdefghij"
        );
        Path extractDir = tempDir.resolve("quota-exhausted");

        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                extractDir,
                null,
                ArchiveExtractor.ExtractionSettings.defaults().withRemainingQuotaBytes(5)
            );
        } catch (IOException e) {
            String message = e.getMessage();
            // Issue #98: a user out of quota was being told their archive broke a safety limit.
            assertTrue(message.contains("disk quota"),
                "should name the limit as a disk quota, was: " + message);
            assertTrue(message.contains("recycle bin"), "should name the remedy, was: " + message);
            assertFalse(message.contains("safety limits"),
                "must not be reported as a security rejection, was: " + message);
            assertFalse(message.contains("Total uncompressed size exceeds"),
                "must not reuse the zip-bomb wording, was: " + message);
            assertFalse(Files.exists(extractDir));
            return;
        }

        throw new AssertionError("Expected extraction to stop when the disk quota is exhausted");
    }

    @Test
    public void extractTarGzStillReportsTheZipBombCapAsASafetyLimit() throws Exception {
        Path archive = createTarGzArchive(
            "bench/file1.p",
            "0123456789",
            "bench/file2.p",
            "abcdefghij"
        );

        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                tempDir.resolve("bomb-capped"),
                null,
                ArchiveExtractor.ExtractionSettings.defaults().withMaxUncompressedSizeBytes(5)
            );
        } catch (IOException e) {
            String message = e.getMessage();
            assertTrue(message.contains("Archive exceeds safety limits"),
                "the security cap keeps its own wording, was: " + message);
            assertFalse(message.contains("disk quota"),
                "the security cap is not a quota problem, was: " + message);
            return;
        }

        throw new AssertionError("Expected extraction to stop when the security cap is exceeded");
    }

    @Test
    public void quotaAndSecurityCapAreIndependentLimits() throws Exception {
        Path archive = createTarGzArchive(
            "bench/file1.p",
            "0123456789",
            "bench/file2.p",
            "abcdefghij"
        );
        Path extractDir = tempDir.resolve("both-limits");

        // A generous quota must not raise the security cap: the smaller limit still governs.
        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                extractDir,
                null,
                ArchiveExtractor.ExtractionSettings.defaults()
                    .withMaxUncompressedSizeBytes(5)
                    .withRemainingQuotaBytes(Long.MAX_VALUE)
            );
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Archive exceeds safety limits"));
            return;
        }

        throw new AssertionError("Expected the security cap to apply regardless of the quota");
    }

    @Test
    public void noQuotaLimitLeavesExtractionUncapped() throws Exception {
        Path archive = createTarGzArchive("bench/file1.p", "content-1", "bench/file2.p", "content-2");
        Path extractDir = tempDir.resolve("uncapped");
        AtomicInteger extractedCount = new AtomicInteger();

        ArchiveExtractor.extractWithCleanup(
            archive.toString(),
            extractDir,
            extractedCount,
            ArchiveExtractor.ExtractionSettings.defaults()
                .withRemainingQuotaBytes(ArchiveExtractor.NO_QUOTA_LIMIT)
        );

        assertEquals(2, extractedCount.get());
    }

    @Test
    public void quotaMessageStatesBothTheRequirementAndTheRemainder() {
        String message = ArchiveExtractor.formatQuotaExceededMessage(9061416960L, 4952489920L);

        assertTrue(message.contains("9061416960"));
        assertTrue(message.contains("4952489920"));
        assertTrue(message.contains("disk quota"));
    }

    @Test
    public void extractSafelyPreservesExecutableBitsAcrossTarTgzAndZip() throws Exception {
        Path tgz = tempDir.resolve("exec.tar.gz");
        try (OutputStream fos = Files.newOutputStream(tgz);
             GzipCompressorOutputStream gz = new GzipCompressorOutputStream(fos);
             TarArchiveOutputStream tos = new TarArchiveOutputStream(gz)) {
            TarArchiveEntry exec = new TarArchiveEntry("bin/run.sh");
            byte[] data = "#!/bin/sh\n".getBytes(StandardCharsets.UTF_8);
            exec.setSize(data.length);
            exec.setMode(0100755);
            tos.putArchiveEntry(exec);
            tos.write(data);
            tos.closeArchiveEntry();
            tos.finish();
        }
        Path tarOut = tempDir.resolve("tar-exec-out");
        ArchiveExtractor.extractSafely(tgz.toString(), tarOut);
        assertTrue(Files.isExecutable(tarOut.resolve("bin/run.sh")));

        Path zip = tempDir.resolve("exec.zip");
        try (org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream zos =
                 new org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(Files.newOutputStream(zip))) {
            org.apache.commons.compress.archivers.zip.ZipArchiveEntry exec =
                new org.apache.commons.compress.archivers.zip.ZipArchiveEntry("bin/run.sh");
            exec.setUnixMode(org.apache.commons.compress.archivers.zip.UnixStat.FILE_FLAG | 0755);
            zos.putArchiveEntry(exec);
            zos.write("#!/bin/sh\n".getBytes(StandardCharsets.UTF_8));
            zos.closeArchiveEntry();
        }
        Path zipOut = tempDir.resolve("zip-exec-out");
        ArchiveExtractor.extractSafely(zip.toString(), zipOut);
        assertTrue(Files.isExecutable(zipOut.resolve("bin/run.sh")));
    }

    @Test
    public void extractTarGzCopiesMultiBufferEntryIntact() throws Exception {
        byte[] payload = new byte[256 * 1024 + 137];
        for (int i = 0; i < payload.length; i++) {
            payload[i] = (byte) ((i * 31) & 0xFF);
        }
        Path archive = tempDir.resolve("multi-buffer.tgz");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             GzipCompressorOutputStream gzipOutput = new GzipCompressorOutputStream(fileOutput);
             TarArchiveOutputStream tarOutput = new TarArchiveOutputStream(gzipOutput)) {
            TarArchiveEntry entry = new TarArchiveEntry("large/bench.smt2");
            entry.setSize(payload.length);
            tarOutput.putArchiveEntry(entry);
            tarOutput.write(payload);
            tarOutput.closeArchiveEntry();
            tarOutput.finish();
        }

        Path extractDir = tempDir.resolve("multi-buffer-out");
        AtomicInteger count = new AtomicInteger();
        ArchiveExtractor.extractWithCleanup(archive.toString(), extractDir, count);

        assertEquals(1, count.get());
        assertTrue(Arrays.equals(payload, Files.readAllBytes(extractDir.resolve("large/bench.smt2"))));
    }

    @Test
    public void extractTarGzExtendsInactivityTimeoutWhileEntriesMakeProgress() throws Exception {
        Path archive = createTarGzArchive("bench/file1.p", "content-1", "bench/file2.p", "content-2");
        Path extractDir = tempDir.resolve("progress-timeout-out");
        AtomicLong fakeNow = new AtomicLong(1_000_000L);
        AtomicInteger extractedCount = new AtomicInteger();

        ArchiveExtractor.ExtractionSettings settings = ArchiveExtractor.ExtractionSettings.defaults()
            .withTimeoutSeconds(10)
            .withMaxTotalTimeoutSeconds(60)
            .withClock(fakeNow::get)
            .withProgressCallback(() -> fakeNow.addAndGet(7_000L));

        ArchiveExtractor.extractWithCleanup(archive.toString(), extractDir, extractedCount, settings);

        assertEquals(2, extractedCount.get());
        assertTrue(Files.exists(extractDir.resolve("bench/file2.p")));
    }

    @Test
    public void extractTarGzFailsWhenIdleBeyondInactivityTimeout() throws Exception {
        Path archive = createTarGzArchive("bench/file1.p", "content-1", "bench/file2.p", "content-2");
        Path extractDir = tempDir.resolve("idle-timeout-out");
        AtomicLong fakeNow = new AtomicLong(1_000_000L);

        ArchiveExtractor.ExtractionSettings settings = ArchiveExtractor.ExtractionSettings.defaults()
            .withTimeoutSeconds(5)
            .withClock(() -> fakeNow.getAndAdd(6_000L));

        try {
            ArchiveExtractor.extractWithCleanup(archive.toString(), extractDir, null, settings);
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("without progress"));
            assertFalse(e.getMessage().contains(tempDir.toAbsolutePath().toString()));
            assertFalse(Files.exists(extractDir));
            return;
        }

        throw new AssertionError("Expected idle extraction timeout");
    }

    @Test
    public void extractTarGzStopsAtMaximumDurationCeilingDespiteProgress() throws Exception {
        Path archive = tempDir.resolve("three-entries.tgz");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             GzipCompressorOutputStream gzipOutput = new GzipCompressorOutputStream(fileOutput);
             TarArchiveOutputStream tarOutput = new TarArchiveOutputStream(gzipOutput)) {
            writeTarEntry(tarOutput, "bench/file1.p", "content-1");
            writeTarEntry(tarOutput, "bench/file2.p", "content-2");
            writeTarEntry(tarOutput, "bench/file3.p", "content-3");
            tarOutput.finish();
        }
        Path extractDir = tempDir.resolve("max-duration-out");
        AtomicLong fakeNow = new AtomicLong(1_000_000L);

        ArchiveExtractor.ExtractionSettings settings = ArchiveExtractor.ExtractionSettings.defaults()
            .withTimeoutSeconds(10)
            .withMaxTotalTimeoutSeconds(12)
            .withClock(fakeNow::get)
            .withProgressCallback(() -> fakeNow.addAndGet(7_000L));

        try {
            ArchiveExtractor.extractWithCleanup(archive.toString(), extractDir, null, settings);
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("maximum duration"));
            assertFalse(Files.exists(extractDir));
            return;
        }

        throw new AssertionError("Expected max duration timeout");
    }

    @Test
    public void extractZipRejectsArchivesExceedingConfiguredEntryCountIncludingDirectories() throws Exception {
        Path archive = tempDir.resolve("too-many-entries.zip");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             ZipOutputStream zipOutput = new ZipOutputStream(fileOutput)) {
            zipOutput.putNextEntry(new ZipEntry("dir/"));
            zipOutput.closeEntry();
            zipOutput.putNextEntry(new ZipEntry("dir/empty.p"));
            zipOutput.closeEntry();
            zipOutput.putNextEntry(new ZipEntry("dir/file.p"));
            zipOutput.write("content".getBytes(StandardCharsets.UTF_8));
            zipOutput.closeEntry();
        }
        Path extractDir = tempDir.resolve("too-many-entries-zip-out");

        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                extractDir,
                null,
                ArchiveExtractor.ExtractionSettings.defaults().withMaxEntries(2)
            );
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("entries"), "was: " + e.getMessage());
            assertFalse(Files.exists(extractDir));
            return;
        }

        throw new AssertionError("Expected zip extraction to reject the entry count limit");
    }

    @Test
    public void extractTarGzRejectsArchivesExceedingConfiguredEntryCountIncludingDirectories() throws Exception {
        Path archive = tempDir.resolve("too-many-entries.tgz");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             GzipCompressorOutputStream gzipOutput = new GzipCompressorOutputStream(fileOutput);
             TarArchiveOutputStream tarOutput = new TarArchiveOutputStream(gzipOutput)) {
            TarArchiveEntry directory = new TarArchiveEntry("dir/");
            tarOutput.putArchiveEntry(directory);
            tarOutput.closeArchiveEntry();
            TarArchiveEntry emptyFile = new TarArchiveEntry("dir/empty.p");
            tarOutput.putArchiveEntry(emptyFile);
            tarOutput.closeArchiveEntry();
            writeTarEntry(tarOutput, "dir/file.p", "content");
            tarOutput.finish();
        }
        Path extractDir = tempDir.resolve("too-many-entries-tar-out");

        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                extractDir,
                null,
                ArchiveExtractor.ExtractionSettings.defaults().withMaxEntries(2)
            );
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("entries"), "was: " + e.getMessage());
            assertFalse(Files.exists(extractDir));
            return;
        }

        throw new AssertionError("Expected tar extraction to reject the entry count limit");
    }

    @Test
    public void emptyZipEntriesCountTowardSafetySizeLimit() throws Exception {
        Path archive = tempDir.resolve("empty-entries.zip");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             ZipOutputStream zipOutput = new ZipOutputStream(fileOutput)) {
            zipOutput.putNextEntry(new ZipEntry("empty-dir/"));
            zipOutput.closeEntry();
            zipOutput.putNextEntry(new ZipEntry("empty-dir/empty.p"));
            zipOutput.closeEntry();
        }
        Path extractDir = tempDir.resolve("empty-entries-zip-quota-out");

        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                extractDir,
                null,
                ArchiveExtractor.ExtractionSettings.defaults().withMaxUncompressedSizeBytes(1)
            );
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Total uncompressed size exceeds"), "was: " + e.getMessage());
            assertFalse(Files.exists(extractDir));
            return;
        }

        throw new AssertionError("Expected empty zip entries to consume safety size accounting");
    }

    @Test
    public void emptyTarEntriesCountTowardSafetySizeLimit() throws Exception {
        Path archive = tempDir.resolve("empty-entries.tgz");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             GzipCompressorOutputStream gzipOutput = new GzipCompressorOutputStream(fileOutput);
             TarArchiveOutputStream tarOutput = new TarArchiveOutputStream(gzipOutput)) {
            TarArchiveEntry directory = new TarArchiveEntry("empty-dir/");
            tarOutput.putArchiveEntry(directory);
            tarOutput.closeArchiveEntry();
            TarArchiveEntry emptyFile = new TarArchiveEntry("empty-dir/empty.p");
            tarOutput.putArchiveEntry(emptyFile);
            tarOutput.closeArchiveEntry();
            tarOutput.finish();
        }
        Path extractDir = tempDir.resolve("empty-entries-tar-quota-out");

        try {
            ArchiveExtractor.extractWithCleanup(
                archive.toString(),
                extractDir,
                null,
                ArchiveExtractor.ExtractionSettings.defaults().withMaxUncompressedSizeBytes(1)
            );
        } catch (IOException e) {
            assertTrue(e.getMessage().contains("Total uncompressed size exceeds"), "was: " + e.getMessage());
            assertFalse(Files.exists(extractDir));
            return;
        }

        throw new AssertionError("Expected empty tar entries to consume safety size accounting");
    }

    @Test
    public void quotaChargesPayloadBytesOnlySoItMatchesPreflightEstimates() throws Exception {
        Path archive = tempDir.resolve("payload-only-quota.zip");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             ZipOutputStream zipOutput = new ZipOutputStream(fileOutput)) {
            zipOutput.putNextEntry(new ZipEntry("dir/"));
            zipOutput.closeEntry();
            zipOutput.putNextEntry(new ZipEntry("dir/file.p"));
            zipOutput.write("content".getBytes(StandardCharsets.UTF_8));
            zipOutput.closeEntry();
        }
        Path extractDir = tempDir.resolve("payload-only-quota-out");

        ArchiveExtractor.extractWithCleanup(
            archive.toString(),
            extractDir,
            null,
            ArchiveExtractor.ExtractionSettings.defaults()
                .withRemainingQuotaBytes("content".length())
        );

        assertEquals("content", Files.readString(extractDir.resolve("dir/file.p")));
    }

    private Path createTarGzArchive(String firstEntryName, String firstContent, String secondEntryName, String secondContent)
        throws IOException {
        Path archive = tempDir.resolve("archive.tgz");
        try (OutputStream fileOutput = Files.newOutputStream(archive);
             GzipCompressorOutputStream gzipOutput = new GzipCompressorOutputStream(fileOutput);
             TarArchiveOutputStream tarOutput = new TarArchiveOutputStream(gzipOutput)) {
            writeTarEntry(tarOutput, firstEntryName, firstContent);
            writeTarEntry(tarOutput, secondEntryName, secondContent);
            tarOutput.finish();
        }
        return archive;
    }

    private void writeTarEntry(TarArchiveOutputStream tarOutput, String entryName, String content) throws IOException {
        byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
        TarArchiveEntry entry = new TarArchiveEntry(entryName);
        entry.setSize(bytes.length);
        tarOutput.putArchiveEntry(entry);
        tarOutput.write(bytes);
        tarOutput.closeArchiveEntry();
    }
}
