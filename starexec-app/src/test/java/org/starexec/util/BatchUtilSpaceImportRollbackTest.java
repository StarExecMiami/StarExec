package org.starexec.util;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Permissions;
import org.starexec.data.database.Processors;
import org.starexec.data.database.Spaces;
import org.starexec.data.database.Uploads;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.Processor;
import org.starexec.data.to.Space;
import org.starexec.servlets.UploadBenchmark;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;

/**
 * Verifies that a space XML import which fails after creating an earlier space removes the
 * partially created spaces and reports that space creation did not succeed.
 */
public class BatchUtilSpaceImportRollbackTest {

	private static final int USER_ID = 7;
	private static final int PARENT_SPACE_ID = 3;
	private static final int STATUS_ID = 11;

	@BeforeAll
	public static void initializeValidator() {
		Validator.initialize();
	}

	@Test
	public void failedImportRemovesEarlierSpacesAndClearsSuccessFlag(@TempDir Path tempDir) throws Exception {
		File xml = writeSpaceXml(tempDir, "<Spaces>"
				+ "<Space name=\"First\"/>"
				+ "<Space name=\"Second\"><Update id=\"10\" pid=\"999\" name=\"update\"/></Space>"
				+ "</Spaces>");

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<XMLUtil> xmlUtil = Mockito.mockStatic(XMLUtil.class);
			 MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class);
			 MockedStatic<Permissions> permissions = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class)) {
			xmlUtil.when(() -> XMLUtil.validateAgainstSchema(any(File.class), anyString()))
					.thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.notUniquePrimitiveName(anyString(), anyInt())).thenReturn(false);
			spaces.when(() -> Spaces.add(any(Space.class), eq(USER_ID))).thenReturn(11);
			spaces.when(() -> Spaces.removeSubspace(11)).thenReturn(true);
			permissions.when(() -> Permissions.canUserSeeBench(10, USER_ID)).thenReturn(true);
			benchmarks.when(() -> Benchmarks.benchmarkExists(10)).thenReturn(true);
			processors.when(() -> Processors.processorExists(999)).thenReturn(false);

			List<Integer> created = batchUtil.createSpacesFromFile(xml, USER_ID, PARENT_SPACE_ID, STATUS_ID);

			assertNull(created, "a failed child must fail the whole import");
			assertFalse(batchUtil.getSpaceCreationSuccess(), "failed import must not report success");
			spaces.verify(() -> Spaces.removeSubspace(11));
		}
	}

	@Test
	public void successfulImportReportsSuccessAndKeepsCreatedSpaces(@TempDir Path tempDir) throws Exception {
		File xml = writeSpaceXml(tempDir, "<Spaces><Space name=\"Only\"/></Spaces>");

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<XMLUtil> xmlUtil = Mockito.mockStatic(XMLUtil.class);
			 MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			xmlUtil.when(() -> XMLUtil.validateAgainstSchema(any(File.class), anyString()))
					.thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.notUniquePrimitiveName(anyString(), anyInt())).thenReturn(false);
			spaces.when(() -> Spaces.add(any(Space.class), eq(USER_ID))).thenReturn(12);

			List<Integer> created = batchUtil.createSpacesFromFile(xml, USER_ID, PARENT_SPACE_ID, STATUS_ID);

			assertEquals(List.of(12), created);
			assertTrue(batchUtil.getSpaceCreationSuccess());
			spaces.verify(() -> Spaces.removeSubspace(anyInt()), never());
		}
	}

	@Test
	public void exceptionDuringSpaceCreationStillRemovesEarlierSpaces(@TempDir Path tempDir) throws Exception {
		File xml = writeSpaceXml(tempDir, "<Spaces>"
				+ "<Space name=\"First\"/>"
				+ "<Space name=\"Second\"/>"
				+ "</Spaces>");

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<XMLUtil> xmlUtil = Mockito.mockStatic(XMLUtil.class);
			 MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			xmlUtil.when(() -> XMLUtil.validateAgainstSchema(any(File.class), anyString()))
					.thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.notUniquePrimitiveName(anyString(), anyInt())).thenReturn(false);
			spaces.when(() -> Spaces.add(any(Space.class), eq(USER_ID)))
					.thenReturn(11)
					.thenThrow(new IllegalStateException("database failure"));
			spaces.when(() -> Spaces.removeSubspace(11)).thenReturn(true);

			assertThrows(IllegalStateException.class,
					() -> batchUtil.createSpacesFromFile(xml, USER_ID, PARENT_SPACE_ID, STATUS_ID));

			assertFalse(batchUtil.getSpaceCreationSuccess(), "failed import must not report success");
			spaces.verify(() -> Spaces.removeSubspace(11));
		}
	}

	@Test
	public void failedImportRemovesUpdateBenchmarksCreatedForEarlierSpaces(@TempDir Path tempDir) throws Exception {
		File xml = writeSpaceXml(tempDir, "<Spaces>"
				+ "<Space name=\"First\"><Update id=\"10\" pid=\"20\" name=\"update.smt2\">"
				+ "<Text>payload</Text></Update></Space>"
				+ "<Space name=\"Second\"><Update id=\"10\" pid=\"999\" name=\"update.smt2\">"
				+ "<Text>payload</Text></Update></Space>"
				+ "</Spaces>");

		Path procSandbox = Files.createDirectory(tempDir.resolve("proc-sb"));
		Path procDir = Files.createDirectory(procSandbox.resolve("up-proc"));
		Files.writeString(procDir.resolve("output"), "updated-benchmark", StandardCharsets.UTF_8);
		Path targetSandbox = Files.createDirectory(tempDir.resolve("target-sb"));

		Benchmark bench = new Benchmark();
		bench.setId(10);
		bench.setUserId(5);
		bench.setName("bench.smt2");
		bench.setPath(tempDir.resolve("bench.smt2").toString());
		bench.setDownloadable(true);

		Processor updateProcessor = new Processor();
		updateProcessor.setId(20);
		updateProcessor.setFilePath(procDir.toString());

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<XMLUtil> xmlUtil = Mockito.mockStatic(XMLUtil.class);
			 MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class);
			 MockedStatic<Permissions> permissions = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
			 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
			 MockedStatic<UploadBenchmark> upload = Mockito.mockStatic(UploadBenchmark.class)) {
			xmlUtil.when(() -> XMLUtil.validateAgainstSchema(any(File.class), anyString()))
					.thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.notUniquePrimitiveName(anyString(), anyInt())).thenReturn(false);
			spaces.when(() -> Spaces.add(any(Space.class), eq(USER_ID))).thenReturn(11);
			spaces.when(() -> Spaces.removeSubspace(11)).thenReturn(true);
			permissions.when(() -> Permissions.canUserSeeBench(10, USER_ID)).thenReturn(true);
			benchmarks.when(() -> Benchmarks.get(10)).thenReturn(bench);
			benchmarks.when(() -> Benchmarks.benchmarkExists(10)).thenReturn(true);
			benchmarks.when(() -> Benchmarks.deleteAndRemoveBenchmark(99)).thenReturn(true);
			processors.when(() -> Processors.get(20)).thenReturn(updateProcessor);
			processors.when(() -> Processors.processorExists(20)).thenReturn(true);
			processors.when(() -> Processors.processorExists(999)).thenReturn(false);
			util.when(() -> Util.copyFilesToNewSandbox(any())).thenReturn(procSandbox.toFile());
			util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any())).thenReturn(null);
			util.when(Util::getRandomSandboxDirectory).thenReturn(targetSandbox.toFile());
			util.when(() -> Util.executeSandboxCommand(any(), any(), any())).thenAnswer(inv -> {
				String[] cmd = inv.getArgument(0);
				Files.move(Path.of(cmd[1]), Path.of(cmd[2]));
				return "";
			});
			upload.when(() -> UploadBenchmark.addBenchmarkFromFile(
					any(), eq(USER_ID), anyInt(), eq(true))).thenReturn(99);

			List<Integer> created = batchUtil.createSpacesFromFile(xml, USER_ID, PARENT_SPACE_ID, STATUS_ID);

			assertNull(created, "a failed child must fail the whole import");
			assertFalse(batchUtil.getSpaceCreationSuccess(), "failed import must not report success");
			spaces.verify(() -> Spaces.removeSubspace(11));
			benchmarks.verify(() -> Benchmarks.deleteAndRemoveBenchmark(99));
		}
	}

	@Test
	public void failedUpdateCreationFailsImportAndRollsBackPartialState(@TempDir Path tempDir) throws Exception {
		File xml = writeSpaceXml(tempDir, "<Spaces>"
				+ "<Space name=\"First\"><Update id=\"10\" pid=\"20\" name=\"update.smt2\">"
				+ "<Text>payload</Text></Update></Space>"
				+ "<Space name=\"Second\"><Update id=\"10\" pid=\"20\" name=\"update.smt2\">"
				+ "<Text>payload</Text></Update></Space>"
				+ "</Spaces>");

		Path procSandbox = Files.createDirectory(tempDir.resolve("proc-sb"));
		Path procDir = Files.createDirectory(procSandbox.resolve("up-proc"));
		Files.writeString(procDir.resolve("output"), "updated-benchmark", StandardCharsets.UTF_8);
		Path targetSandbox = Files.createDirectory(tempDir.resolve("target-sb"));

		Benchmark bench = new Benchmark();
		bench.setId(10);
		bench.setUserId(5);
		bench.setName("bench.smt2");
		bench.setPath(tempDir.resolve("bench.smt2").toString());
		bench.setDownloadable(true);

		Processor updateProcessor = new Processor();
		updateProcessor.setId(20);
		updateProcessor.setFilePath(procDir.toString());

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<XMLUtil> xmlUtil = Mockito.mockStatic(XMLUtil.class);
			 MockedStatic<Uploads> uploads = Mockito.mockStatic(Uploads.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class);
			 MockedStatic<Permissions> permissions = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
			 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
			 MockedStatic<UploadBenchmark> upload = Mockito.mockStatic(UploadBenchmark.class)) {
			xmlUtil.when(() -> XMLUtil.validateAgainstSchema(any(File.class), anyString()))
					.thenReturn(new ValidatorStatusCode(true));
			spaces.when(() -> Spaces.notUniquePrimitiveName(anyString(), anyInt())).thenReturn(false);
			spaces.when(() -> Spaces.add(any(Space.class), eq(USER_ID))).thenReturn(11, 12);
			spaces.when(() -> Spaces.removeSubspace(anyInt())).thenReturn(true);
			permissions.when(() -> Permissions.canUserSeeBench(10, USER_ID)).thenReturn(true);
			benchmarks.when(() -> Benchmarks.get(10)).thenReturn(bench);
			benchmarks.when(() -> Benchmarks.benchmarkExists(10)).thenReturn(true);
			benchmarks.when(() -> Benchmarks.deleteAndRemoveBenchmark(99)).thenReturn(true);
			processors.when(() -> Processors.get(20)).thenReturn(updateProcessor);
			processors.when(() -> Processors.processorExists(20)).thenReturn(true);
			util.when(() -> Util.copyFilesToNewSandbox(any())).thenReturn(procSandbox.toFile());
			util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any())).thenAnswer(inv -> {
				Files.writeString(procDir.resolve("output"), "updated-benchmark", StandardCharsets.UTF_8);
				return null;
			});
			util.when(Util::getRandomSandboxDirectory).thenReturn(targetSandbox.toFile());
			util.when(() -> Util.executeSandboxCommand(any(), any(), any())).thenAnswer(inv -> {
				String[] cmd = inv.getArgument(0);
				Files.move(Path.of(cmd[1]), Path.of(cmd[2]));
				return "";
			});
			upload.when(() -> UploadBenchmark.addBenchmarkFromFile(
					any(), eq(USER_ID), anyInt(), eq(true))).thenReturn(99, (Integer) null);

			List<Integer> created = batchUtil.createSpacesFromFile(xml, USER_ID, PARENT_SPACE_ID, STATUS_ID);

			assertNull(created, "a failed update must fail the whole import");
			assertFalse(batchUtil.getSpaceCreationSuccess(), "failed import must not report success");
			assertTrue(batchUtil.getErrorMessage().contains("Failed to create 1 update benchmark(s)."),
					"was: " + batchUtil.getErrorMessage());
			spaces.verify(() -> Spaces.removeSubspace(12));
			spaces.verify(() -> Spaces.removeSubspace(11));
			benchmarks.verify(() -> Benchmarks.deleteAndRemoveBenchmark(99));
		}
	}

	private static File writeSpaceXml(Path dir, String xml) throws Exception {
		Path file = dir.resolve("spaces.xml");
		Files.writeString(file, xml, StandardCharsets.UTF_8);
		return file.toFile();
	}
}
