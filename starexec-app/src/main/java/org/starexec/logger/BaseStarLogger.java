package org.starexec.logger;

import ch.qos.logback.classic.Level;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Created by agieg on 2/10/2017.
 */
public abstract class BaseStarLogger {
    protected final Logger log;
    protected final String name;
    private static final String methodSeparator = " - ";

    protected BaseStarLogger(Class<?> clazz) {

        log = LoggerFactory.getLogger(clazz);
        this.name = clazz.getName();
    }

    protected BaseStarLogger(String name) {
        log = LoggerFactory.getLogger(name);
        this.name = name;
    }

    protected BaseStarLogger(Logger log) {
        this.log = log;
        this.name = log.getName();
    }

    public static void turnOffLogging() {
        ((ch.qos.logback.classic.Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME)).setLevel(Level.OFF);
    }

    public String getName() {
        return log.getName();
    }

    public void setLevel(StarLevel level) {
        ((ch.qos.logback.classic.Logger) log).setLevel(level.get());
    }

    public void entry(String method) {
        sendToLogger(StarLevel.DEBUG, prefix(method) + "Entering method " + method + ".", null);
    }

    public void exit(String method) {
        sendToLogger(StarLevel.DEBUG, prefix(method) + "Leaving method " + method + ".", null);
    }

    /**
     * Whether a DEBUG message would be written. Guard a debug line with it when building the
     * message costs something, a database query for example.
     */
    public boolean isDebugEnabled() {
        return log.isDebugEnabled();
    }

    public void debug(final String message) {
        log(StarLevel.DEBUG, null, message, null);
    }

    public void debug(final String method, final String message) {
        log(StarLevel.DEBUG, method, message, null);
    }

    public void debug(final String message, final Throwable t) {
        log(StarLevel.DEBUG, null, message, t);
    }

    public void debug(final String method, final String message, final Throwable t) {
        log(StarLevel.DEBUG, method, message, t);
    }

    public void info(final String method, final String message) {
        log(StarLevel.INFO, method, message, null);
    }

    public void info(final String message) {
        log(StarLevel.INFO, null, message, null);
    }

    public void info(final String message, final Throwable t) {
        log(StarLevel.INFO, null, message, t);
    }

    public void info(final String method, final String message, final Throwable t) {
        log(StarLevel.INFO, method, message, t);
    }

    public void trace(final String method, final String message) {
        log(StarLevel.TRACE, method, message, null);
    }

    public void trace(final String message) {
        log(StarLevel.TRACE, null, message, null);
    }

    public void trace(final String message, final Throwable t) {
        log(StarLevel.TRACE, null, message, t);
    }

    public void trace(final String method, final String message, final Throwable t) {
        log(StarLevel.TRACE, method, message, t);
    }

    public void warn(final String method, final String message) {
        log(StarLevel.WARN, method, message, null);
    }

    public void warn(final String message) {
        log(StarLevel.WARN, null, message, null);
    }

    public void warn(final String method, final String message, final Throwable t) {
        log(StarLevel.WARN, method, message, t);
    }

    public void warn(final String message, final Throwable t) {
        log(StarLevel.WARN, null, message, t);
    }

    public void error(final String method, final String message) {
        log(StarLevel.ERROR, method, message, null);
    }

    public void error(final String message) {
        log(StarLevel.ERROR, null, message, null);
    }

    public void error(final String method, final String message, final Throwable t) {
        log(StarLevel.ERROR, method, message, t);
    }

    public void error(final String message, final Throwable t) {
        log(StarLevel.ERROR, null, message, t);
    }

    public void fatal(final String method, final String message, final Throwable t) {
        log(StarLevel.ERROR, method, message, t);
    }

    public void fatal(final String method, final String message) {
        log(StarLevel.ERROR, method, message, null);
    }

    public void fatal(final String message) {
        log(StarLevel.ERROR, null, message, null);
    }

    public void fatal(final String message, final Throwable t) {
        log(StarLevel.ERROR, null, message, t);
    }

    protected void sendToLogger(StarLevel level, String message, Throwable t) {
        message = escapeLineBreaks(message);
        switch (level) {
            case ERROR:
                if (t != null) {
                    log.error(message, t);
                } else {
                    log.error(message);
                }
                break;
            case WARN:
                if (t != null) {
                    log.warn(message, t);
                } else {
                    log.warn(message);
                }
                break;
            case INFO:
                if (t != null) {
                    log.info(message, t);
                } else {
                    log.info(message);
                }
                break;
            case DEBUG:
                if (t != null) {
                    log.debug(message, t);
                } else {
                    log.debug(message);
                }
                break;
            case TRACE:
                if (t != null) {
                    log.trace(message, t);
                } else {
                    log.trace(message);
                }
                break;
            case OFF:
                // Do nothing
                break;
            case ALL:
                if (t != null) {
                    log.trace(message, t);
                } else {
                    log.trace(message);
                }
                break;
        }
    }

    private static String escapeLineBreaks(String message) {
        return message == null ? null : message.replace("\r", "\\r").replace("\n", "\\n");
    }

    protected String getMessage(final String method, final String message, final Throwable t) {
        String base;
        if (message != null && !message.trim().isEmpty()) {
            base = message.trim();
        } else if (t != null && t.getMessage() != null && !t.getMessage().trim().isEmpty()) {
            base = t.getMessage().trim();
        } else if (t != null) {
            base = t.getClass().getName();
        } else {
            base = "<no message>";
        }
        if (method != null) {
            return prefix(method) + base;
        }
        return base;
    }

    protected abstract void log(StarLevel level, String method, String message, Throwable t);

    /**
     * Builds the prefix that appears at the beginning of each message.
     */
    protected static String prefix(String method) {
        return method + methodSeparator;
    }
}
