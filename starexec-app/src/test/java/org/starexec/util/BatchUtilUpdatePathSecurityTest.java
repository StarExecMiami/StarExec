package org.starexec.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.constants.R;
import org.starexec.data.database.Benchmarks;
import org.starexec.data.database.Processors;
import org.starexec.data.to.Benchmark;
import org.starexec.data.to.Processor;
import org.starexec.servlets.UploadBenchmark;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;

/**
 * Verifies that {@code BatchUtil#addUpdates} refuses path traversal, absolute paths,
 * and symbolic link targets before executing any file move or benchmark ingestion.
 */
public class BatchUtilUpdatePathSecurityTest {

	@SuppressWarnings("unchecked")
	private static List<Integer> invokeAddUpdates(BatchUtil batchUtil, int benchId, int procId, String name,
	                                              int uploaderId)
			throws Exception {
		Class<?> updateClass = Class.forName("org.starexec.util.BatchUtil$Update");
		Constructor<?> ctor = updateClass.getDeclaredConstructor();
		ctor.setAccessible(true);
		Object update = ctor.newInstance();
		setField(updateClass, update, "id", benchId);
		setField(updateClass, update, "pid", procId);
		setField(updateClass, update, "bid", R.NO_TYPE_PROC_ID);
		setField(updateClass, update, "name", name);
		setField(updateClass, update, "text", "update-payload");

		Method addUpdates = BatchUtil.class.getDeclaredMethod("addUpdates", List.class, int.class);
		addUpdates.setAccessible(true);
		return (List<Integer>) addUpdates.invoke(batchUtil, Collections.singletonList(update), uploaderId);
	}

	private static void setField(Class<?> cls, Object target, String fieldName, Object value) throws Exception {
		Field f = cls.getDeclaredField(fieldName);
		f.setAccessible(true);
		f.set(target, value);
	}

	@ParameterizedTest
	@ValueSource(strings = {
		"../escaped.smt2",
		"../../escaped.smt2",
		"/tmp/absolute-escaped.smt2",
		"nested/sub.smt2",
		"nested\\sub.smt2",
		"..",
		".",
		"bad\u0000name.smt2"
	})
	public void addUpdatesRejectsTraversalAndAbsoluteUpdateNames(String unsafeName, @TempDir Path tempDir)
			throws Exception {
		Path procSandbox = Files.createDirectory(tempDir.resolve("proc-sb"));
		Path procDir = Files.createDirectory(procSandbox.resolve("up-proc"));
		Path outputFile = procDir.resolve("output");
		Files.writeString(outputFile, "processor-output", StandardCharsets.UTF_8);

		Path targetSandbox = Files.createDirectory(tempDir.resolve("target-sb"));
		Path outsideVictim = tempDir.resolve("escaped.smt2");
		Files.writeString(outsideVictim, "original-content", StandardCharsets.UTF_8);

		Benchmark bench = new Benchmark();
		bench.setId(10);
		bench.setUserId(5);
		bench.setName("safe.smt2");
		bench.setPath(tempDir.resolve("safe.smt2").toString());
		bench.setDownloadable(true);

		Processor up = new Processor();
		up.setId(20);
		up.setFilePath(procDir.toString());

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
			 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
			 MockedStatic<UploadBenchmark> upload = Mockito.mockStatic(UploadBenchmark.class)) {

			benchmarks.when(() -> Benchmarks.get(10)).thenReturn(bench);
			processors.when(() -> Processors.get(20)).thenReturn(up);
			util.when(() -> Util.copyFilesToNewSandbox(any())).thenReturn(procSandbox.toFile());
			util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any())).thenReturn(null);
			util.when(Util::getRandomSandboxDirectory).thenReturn(targetSandbox.toFile());

			List<Integer> created = invokeAddUpdates(batchUtil, 10, 20, unsafeName, 7);

			assertTrue(created.isEmpty(), "unsafe Update@name must produce no benchmark: " + unsafeName);
			util.verify(() -> Util.executeSandboxCommand(any(), any(), any()), never());
			upload.verify(() -> UploadBenchmark.addBenchmarkFromFile(any(), anyInt(), anyInt(), anyBoolean()), never());
			assertEquals("original-content", Files.readString(outsideVictim, StandardCharsets.UTF_8));
		}
	}

	@Test
	public void addUpdatesRejectsSymbolicLinkOutputFile(@TempDir Path tempDir) throws Exception {
		Path procSandbox = Files.createDirectory(tempDir.resolve("proc-sb"));
		Path procDir = Files.createDirectory(procSandbox.resolve("up-proc"));
		Path secretTarget = tempDir.resolve("secret.txt");
		Files.writeString(secretTarget, "do-not-ingest", StandardCharsets.UTF_8);
		Files.createSymbolicLink(procDir.resolve("output"), secretTarget);

		Path targetSandbox = Files.createDirectory(tempDir.resolve("target-sb"));

		Benchmark bench = new Benchmark();
		bench.setId(10);
		bench.setUserId(5);
		bench.setName("valid.smt2");
		bench.setPath(tempDir.resolve("valid.smt2").toString());
		bench.setDownloadable(true);

		Processor up = new Processor();
		up.setId(20);
		up.setFilePath(procDir.toString());

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
			 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
			 MockedStatic<UploadBenchmark> upload = Mockito.mockStatic(UploadBenchmark.class)) {

			benchmarks.when(() -> Benchmarks.get(10)).thenReturn(bench);
			processors.when(() -> Processors.get(20)).thenReturn(up);
			util.when(() -> Util.copyFilesToNewSandbox(any())).thenReturn(procSandbox.toFile());
			util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any())).thenReturn(null);
			util.when(Util::getRandomSandboxDirectory).thenReturn(targetSandbox.toFile());

			List<Integer> created = invokeAddUpdates(batchUtil, 10, 20, "valid.smt2", 7);

			assertTrue(created.isEmpty(), "symlinked output artifact must be rejected");
			util.verify(() -> Util.executeSandboxCommand(any(), any(), any()), never());
			upload.verify(() -> UploadBenchmark.addBenchmarkFromFile(any(), anyInt(), anyInt(), anyBoolean()), never());
		}
	}

	@Test
	public void addUpdatesAllowsValidSingleFileNameWithinSandbox(@TempDir Path tempDir) throws Exception {
		Path procSandbox = Files.createDirectory(tempDir.resolve("proc-sb"));
		Path procDir = Files.createDirectory(procSandbox.resolve("up-proc"));
		Path outputFile = procDir.resolve("output");
		Files.writeString(outputFile, "valid-output", StandardCharsets.UTF_8);

		Path targetSandbox = Files.createDirectory(tempDir.resolve("target-sb"));

		Benchmark bench = new Benchmark();
		bench.setId(10);
		bench.setUserId(5);
		bench.setName("valid.smt2");
		bench.setPath(tempDir.resolve("valid.smt2").toString());
		bench.setDownloadable(true);

		Processor up = new Processor();
		up.setId(20);
		up.setFilePath(procDir.toString());

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
			 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
			 MockedStatic<UploadBenchmark> upload = Mockito.mockStatic(UploadBenchmark.class)) {

			benchmarks.when(() -> Benchmarks.get(10)).thenReturn(bench);
			processors.when(() -> Processors.get(20)).thenReturn(up);
			util.when(() -> Util.copyFilesToNewSandbox(any())).thenReturn(procSandbox.toFile());
			util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any())).thenReturn(null);
			util.when(Util::getRandomSandboxDirectory).thenReturn(targetSandbox.toFile());
			util.when(() -> Util.executeSandboxCommand(any(), any(), any())).thenAnswer(inv -> {
				String[] cmd = inv.getArgument(0);
				Files.move(Path.of(cmd[1]), Path.of(cmd[2]));
				return "";
			});
			upload.when(() -> UploadBenchmark.addBenchmarkFromFile(
					eq(targetSandbox.resolve("renamed_bench-1.smt2").toFile()), eq(7), eq(R.NO_TYPE_PROC_ID), eq(true)))
					.thenReturn(99);

			List<Integer> created = invokeAddUpdates(batchUtil, 10, 20, "renamed_bench-1.smt2", 7);

			assertEquals(Collections.singletonList(99), created);
		}
	}

	@Test
	public void addUpdatesTreatsNullNewBenchmarkIdAsFailure(@TempDir Path tempDir) throws Exception {
		Path procSandbox = Files.createDirectory(tempDir.resolve("proc-sb"));
		Path procDir = Files.createDirectory(procSandbox.resolve("up-proc"));
		Path outputFile = procDir.resolve("output");
		Files.writeString(outputFile, "valid-output", StandardCharsets.UTF_8);

		Path targetSandbox = Files.createDirectory(tempDir.resolve("target-sb"));

		Benchmark bench = new Benchmark();
		bench.setId(10);
		bench.setUserId(5);
		bench.setName("valid.smt2");
		bench.setPath(tempDir.resolve("valid.smt2").toString());
		bench.setDownloadable(true);

		Processor up = new Processor();
		up.setId(20);
		up.setFilePath(procDir.toString());

		BatchUtil batchUtil = new BatchUtil();
		try (MockedStatic<Benchmarks> benchmarks = Mockito.mockStatic(Benchmarks.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class);
			 MockedStatic<Util> util = Mockito.mockStatic(Util.class);
			 MockedStatic<UploadBenchmark> upload = Mockito.mockStatic(UploadBenchmark.class)) {

			benchmarks.when(() -> Benchmarks.get(10)).thenReturn(bench);
			processors.when(() -> Processors.get(20)).thenReturn(up);
			util.when(() -> Util.copyFilesToNewSandbox(any())).thenReturn(procSandbox.toFile());
			util.when(() -> Util.executeProcessorSandboxCommand(any(), any(), any())).thenReturn(null);
			util.when(Util::getRandomSandboxDirectory).thenReturn(targetSandbox.toFile());
			util.when(() -> Util.executeSandboxCommand(any(), any(), any())).thenAnswer(inv -> {
				String[] cmd = inv.getArgument(0);
				Files.move(Path.of(cmd[1]), Path.of(cmd[2]));
				return "";
			});
			upload.when(() -> UploadBenchmark.addBenchmarkFromFile(
					any(), eq(7), anyInt(), anyBoolean()))
					.thenReturn(null);

			List<Integer> created = invokeAddUpdates(batchUtil, 10, 20, "renamed_bench-1.smt2", 7);

			assertTrue(created.isEmpty(), "a null benchmark id must be treated as a failed update");
			upload.verify(() -> UploadBenchmark.addBenchmarkFromFile(
					any(), eq(7), anyInt(), anyBoolean()));
		}
	}
}
