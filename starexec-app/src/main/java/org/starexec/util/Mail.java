package org.starexec.util;

import org.apache.commons.io.FileUtils;
import org.apache.commons.mail.DefaultAuthenticator;
import org.apache.commons.mail.Email;
import org.apache.commons.mail.SimpleEmail;
import org.starexec.constants.R;
import org.starexec.data.database.Reports;
import org.starexec.data.database.RunscriptErrors;
import org.starexec.data.database.Spaces;
import org.starexec.data.to.CommunityRequest;
import org.starexec.data.to.ErrorLog;
import org.starexec.data.to.JobStatus;
import org.starexec.data.to.Report;
import org.starexec.data.to.User;
import org.starexec.logger.StarLogger;
import org.starexec.servlets.PasswordReset;

import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.nio.charset.StandardCharsets;

/**
 * Contains utilities for sending mail from the local SMTP server
 */
public class Mail {
	private static final StarLogger log = StarLogger.getLogger(Mail.class);
	public static final String EMAIL_CODE = "conf";            // Param string for email verification codes
	public static final String CHANGE_EMAIL_CODE = "changeEmail";
	public static final String LEADER_RESPONSE = "lead";    // Param string for leader response decisions

	/**
	 * Sends an e-mail to one address. See {@link #mail(String, String, Collection)}.
	 *
	 * @return true if the SMTP server accepted the message, false if nothing was sent
	 */
	public static boolean mail(String message, String subject, String to) {
		final List<String> toList = Collections.singletonList(to);
		return mail(message, subject, toList) == 1;
	}

	/**
	 * Sends an e-mail from the configured SMTP server to each address, as a message of its own.
	 *
	 * <p>One message per address: an address commons-email cannot use (the seeded admin account's is
	 * the bare word {@code admin}), or one the SMTP server refuses, fails the message it is on, so a
	 * message shared by all the addresses reached none of them. Separate messages also keep the
	 * recipients' addresses from each other.
	 *
	 * @param message The body of the message
	 * @param subject The subject of the message
	 * @param to The e-mail addresses to send the message to
	 * @return how many of the addresses the SMTP server accepted a message for, 0 if there are none.
	 *     Acceptance is all SMTP reports: an accepted message can still bounce later, and the bounce
	 *     goes to the sender address, not back to this call (RFC 5321, section 6.1).
	 */
	public static int mail(String message, String subject, Collection<String> to) {
		final List<String> addresses;
		try {
			if (to == null || to.isEmpty()) {
				return 0;
			}
			// Copied once, before sending: a collection call after a send could throw and turn accepted
			// messages into a reported failure.
			addresses = new ArrayList<>(to);
		} catch (Exception e) {
			// Collection failures can echo recipients; omit exception details.
			log.warn("Error in mail function");
			return 0;
		}

		log.info("Sending email to " + addresses.size() + " recipient(s)");
		int accepted = 0;
		for (String address : addresses) {
			if (send(message, subject, address)) {
				accepted++;
			}
		}
		if (accepted == addresses.size()) {
			log.info("Email sent successfully to " + accepted + " recipient(s)");
		} else {
			log.info("Email sent to " + accepted + " of " + addresses.size() + " recipient(s)");
		}
		return accepted;
	}

	/**
	 * Sends one message to one address.
	 *
	 * @return true if the SMTP server accepted the message
	 */
	private static boolean send(String message, String subject, String address) {
		try {
			// Try to send using normal SMTP with fast timeouts
			final Email email = new SimpleEmail();
			email.setHostName(R.EMAIL_SMTP);
			email.setSmtpPort(R.EMAIL_SMTP_PORT);
			email.setSubject(subject);
			email.setMsg(message);

			// Set short timeouts to fail fast if email server is not available
			email.setSocketConnectionTimeout(5000); // 5 seconds to connect
			email.setSocketTimeout(10000); // 10 seconds to send

			if (!R.EMAIL_USER.isEmpty() && !R.EMAIL_PWD.isEmpty()) {
				email.setAuthenticator(new DefaultAuthenticator(R.EMAIL_USER, R.EMAIL_PWD));
				email.setStartTLSEnabled(true);
			}

			String fromAddress = !R.EMAIL_USER.isEmpty() ? R.EMAIL_USER : R.EMAIL_FROM;
			email.setFrom(fromAddress);
			email.addTo(address);
			email.send();
			return true;
		} catch (Exception e) {
			// Address parsing and transport failures can echo the recipient; omit exception details.
			log.warn("Failed to send email via SMTP");
			log.debug("Email sending failed - content not logged for security reasons");
			return false;
		}
	}

	/**
	 * Emails a user's request to join a community to each of the community's leaders, so they can
	 * approve or decline it. Each leader gets a message of their own (see
	 * {@link #mail(String, String, Collection)}), and the log says how many of them it reached.
	 *
	 * @param user the user trying to join the community
	 * @param comReq The community request containing the information to construct the e-mail
	 * @author Todd Elvers
	 */
	public static void sendCommunityRequest(User user, CommunityRequest comReq) {
		final int communityId = comReq.getCommunityId();
		final List<User> leaders = Spaces.getLeaders(communityId);
		if (leaders == null) {
			log.warn(String.format("The request of user [%d] to join community [%d] was not emailed: could not"
					+ " read the community's leaders", user.getId(), communityId));
			return;
		}
		if (leaders.isEmpty()) {
			log.warn(String.format("The request of user [%d] to join community [%d] was not emailed: the"
					+ " community has no leader", user.getId(), communityId));
			return;
		}
		try {
			String communityName = Spaces.getName(communityId);

			List<String> leaderEmails = new ArrayList<>();
			for (User leader : leaders) {
				leaderEmails.add(leader.getEmail());
			}

			final String email = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/community_request_email.txt"), StandardCharsets.UTF_8)
				.replace("$$USERID$$", Integer.toString(user.getId()))
				.replace("$$COMMUNITY$$", communityName)
				.replace("$$NEWUSER$$", user.getFullName())
				.replace("$$EMAIL$$", user.getEmail())
				.replace("$$INSTITUTION$$", user.getInstitution())
				.replace("$$MESSAGE$$", comReq.getMessage())
				.replace("$$APPROVE$$", Util.url(String
					.format("public/verification/email?%s=%s&%s=%s", Mail.EMAIL_CODE, comReq
							.getCode(), Mail.LEADER_RESPONSE, "approve")))
				.replace("$$DECLINE$$", Util.url(String
					.format("public/verification/email?%s=%s&%s=%s", Mail.EMAIL_CODE, comReq
							.getCode(), Mail.LEADER_RESPONSE, "decline")));

			final int sent = Mail.mail(email, "STAREXEC - Request to join " + communityName, leaderEmails);
			final String outcome = String.format(
					"The request of user [%d] to join community [%d] was emailed to %d of its %d leader(s)",
					user.getId(), communityId, sent, leaders.size());
			if (sent == leaders.size()) {
				log.info(outcome);
			} else {
				log.warn(outcome);
			}
		} catch (IOException e) {
			log.warn("Could not send community request email because the template file could not be read.", e);
		}
	}

	/**
	 * Sends an email to a given user with a hyperlink to
	 * activate their account
	 *
	 * @param user the user to send the email to
	 * @param code the activation code to send
	 * @return true if the SMTP server accepted the email; false if it was not sent, including when
	 *     the template cannot be read
	 * @author Todd Elvers
	 */
	public static boolean sendActivationCode(User user, String code) {
		try {
			final String email = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/activation_email.txt"), StandardCharsets.UTF_8)
				.replace("$$USER$$", user.getFullName())
				.replace("$$LINK$$",
					Util.url(String.format("public/verification/email?%s=%s", Mail.EMAIL_CODE, code)))
			;

			// Send email
			boolean sent = Mail.mail(email, "STAREXEC - Verify your account", user.getEmail());
			if (sent) {
				log.info(String.format("Sent activation email for user [%d]", user.getId()));
			}
			return sent;
		} catch (IOException e) {
			log.warn("Could not send activation email because the template file could not be read.");
			return false;
		}
	}

	public static void sendEmailChangeValidation(String newEmail, String code) {
		try {	
			String email = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/change_email.txt"), StandardCharsets.UTF_8)
				.replace(
					"$$LINK$$",
					Util.url(String.format("public/verification/email?%s=%s", Mail.CHANGE_EMAIL_CODE, code)))
			;
			Mail.mail(email, "STAREXEC - Change Email", newEmail);
		} catch (IOException e) {
			log.warn("Could not send email change validation because the template file could not be read.");
		}
	}

	/**
	 * Sends an email to a user to notify them about the result of their request
	 * to join a community
	 *
	 * @param user the user that requested to join the community
	 * @param wasApproved the result of their request to join a community
	 * @param wasDeleted whether or not the user was removed from the system as a result of a decline
	 * @param communityName the name of the community the user requested to join
	 * @throws IOException if approved_email or declined_email cannot be found
	 * @author Todd Elvers
	 */
	public static void sendRequestResults(User user, String communityName, boolean wasApproved, boolean wasDeleted)
			throws IOException {
		if (wasApproved) {
			String email = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/approved_email.txt"), StandardCharsets.UTF_8)
				.replace("$$USER$$", user.getFullName())
				.replace("$$COMMUNITY$$", communityName)
				.replace("$$LINK$$", Util.url("secure/index.jsp"))
			;
			;

			// Send email
			Mail.mail(email, "STAREXEC - Approved to join " + communityName, user.getEmail());
			log.info(String
					.format("Notification email sent to user [%s] - their request to join the %s community was " +
					        "approved", user
							.getFullName(), communityName));
		} else {
			// Configure pre-built message
			String email;
			if (wasDeleted) {
				email = org.apache.commons.io.FileUtils.readFileToString(new java.io.File(org.starexec.constants.R.CONFIG_PATH, "/email/declined_deleted_email.txt"), java.nio.charset.StandardCharsets.UTF_8)
					.replace("$$LINK$$", Util.url("public/registration.jsp"))
				;
			} else {
				email = org.apache.commons.io.FileUtils.readFileToString(new java.io.File(org.starexec.constants.R.CONFIG_PATH, "/email/declined_email.txt"), java.nio.charset.StandardCharsets.UTF_8);
			}

			email = email.replace("$$USER$$", user.getFullName())
				.replace("$$COMMUNITY$$", communityName)
			;

			// Send email
			Mail.mail(email, "STAREXEC - Declined to join " + communityName, user.getEmail());
			log.info(String.format(
					"Notification email sent to user [%s] - their request to join to the %s community was declined",
					user.getFullName(),
					communityName
			));
		}
	}

	/**
	 * Sends an email to a user who has requested to reset their password containing
	 * a hyperlink to a page where a temporary password is generated
	 *
	 * @param newUser the user requesting to reset their password
	 * @param code the UUID code used to create a safe hyperlink to email to the user
	 * @return true if the SMTP server accepted the email, false if it was not sent
	 * @throws IOException if password_reset_email cannot be found
	 * @author Todd Elvers
	 */
	public static boolean sendPasswordReset(User newUser, String code) throws IOException {
		String email = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/password_reset_email.txt"), StandardCharsets.UTF_8)
			.replace("$$USER$$", newUser.getFullName())
			.replace("$$LINK$$", Util.url(String.format("public/reset_password?%s=%s",
					PasswordReset.PASS_RESET, code))
			)
		;
		;

		// Send email
		boolean sent = Mail.mail(email, "STAREXEC - Password reset", newUser.getEmail());
		if (sent) {
			log.info(String.format("Password reset email sent to user [%s].", newUser.getFullName()));
		}
		return sent;
	}

	/**
	 * Emails a user an administrator created, with the password the administrator chose
	 *
	 * @param user the new user
	 * @param password the password the administrator set
	 * @return true if the SMTP server accepted the email; false if it was not sent, including when
	 *     the template cannot be read
	 */
	public static boolean sendPassword(User user, String password) {
		try {
			String email = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/new_user_password.txt"), StandardCharsets.UTF_8)
					.replace("$$USER$$", user.getFullName())
					.replace("$$PASS$$", password)
					;
					;

			// Send email
			boolean sent = Mail.mail(email, "STAREXEC - new user password", user.getEmail());
			if (sent) {
				log.info(String.format("New user password email sent to user [%s].", user.getFullName()));
			}
			return sent;
		} catch (IOException e) {
			log.warn("Could not send password email because the template file could not be read.", e);
			return false;
		}
	}

	/**
	 * Checks whether or not a report was already emailed today based on if the corresponding file exists.
	 *
	 * @return true if a report was already emailed today, else false
	 * @author Albert Giegerich
	 */
	public static boolean reportsEmailedToday() {
		log.debug("Checking if a report was already emailed today...");
		SimpleDateFormat yearMonthDay = new SimpleDateFormat("yyyy-MM-dd");
		java.util.Date today = new java.util.Date();
		String todaysDate = yearMonthDay.format(today);

		File reportsEmailsDirectory = new File(R.STAREXEC_DATA_DIR, "/reports/");

		Iterator<File> reportsIter = FileUtils.iterateFiles(reportsEmailsDirectory, new String[]{"txt"}, false);

		while (reportsIter.hasNext()) {
			// check every report file to see if there is one that was created today
			File reports = reportsIter.next();
			String filename = reports.getName();
			log.debug("Found report file with name: " + filename);
			if (filename.matches(todaysDate + ".txt")) {
				log.debug("A report was already emailed today.");
				return true;
			}
		}
		log.debug("A report was not already emailed today.");
		return false;
	}

	/**
	 * Emails reports to subscribed users.
	 *
	 * @param recipients the subscribed users to send reports to.
	 * @param email the reports email
	 * @author Albert Giegerich
	 */
	public static void sendReports(List<User> recipients, String email) {
		for (User user : recipients) {
			String finalEmail = email.replace("$$USER$$", user.getFullName());
			Mail.mail(finalEmail, "STAREXEC - REPORT", user.getEmail());
			try {
				// wait a while before sending the next email
				TimeUnit.SECONDS.sleep(R.WAIT_TIME_BETWEEN_EMAILING_REPORTS);
			} catch (InterruptedException e) {
				log.debug("Interrupted while waiting between sending reports", e);
			}
		}
	}

	/**
	 * Generates the reports email from the report data.
	 * Does not replace $$USER$$ with any users name.
	 *
	 * @return the String representation of the email.
	 * @author Albert Giegerich
	 */
	public static String generateGenericReportsEmail() throws IOException, SQLException {
		String email;
		{
		try {
			email = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/reports_email.txt"), StandardCharsets.UTF_8);
		} catch (IOException e) {
			throw new IOException("Could not open reports_email.txt", e);
		}
		}

		SimpleDateFormat yearMonthDay = new SimpleDateFormat("MMMMM dd, yyyy");
		Calendar calendar = Calendar.getInstance();
		java.util.Date today = calendar.getTime();
		calendar.add(Calendar.DAY_OF_MONTH, -7);

		java.util.Date lastWeek = calendar.getTime();

		String todaysDate = yearMonthDay.format(today);
		String lastWeeksDate = yearMonthDay.format(lastWeek);

		List<Report> mainReports = Reports.getAllReportsNotRelatedToQueues();
		List<List<Report>> reportsByQueue = Reports.getAllReportsForAllQueues();
		if (mainReports == null || reportsByQueue == null) {
			throw new NullPointerException("Reports are null.");
		}

		StringBuilder reportBuilder = new StringBuilder();

		// build the main reports string
		for (Report report : mainReports) {
			reportBuilder.append(report.getEventName()).append(": ").append(report.getOccurrences()).append("\n");
		}
		final String mainReportsString = reportBuilder.toString();

		// clear the report builder
		reportBuilder.delete(0, reportBuilder.length());

		// build the queue reports string
		for (List<Report> reportsForOneQueue : reportsByQueue) {
			String currentQueueName = reportsForOneQueue.get(0).getQueueName();
			reportBuilder.append("queue: ").append(currentQueueName).append("\n");
			for (Report report : reportsForOneQueue) {
				reportBuilder.append("  ").append(report.getEventName()).append(": ").append(report.getOccurrences())
				             .append("\n");
			}
		}
		final String reportsByQueueString = reportBuilder.toString();

		return email.replace("$$DATE$$", lastWeeksDate + " to " + todaysDate)
			.replace("$$MAIN_REPORTS$$", mainReportsString)
			.replace("$$QUEUE_REPORTS$$", reportsByQueueString)
		;
	}


	public static final int MAX_ERROR_LOG_MESSAGE_CHARS = 4096;

	/**
	 * Emails the error log report to each of the given users.
	 *
	 * @param errorLogs the error logs the report lists
	 * @param usersToEmail the users to email it to
	 * @return how many of the users' addresses the SMTP server accepted the report for (see
	 *     {@link #mail(String, String, Collection)})
	 */
	public static int sendErrorLogEmails(List<ErrorLog> errorLogs, List<User> usersToEmail) {
		return sendErrorLogEmails(errorLogs, errorLogs.size(), usersToEmail);
	}

	/**
	 * Emails a bounded error log report to each of the given users, prepending a summary header
	 * when {@code totalLogCount} exceeds {@code errorLogs.size()} and truncating individual
	 * messages beyond {@link #MAX_ERROR_LOG_MESSAGE_CHARS}.
	 *
	 * @param errorLogs the error logs included in the report
	 * @param totalLogCount total number of rows present in the snapshot before truncation
	 * @param usersToEmail the users to email it to
	 * @return how many of the users' addresses the SMTP server accepted the report for (see
	 *     {@link #mail(String, String, Collection)})
	 */
	public static int sendErrorLogEmails(List<ErrorLog> errorLogs, long totalLogCount, List<User> usersToEmail) {
		StringBuilder message = new StringBuilder();

		message.append(getYesterdayRunscriptErrors());

		long omitted = Math.max(0L, totalLogCount - errorLogs.size());
		if (omitted > 0L) {
			message.append("Summary: showing the most recent ")
				.append(errorLogs.size())
				.append(" of ")
				.append(totalLogCount)
				.append(" error log(s) (")
				.append(omitted)
				.append(" omitted).\n\n");
		}

		for (ErrorLog log : errorLogs) {
			message.append("Time: ");
			message.append(log.getTime());
			message.append("\nLevel: ");
			message.append(log.getLevel().toString());
			message.append("\n");
			message.append(truncateErrorLogMessage(log.getMessage()));
			message.append("\n\n");
		}
		List<String> emails = usersToEmail.stream().map(User::getEmail).collect(Collectors.toList());

		log.info("Emailing error log reports to " + emails.size() + " recipient(s)");
		final int sent = Mail.mail(message.toString(), "Error Reports", emails);
		if (sent < emails.size()) {
			log.warn("The error log report was emailed to " + sent + " of " + emails.size() + " recipient(s)");
		}
		return sent;
	}

	private static String truncateErrorLogMessage(String rawMessage) {
		if (rawMessage == null) {
			return "";
		}
		if (rawMessage.length() <= MAX_ERROR_LOG_MESSAGE_CHARS) {
			return rawMessage;
		}
		int omittedChars = rawMessage.length() - MAX_ERROR_LOG_MESSAGE_CHARS;
		return rawMessage.substring(0, MAX_ERROR_LOG_MESSAGE_CHARS)
			+ "\n... [truncated " + omittedChars + " chars]";
	}

	private static String getYesterdayRunscriptErrors() {
		try {
			final Calendar cal = Calendar.getInstance();
			cal.add(Calendar.DATE, -1);
			java.sql.Date yesterday = new java.sql.Date(cal.getTime().getTime());
			int count = RunscriptErrors.getCount(yesterday, yesterday);
			if (count > 0) {
				return "Yesterday there were " + count + "RunscriptErrors\n"
					+ RunscriptErrors.getUrl(yesterday, yesterday)
					+ "\n-------\n\n";
			}
		} catch (Exception e) {
			log.error("", e);
		} finally {
			// nothing to do
		}
		return "";
	}

	/**
	 * Stores the reports email as a text file.
	 *
	 * @param email the reports email.
	 * @author Albert Giegerich
	 */
	public static void storeReportsEmail(String email) throws IOException {
		email = email.replace("$$USER$$", "");

		SimpleDateFormat yearMonthDay = new SimpleDateFormat("yyyy-MM-dd");
		java.util.Date currentTime = new java.util.Date();

		// save the reports as todays date yyyy-MM-dd.txt
		String todaysDate = yearMonthDay.format(currentTime);
		String filename = todaysDate + ".txt";
		File todaysReport = new File(R.STAREXEC_DATA_DIR + "/reports/", filename);

		log.debug("Storing reports email as " + R.STAREXEC_DATA_DIR + "/reports/" + filename);
		todaysReport.createNewFile();
		FileUtils.writeStringToFile(todaysReport, email, "UTF8", false);
	}

	/**
	 * Notify User of a changed JobStatus.
	 * `user` needs to have set a name and email
	 * @param user
	 * @param jobId
	 * @param status New status of Job
	 */
	public static void notifyUserOfJobStatus(User user, int jobId, JobStatus status) {
		final String method = "notifyUserOfJobStatus";
		String message = "";
		try {
			message = FileUtils.readFileToString(new File(R.CONFIG_PATH, "/email/notifyJob_email.txt"), StandardCharsets.UTF_8);
		} catch (Exception e) {
			log.error(method, "Cannot open email template", e);
			return;
		}

		final String url = Util.url("secure/details/job.jsp?id=") + jobId;

		message = message
			.replace("$$JOBID$$", Integer.toString(jobId))
			.replace("$$JOBLINK$$", url)
			.replace("$$JOBSTATUS$$", status.toString())
			.replace("$$USER$$", user.toString());

		final String subject = "STAREXEC Job " + jobId + ": " + status.toString();

		mail(message, subject, user.getEmail());
	}
}
