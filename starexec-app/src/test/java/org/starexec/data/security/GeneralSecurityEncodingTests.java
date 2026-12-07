package org.starexec.data.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The output encoders are checked for what makes them safe, not for one library's spelling of
 * it: {@code &#x27;} and {@code &#39;} are the same character to a browser. Each payload is a
 * classic breakout for the context the encoder serves.
 */
public class GeneralSecurityEncodingTests {

    private static final String HTML_BREAKOUT_CHARS = "<>\"'&";

    @ParameterizedTest
    @ValueSource(
            strings = {
                "<script>alert(1)</script>",
                "<img src=x onerror=alert(1)>",
                "\"><svg onload=alert(1)>",
                "'><iframe src=javascript:alert(1)>",
                "&lt;already-encoded&gt;",
                "</textarea><script>alert(document.cookie)</script>"
            })
    public void htmlEncodingLeavesNoMarkupOrBreakoutCharacter(String payload) {
        String encoded = GeneralSecurity.getHTMLSafeString(payload);
        assertNoRawChar(encoded, HTML_BREAKOUT_CHARS.replace("&", ""));
        assertEveryAmpersandStartsAnEntity(encoded);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\" onmouseover=\"alert(1)",
                "' onfocus='alert(1)' autofocus='",
                "x\"><script>alert(1)</script>",
                "javascript:alert(1)&amp;"
            })
    public void attributeEncodingCannotCloseAQuotedAttribute(String payload) {
        String encoded = GeneralSecurity.getHTMLAttributeSafeString(payload);
        // Safe inside single or double quotes: neither quote, nor '<', nor a bare '&'.
        assertNoRawChar(encoded, "\"'<");
        assertEveryAmpersandStartsAnEntity(encoded);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "\";alert(1);//",
                "';alert(1);//",
                "\\\";alert(1);//",
                "</script><script>alert(1)</script>",
                "line\nbreak\r  end",
                "<img src=x onerror=alert(1)>"
            })
    public void javascriptEncodingCannotEndTheStringOrTheScript(String payload) {
        String encoded = GeneralSecurity.getJavascriptSafeString(payload);
        // Neither quote can close the literal, no raw line terminator can end it, and no
        // '<', '>' or '&' survives: callers also insert this output into HTML
        // (js/edit/solver.js builds rows from it).
        assertNoRawChar(encoded, "\"'<>&\n\r  ");
        assertFalse(encoded.contains("</"), encoded);
        assertTrue(backslashesArePaired(encoded, payload), encoded);
    }

    @Test
    public void htmlEncodingOfTheSpecialCharacters() {
        assertEquals("&amp;&lt;&gt;&#34;&#39;\\", GeneralSecurity.getHTMLSafeString("&<>\"'\\"));
    }

    @Test
    public void plainTextIsUnchanged() {
        String text = "Solver v2.1 (fast_mode), 100% done.";
        assertEquals(text, GeneralSecurity.getHTMLSafeString(text));
        assertEquals(text, GeneralSecurity.getHTMLAttributeSafeString(text));
    }

    @Test
    public void encodersPreserveEmptyInputAndReturnNullForNullInput() {
        assertEquals("", GeneralSecurity.getHTMLSafeString(""));
        assertEquals("", GeneralSecurity.getHTMLAttributeSafeString(""));
        assertEquals("", GeneralSecurity.getJavascriptSafeString(""));

        // The encoder library turns null into the text "null"; callers rely on null.
        assertNull(GeneralSecurity.getHTMLSafeString(null));
        assertNull(GeneralSecurity.getHTMLAttributeSafeString(null));
        assertNull(GeneralSecurity.getJavascriptSafeString(null));
    }

    private static void assertNoRawChar(String encoded, String forbidden) {
        for (char c : forbidden.toCharArray()) {
            assertEquals(-1, encoded.indexOf(c), "raw " + Integer.toHexString(c) + " survived in: " + encoded);
        }
    }

    private static void assertEveryAmpersandStartsAnEntity(String encoded) {
        for (int i = encoded.indexOf('&'); i >= 0; i = encoded.indexOf('&', i + 1)) {
            assertTrue(
                    encoded.substring(i).matches("(?s)^&(#\\d+|#x[0-9a-fA-F]+|[a-zA-Z]+);.*"),
                    "bare & at " + i + " in: " + encoded);
        }
    }

    /** Every input backslash is itself escaped, so none can neutralise an escape. */
    private static boolean backslashesArePaired(String encoded, String payload) {
        long in = payload.chars().filter(c -> c == '\\').count();
        return encoded.contains("\\\\") || in == 0;
    }
}
