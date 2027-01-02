package org.starexec.util;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.starexec.data.database.Common;
import org.starexec.data.database.Jobs;
import org.starexec.data.database.Permissions;
import org.starexec.data.database.Processors;
import org.starexec.data.database.Queues;
import org.starexec.data.database.Spaces;
import org.starexec.data.database.Users;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.data.to.Permission;
import org.starexec.data.to.Processor;
import org.starexec.data.to.Queue;
import org.starexec.data.to.User;
import org.starexec.data.to.enums.JobXmlType;
import org.starexec.data.to.pipelines.StageAttributes;
import org.starexec.data.to.tuples.ConfigAttrMapPair;
import org.starexec.servlets.CreateJob;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.io.StringReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Regression tests for job XML validation: stage timeout limits, job-level processor access
 * checks, and the in-transaction pair quota recheck under the per-user advisory lock.
 */
public class JobUtilXmlSecurityTest {

	private static final int USER_ID = 7;
	private static final int SPACE_ID = 3;
	private static final int QUEUE_ID = 5;

	@BeforeAll
	public static void initializeValidator() {
		Validator.initialize();
	}

	@Test
	public void stageAttributesValidateStageTimeoutsAgainstQueueLimits() throws Exception {
		Element stageElement = parseRoot(
				"<StageAttributes><stage-num value=\"1\"/>"
						+ "<cpu-timeout value=\"999999\"/>"
						+ "<wallclock-timeout value=\"999999\"/></StageAttributes>");
		JobUtil jobUtil = new JobUtil();

		try (MockedStatic<CreateJob> createJob = Mockito.mockStatic(CreateJob.class)) {
			createJob.when(() -> CreateJob.isValid(
					eq(USER_ID), eq(QUEUE_ID), eq(999999), eq(999999), isNull(), isNull()))
					.thenReturn(new ValidatorStatusCode(false, "The given cpu timeout exceeds the queue limit"));
			createJob.when(() -> CreateJob.isValid(
					eq(USER_ID), eq(QUEUE_ID), eq(10), eq(20), isNull(), isNull()))
					.thenReturn(new ValidatorStatusCode(true));

			StageAttributes attrs = invokeElementToStageAttributes(jobUtil, stageElement, 1, 10, 20);

			assertNull(attrs, "stage timeouts exceeding the queue limit must be rejected");
			assertTrue(jobUtil.getErrorMessage().contains("exceeds"), jobUtil.getErrorMessage());
		}
	}

	@Test
	public void stageAttributesRejectNonPositiveStageTimeouts() throws Exception {
		JobUtil jobUtil = new JobUtil();
		try (MockedStatic<CreateJob> createJob = Mockito.mockStatic(CreateJob.class)) {
			createJob.when(() -> CreateJob.isValid(anyInt(), anyInt(), any(), any(), any(), any()))
					.thenReturn(new ValidatorStatusCode(true));

			Element zeroCpu = parseRoot(
					"<StageAttributes><stage-num value=\"1\"/>"
							+ "<cpu-timeout value=\"0\"/>"
							+ "<wallclock-timeout value=\"20\"/></StageAttributes>");
			assertNull(invokeElementToStageAttributes(jobUtil, zeroCpu, 1, 10, 20));
			assertTrue(jobUtil.getErrorMessage().contains("cpu-timeout"), jobUtil.getErrorMessage());

			Element negativeWallclock = parseRoot(
					"<StageAttributes><stage-num value=\"1\"/>"
							+ "<cpu-timeout value=\"10\"/>"
							+ "<wallclock-timeout value=\"-5\"/></StageAttributes>");
			assertNull(invokeElementToStageAttributes(jobUtil, negativeWallclock, 1, 10, 20));
			assertTrue(jobUtil.getErrorMessage().contains("wallclock-timeout"), jobUtil.getErrorMessage());
		}
	}

	@Test
	public void jobLevelNonPositiveTimeoutsAreRejected() throws Exception {
		JobUtil jobUtil = new JobUtil();
		Queue queue = new Queue();
		queue.setId(QUEUE_ID);

		try (MockedStatic<CreateJob> createJob = Mockito.mockStatic(CreateJob.class);
			 MockedStatic<Queues> queues = Mockito.mockStatic(Queues.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class)) {
			queues.when(() -> Queues.get(QUEUE_ID)).thenReturn(queue);
			spaces.when(() -> Spaces.getName(SPACE_ID)).thenReturn("root");
			createJob.when(() -> CreateJob.isValid(
					anyInt(), anyInt(), anyInt(), anyInt(), any(), any()))
					.thenReturn(new ValidatorStatusCode(true));

			Element zeroWallclock = parseRoot(
					"<Job name=\"job\"><JobAttributes>"
							+ "<queue-id value=\"" + QUEUE_ID + "\"/>"
							+ "<wallclock-timeout value=\"0\"/>"
							+ "<cpu-timeout value=\"10\"/>"
							+ "<mem-limit value=\"1.0\"/>"
							+ "</JobAttributes></Job>");
			assertEquals(-1, invokeCreateJobFromElement(jobUtil, zeroWallclock));
			assertTrue(jobUtil.getErrorMessage().contains("wallclock-timeout"), jobUtil.getErrorMessage());

			Element negativeCpu = parseRoot(
					"<Job name=\"job\"><JobAttributes>"
							+ "<queue-id value=\"" + QUEUE_ID + "\"/>"
							+ "<wallclock-timeout value=\"20\"/>"
							+ "<cpu-timeout value=\"-5\"/>"
							+ "<mem-limit value=\"1.0\"/>"
							+ "</JobAttributes></Job>");
			assertEquals(-1, invokeCreateJobFromElement(jobUtil, negativeCpu));
			assertTrue(jobUtil.getErrorMessage().contains("cpu-timeout"), jobUtil.getErrorMessage());
		}
	}

	@Test
	public void jobLevelProcessorsAreValidatedForUploaderPermissions() throws Exception {
		Element jobElement = parseRoot(
				"<Job name=\"job\"><JobAttributes>"
						+ "<queue-id value=\"" + QUEUE_ID + "\"/>"
						+ "<wallclock-timeout value=\"20\"/>"
						+ "<cpu-timeout value=\"10\"/>"
						+ "<mem-limit value=\"1.0\"/>"
						+ "<preproc-id value=\"101\"/>"
						+ "<postproc-id value=\"102\"/>"
						+ "</JobAttributes></Job>");
		JobUtil jobUtil = new JobUtil();
		Queue queue = new Queue();
		queue.setId(QUEUE_ID);

		try (MockedStatic<CreateJob> createJob = Mockito.mockStatic(CreateJob.class);
			 MockedStatic<Queues> queues = Mockito.mockStatic(Queues.class);
			 MockedStatic<Spaces> spaces = Mockito.mockStatic(Spaces.class);
			 MockedStatic<Processors> processors = Mockito.mockStatic(Processors.class)) {
			queues.when(() -> Queues.get(QUEUE_ID)).thenReturn(queue);
			spaces.when(() -> Spaces.getName(SPACE_ID)).thenReturn("root");
			processors.when(() -> Processors.get(101)).thenReturn(new Processor());
			processors.when(() -> Processors.get(102)).thenReturn(new Processor());
			createJob.when(() -> CreateJob.isValid(USER_ID, QUEUE_ID, 10, 20, 101, 102))
					.thenReturn(new ValidatorStatusCode(
							false, "You do not have permission to use the given preprocessor"));
			createJob.when(() -> CreateJob.isValid(
					eq(USER_ID), eq(QUEUE_ID), eq(10), eq(20), isNull(), isNull()))
					.thenReturn(new ValidatorStatusCode(true));

			Integer jobId = invokeCreateJobFromElement(jobUtil, jobElement);

			assertEquals(-1, jobId);
			assertTrue(jobUtil.getErrorMessage().contains("permission"),
					"job-level processors must be permission-checked, was: " + jobUtil.getErrorMessage());
		}
	}

	@Test
	public void createJobsRechecksPairQuotaInsideTransactionUnderLock(@TempDir Path tempDir) throws Exception {
		Path xmlFile = tempDir.resolve("jobs.xml");
		Files.writeString(xmlFile,
				"<Jobs><Job name=\"job\"><JobAttributes/>"
						+ "<JobPair bench-id=\"1\" config-id=\"2\"/></Job></Jobs>",
				StandardCharsets.UTF_8);

		User user = new User();
		user.setPairQuota(5);
		Connection con = mock(Connection.class);
		PreparedStatement lockStatement = mock(PreparedStatement.class);
		ResultSet lockResults = mock(ResultSet.class);
		PreparedStatement quotaStatement = mock(PreparedStatement.class);
		ResultSet quotaResults = mock(ResultSet.class);
		PreparedStatement countStatement = mock(PreparedStatement.class);
		ResultSet countResults = mock(ResultSet.class);

		when(con.prepareStatement("SELECT starexec.LockUserJobLifecycle(?)")).thenReturn(lockStatement);
		when(lockStatement.executeQuery()).thenReturn(lockResults);
		when(lockResults.next()).thenReturn(false);
		when(con.prepareStatement("SELECT job_pair_quota FROM starexec.users WHERE id = ?"))
				.thenReturn(quotaStatement);
		when(quotaStatement.executeQuery()).thenReturn(quotaResults);
		when(quotaResults.next()).thenReturn(true, false);
		when(quotaResults.getInt(1)).thenReturn(5);
		when(con.prepareStatement("SELECT total_pairs FROM starexec.CountPairsByUser(?)"))
				.thenReturn(countStatement);
		when(countStatement.executeQuery()).thenReturn(countResults);
		when(countResults.next()).thenReturn(true, false);
		when(countResults.getLong(1)).thenReturn(5L);

		JobUtil jobUtil = new JobUtil();
		try (MockedStatic<XMLUtil> xmlUtil = Mockito.mockStatic(XMLUtil.class);
			 MockedStatic<Permissions> permissions = Mockito.mockStatic(Permissions.class);
			 MockedStatic<Users> users = Mockito.mockStatic(Users.class);
			 MockedStatic<Jobs> jobs = Mockito.mockStatic(Jobs.class);
			 MockedStatic<Common> common = Mockito.mockStatic(Common.class)) {
			xmlUtil.when(() -> XMLUtil.validateAgainstSchema(any(File.class), anyString()))
					.thenReturn(new ValidatorStatusCode(true));
			permissions.when(() -> Permissions.get(USER_ID, SPACE_ID)).thenReturn(new Permission(true));
			users.when(() -> Users.get(USER_ID)).thenReturn(user);
			jobs.when(() -> Jobs.countPairsByUser(USER_ID)).thenReturn(0);
			users.when(() -> Users.isDiskQuotaExceeded(USER_ID)).thenReturn(false);
			common.when(() -> Common.inTransaction(any())).thenAnswer(invocation -> {
				Common.TransactionalWork<?> work = invocation.getArgument(0);
				try {
					return work.run(con);
				} catch (Exception e) {
					throw new SQLException("Transaction rolled back: " + e.getMessage(), e);
				}
			});

			assertNull(jobUtil.createJobsFromFile(
					xmlFile.toFile(), USER_ID, SPACE_ID, JobXmlType.STANDARD, null));
			assertTrue(jobUtil.getErrorMessage().contains("remaining in your quota"),
					jobUtil.getErrorMessage());
			verify(con).prepareStatement("SELECT starexec.LockUserJobLifecycle(?)");
			verify(lockStatement).executeQuery();
			verify(quotaStatement).executeQuery();
			verify(countStatement).executeQuery();
		}
	}

	private static StageAttributes invokeElementToStageAttributes(
			JobUtil jobUtil, Element element, int maxStages, int cpuTimeout, int wallclock) throws Exception {
		Method method = JobUtil.class.getDeclaredMethod(
				"elementToStageAttributes", Element.class, int.class, int.class, int.class, int.class, long.class,
				int.class);
		method.setAccessible(true);
		return (StageAttributes) method.invoke(
				jobUtil, element, maxStages, USER_ID, cpuTimeout, wallclock, 1024L, QUEUE_ID);
	}

	private static Integer invokeCreateJobFromElement(JobUtil jobUtil, Element jobElement) throws Exception {
		Method method = JobUtil.class.getDeclaredMethod(
				"createJobFromElement", int.class, Integer.class, Element.class, HashMap.class,
				ConfigAttrMapPair.class, Connection.class);
		method.setAccessible(true);
		return (Integer) method.invoke(
				jobUtil, USER_ID, SPACE_ID, jobElement, new HashMap<>(), null, null);
	}

	private static Element parseRoot(String xml) throws Exception {
		DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
		factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
		Document document = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
		return document.getDocumentElement();
	}
}
