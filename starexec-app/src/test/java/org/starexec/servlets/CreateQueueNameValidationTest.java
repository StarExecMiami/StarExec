package org.starexec.servlets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;
import org.starexec.data.security.QueueSecurity;
import org.starexec.data.security.ValidatorStatusCode;
import org.starexec.util.Validator;

/** CreateQueue must refuse a queue name that is not a valid primitive name before using it. */
class CreateQueueNameValidationTest {

    @BeforeAll
    static void loadPatterns() {
        Validator.initialize();
    }

    private static ValidatorStatusCode validate(String queueName) throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("name")).thenReturn(queueName);
        when(request.getParameter("cpuTimeout")).thenReturn("10");
        when(request.getParameter("wallTimeout")).thenReturn("10");
        when(request.getParameter("numberOfJobs")).thenReturn("1");
        Method isRequestValid = CreateQueue.class.getDeclaredMethod("isRequestValid", HttpServletRequest.class);
        isRequestValid.setAccessible(true);
        try (MockedStatic<QueueSecurity> security = mockStatic(QueueSecurity.class)) {
            security.when(() -> QueueSecurity.canUserMakeQueue(anyInt(), anyString()))
                    .thenReturn(new ValidatorStatusCode(true));
            return (ValidatorStatusCode) isRequestValid.invoke(null, request);
        }
    }

    @Test
    void aNameWithShellSyntaxIsRefused() throws Exception {
        ValidatorStatusCode status = validate("q;id");
        assertFalse(status.isSuccess());
        assertEquals("The queue name is not valid", status.getMessage());
    }

    @Test
    void aMissingOrTooLongNameIsRefused() throws Exception {
        assertFalse(validate(null).isSuccess());
        assertFalse(validate("x".repeat(63)).isSuccess());
    }

    @Test
    void anOrdinaryNameIsAccepted() throws Exception {
        assertTrue(validate("all_nodes").isSuccess());
    }

    @Test
    void queueNameUniquenessCheckUsesStoredDotQSuffix() throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getParameter("name")).thenReturn("all");
        when(request.getParameter("cpuTimeout")).thenReturn("10");
        when(request.getParameter("wallTimeout")).thenReturn("10");
        when(request.getParameter("numberOfJobs")).thenReturn("1");
        Method isRequestValid = CreateQueue.class.getDeclaredMethod("isRequestValid", HttpServletRequest.class);
        isRequestValid.setAccessible(true);
        try (MockedStatic<QueueSecurity> security = mockStatic(QueueSecurity.class)) {
            security.when(() -> QueueSecurity.canUserMakeQueue(anyInt(), org.mockito.ArgumentMatchers.eq("all.q")))
                    .thenReturn(new ValidatorStatusCode(false, "The requested queue name is already in use. Please select another."));
            ValidatorStatusCode status = (ValidatorStatusCode) isRequestValid.invoke(null, request);
            assertFalse(status.isSuccess());
            security.verify(() -> QueueSecurity.canUserMakeQueue(anyInt(), org.mockito.ArgumentMatchers.eq("all.q")));
        }
    }
}
