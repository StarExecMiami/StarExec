package org.starexec.data.database;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.starexec.util.Util;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

class UsersAsyncCleanupTest {

	@TempDir
	Path tempDir;

	@AfterEach
	void drainExecutor() {
		Users.shutdownUserCleanupExecutor(5, TimeUnit.SECONDS);
	}

	@Test
	void pruneRedundantCleanupPathsRemovesDuplicatesAndNestedChildrenOnly() {
		List<String> input = List.of(
				"/data/solvers/18",
				"/data/solvers/18/vampire/build",
				"/data/solvers/18",
				"/data/solvers/180/other",
				"/data/benchmarks/18",
				"/data/pictures/users/Pic18_org.jpg",
				"/data/pictures/benchmarks/Pic101_org.jpg",
				"/data/pictures/benchmarks/Pic101_org.jpg"
		);

		List<String> pruned = Users.pruneRedundantCleanupPaths(input);

		assertEquals(List.of(
				"/data/solvers/18",
				"/data/solvers/180/other",
				"/data/benchmarks/18",
				"/data/pictures/users/Pic18_org.jpg",
				"/data/pictures/benchmarks/Pic101_org.jpg"
		), pruned);
	}

	@Test
	void executorUsesNamedNonDaemonWorkersAndBoundedQueueCapacity() throws Exception {
		ThreadPoolExecutor executor = Users.getOrCreateUserCleanupExecutor();
		assertTrue(executor.getMaximumPoolSize() >= 2);
		assertTrue(executor.getQueue().remainingCapacity() >= 128);

		String callerThread = Thread.currentThread().getName();
		CountDownLatch ran = new CountDownLatch(1);
		AtomicReference<String> workerName = new AtomicReference<>();
		AtomicBoolean workerDaemon = new AtomicBoolean(true);

		executor.execute(() -> {
			workerName.set(Thread.currentThread().getName());
			workerDaemon.set(Thread.currentThread().isDaemon());
			ran.countDown();
		});

		assertTrue(ran.await(5, TimeUnit.SECONDS));
		assertNotEquals(callerThread, workerName.get());
		assertTrue(workerName.get().startsWith("starexec-user-cleanup-"),
				"Unexpected worker thread name: " + workerName.get());
		assertFalse(workerDaemon.get(), "Cleanup threads must be non-daemon and drained on shutdown");
		assertTrue(Users.shutdownUserCleanupExecutor(5, TimeUnit.SECONDS));
	}

	@Test
	void dispatchDeletesAllPreResolvedPathsAsynchronouslyAndDrainsOnShutdown() throws Exception {
		Path solverDir = Files.createDirectories(tempDir.resolve("solvers/77/s1"));
		Files.writeString(solverDir.resolve("bin"), "solver");
		Path benchDir = Files.createDirectories(tempDir.resolve("benchmarks/77"));
		Files.writeString(benchDir.resolve("p.smt2"), "bench");
		Path jobDir = Files.createDirectories(tempDir.resolve("jobs/900"));
		Files.writeString(jobDir.resolve("out.txt"), "output");
		Path userPic = Files.createDirectories(tempDir.resolve("pictures/users")).resolve("Pic77_org.jpg");
		Files.writeString(userPic, "u");
		Path solverPic = Files.createDirectories(tempDir.resolve("pictures/solvers")).resolve("Pic1_thn.jpg");
		Files.writeString(solverPic, "s");
		Path benchPic = Files.createDirectories(tempDir.resolve("pictures/benchmarks")).resolve("Pic2_org.jpg");
		Files.writeString(benchPic, "b");
		Path procRoot = Files.createDirectories(tempDir.resolve("processors"));
		Path procFile = Files.createDirectories(procRoot.resolve("p1")).resolve("process");
		Files.writeString(procFile, "#!/bin/sh");

		Users.UserFilesystemCleanupPlan plan = new Users.UserFilesystemCleanupPlan(
				77,
				List.of(procFile.toString()),
				procRoot,
				tempDir.resolve("solvers/77").toString(),
				benchDir.toString(),
				List.of(jobDir.toString()),
				List.of(userPic.toString()),
				List.of(solverPic.toString()),
				List.of(benchPic.toString())
		);

		Users.dispatchUserFilesystemCleanup(plan);
		assertTrue(Users.shutdownUserCleanupExecutor(5, TimeUnit.SECONDS), "Executor did not drain cleanly");

		assertFalse(Files.exists(tempDir.resolve("solvers/77")));
		assertFalse(Files.exists(benchDir));
		assertFalse(Files.exists(jobDir));
		assertFalse(Files.exists(userPic));
		assertFalse(Files.exists(solverPic));
		assertFalse(Files.exists(benchPic));
		assertFalse(Files.exists(procFile));
	}

	@Test
	void failureOnOnePathDoesNotAbortRemainingCleanupPaths() throws Exception {
		Path solverDir = Files.createDirectories(tempDir.resolve("solvers/88"));
		Files.writeString(solverDir.resolve("a"), "a");
		Path benchDir = Files.createDirectories(tempDir.resolve("benchmarks/88"));
		Files.writeString(benchDir.resolve("b"), "b");
		Path jobDir1 = Files.createDirectories(tempDir.resolve("jobs/1001"));
		Files.writeString(jobDir1.resolve("o1"), "o1");
		Path jobDir2 = Files.createDirectories(tempDir.resolve("jobs/1002"));
		Files.writeString(jobDir2.resolve("o2"), "o2");
		Path userPic = Files.createDirectories(tempDir.resolve("pictures/users")).resolve("Pic88_org.jpg");
		Files.writeString(userPic, "img");

		Users.UserFilesystemCleanupPlan plan = new Users.UserFilesystemCleanupPlan(
				88,
				List.of(),
				null,
				solverDir.toString(),
				benchDir.toString(),
				List.of(jobDir1.toString(), jobDir2.toString()),
				List.of(userPic.toString()),
				List.of(),
				List.of()
		);

		try (MockedStatic<Util> util = mockStatic(Util.class, CALLS_REAL_METHODS)) {
			util.when(() -> Util.safeDeleteDirectory(anyString())).thenAnswer(inv -> {
				if (solverDir.toString().equals(inv.getArgument(0))) {
					throw new RuntimeException("simulated I/O failure on solver dir");
				}
				return inv.callRealMethod();
			});

			assertDoesNotThrow(() -> Users.executeUserFilesystemCleanup(plan));
		}

		assertTrue(Files.exists(solverDir), "Simulated failing path stays untouched");
		assertFalse(Files.exists(benchDir), "Benchmark directory should still be deleted");
		assertFalse(Files.exists(jobDir1), "First job directory should still be deleted");
		assertFalse(Files.exists(jobDir2), "Second job directory should still be deleted");
		assertFalse(Files.exists(userPic), "User picture should still be deleted");
	}

	@Test
	void shutdownForcesCancellationWhenTaskExceedsGraceWindow() throws Exception {
		ThreadPoolExecutor executor = Users.getOrCreateUserCleanupExecutor();
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch interrupted = new CountDownLatch(1);

		executor.execute(() -> {
			started.countDown();
			try {
				Thread.sleep(10_000);
			} catch (InterruptedException ie) {
				interrupted.countDown();
				Thread.currentThread().interrupt();
			}
		});

		assertTrue(started.await(5, TimeUnit.SECONDS));
		assertFalse(Users.shutdownUserCleanupExecutor(100, TimeUnit.MILLISECONDS),
				"Shutdown should report timeout and force shutdownNow() when task exceeds grace window");
		assertTrue(interrupted.await(5, TimeUnit.SECONDS),
				"Forced shutdown must interrupt long-running cleanup worker");
	}
}
