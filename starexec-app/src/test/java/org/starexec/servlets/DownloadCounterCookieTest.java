package org.starexec.servlets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.starexec.constants.R;

/** The job-output progress counters carry the same cookie attributes as every other cookie. */
class DownloadCounterCookieTest {

    @Test
    void aCounterCookieIsHttpOnlyScopedAndSecureAsConfigured() throws Exception {
        Method counterCookie = Download.class.getDeclaredMethod("counterCookie", String.class, String.class);
        counterCookie.setAccessible(true);
        Cookie cookie = (Cookie) counterCookie.invoke(null, "Pairs-Found", "12");

        assertEquals("Pairs-Found", cookie.getName());
        assertEquals("12", cookie.getValue());
        assertTrue(cookie.isHttpOnly());
        assertEquals("/" + R.STAREXEC_APPNAME, cookie.getPath());
        assertEquals(R.SECURE_COOKIES, cookie.getSecure());
    }
}
