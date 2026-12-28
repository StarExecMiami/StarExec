package org.starexec.data.database;

import org.starexec.data.security.GeneralSecurity;
import org.starexec.logger.StarLogger;

import com.google.gson.*;
import java.sql.SQLException;

public class StatusMessage {
	private static final StarLogger log = StarLogger.getLogger(StatusMessage.class);
	private static final Gson gson = new GsonBuilder().create();

	private StatusMessage() {} // Class is not instantiable

	/**
	 * Formats an enabled status banner safely for HTML output.
	 * Escapes message text and only renders a link for http(s) or site-relative URLs.
	 */
	public static String formatStatusHtml(String message, String url) {
		String safeMessage = GeneralSecurity.getHTMLSafeString(message == null ? "" : message);
		String trimmedUrl = url == null ? "" : url.trim();
		String linkHtml = "";
		if (trimmedUrl.startsWith("http://") || trimmedUrl.startsWith("https://") || trimmedUrl.startsWith("/")) {
			String safeUrl = GeneralSecurity.getHTMLAttributeSafeString(trimmedUrl);
			linkHtml = "<a class='status-message__link' href='" + safeUrl + "'>More Information</a>";
		}
		return "<div id='system-status-message' class='status-message alert alert--warning' role='status' aria-live='polite' aria-atomic='true'>"
				+ "<span class='alert__icon' aria-hidden='true'>"
				+ "<svg width='20' height='20' viewBox='0 0 24 24' fill='none' stroke='currentColor' stroke-width='2' stroke-linecap='round' stroke-linejoin='round'>"
				+ "<circle cx='12' cy='12' r='10'></circle>"
				+ "<line x1='12' y1='8' x2='12' y2='12'></line>"
				+ "<line x1='12' y1='16' x2='12.01' y2='16'></line>"
				+ "</svg>"
				+ "</span>"
				+ "<div class='alert__content'><p class='alert__message'>"
				+ safeMessage + linkHtml
				+ "</p></div>"
				+ "<button type='button' class='alert__close' aria-label='Dismiss status notice'>&times;</button>"
				+ "</div>";
	}

	static String normalizeInput(String value) {
		return value == null ? "" : value.trim();
	}

	public static void set(boolean enabled, String message, String url) throws SQLException {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT starexec.SetStatusMessage(?, ?, ?)");
			ps.setBoolean(1, enabled);
			ps.setString(2, normalizeInput(message));
			ps.setString(3, normalizeInput(url));
			ps.execute();
		} finally {
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}

	public static String getAsHtml() {
		final String html;
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		java.sql.ResultSet results = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT * FROM starexec.GetStatusMessage()");
			results = ps.executeQuery();
			if (results.next()) {
				if (results.getBoolean("enabled")) {
					final String message = results.getString("message");
					final String url = results.getString("url");
					html = formatStatusHtml(message, url);
				} else {
					html = "";
				}
			} else {
				html = "";
			}
		} catch (SQLException e) {
			log.error("getAsHtml", e);
			return "";
		} finally {
			Common.safeClose(results);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
		return html;
	}

	public static String getAsJson() {
		java.sql.Connection con = null;
		java.sql.PreparedStatement ps = null;
		java.sql.ResultSet results = null;
		try {
			con = Common.getConnection();
			ps = con.prepareStatement("SELECT * FROM starexec.GetStatusMessage()");
			results = ps.executeQuery();
			JsonObject json = new JsonObject();
			if (results.next()) {
				json.addProperty("enabled", results.getBoolean("enabled"));
				if (results.getBoolean("enabled")) {
					json.addProperty("message", results.getString("message"));
					json.addProperty("url", results.getString("url"));
				}
			} else {
				json.addProperty("enabled", false);
			}
			return gson.toJson(json);
		} catch (SQLException e) {
			log.error("getAsHtml", e);
			return "{}";
		} finally {
			Common.safeClose(results);
			Common.safeClose(ps);
			Common.safeClose(con);
		}
	}
}
