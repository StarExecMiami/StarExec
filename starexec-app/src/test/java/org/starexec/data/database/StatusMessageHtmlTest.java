package org.starexec.data.database;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.starexec.data.security.GeneralSecurity;

public class StatusMessageHtmlTest {

    @Test
    public void normalizeInputHandlesNullAndWhitespaceSafely() {
        assertEquals("", StatusMessage.normalizeInput(null));
        assertEquals("", StatusMessage.normalizeInput("   \t\n  "));
        assertEquals("Maintenance window", StatusMessage.normalizeInput("  Maintenance window  "));
    }

    @Test
    public void formatStatusHtmlEscapesMessageAndSafeUrl() {
        String rawUrl = "https://example.org/notice?a=1&b='x'";
        String html = StatusMessage.formatStatusHtml("<script>alert(1)</script>Maintenance", rawUrl);
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("b='x'"));
        assertTrue(html.contains("id='system-status-message'"));
        assertTrue(html.contains("class='status-message alert alert--warning'"));
        assertTrue(html.contains("role='status'"));
        assertTrue(html.contains("aria-live='polite'"));
        assertTrue(html.contains("<p class='alert__message'>&lt;script&gt;alert(1)&lt;/script&gt;Maintenance"
                + "<a class='status-message__link' href='" + GeneralSecurity.getHTMLAttributeSafeString(rawUrl)
                + "'>More Information</a></p>"));
        assertTrue(html.contains("aria-label='Dismiss status notice'"));
        assertTrue(html.contains("&#39;x&#39;"));
    }

    @Test
    public void formatStatusHtmlRejectsUnsafeUrlSchemes() {
        String html = StatusMessage.formatStatusHtml("Notice", "javascript:alert(1)");
        assertFalse(html.contains("javascript:"));
        assertFalse(html.contains("<a "));
        assertTrue(html.contains("<p class='alert__message'>Notice</p>"));
    }

    @Test
    public void formatStatusHtmlHandlesNullInputs() {
        String html = StatusMessage.formatStatusHtml(null, null);
        assertTrue(html.contains("<p class='alert__message'></p>"));
    }
}
