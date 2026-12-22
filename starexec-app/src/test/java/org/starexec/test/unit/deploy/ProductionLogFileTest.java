package org.starexec.test.unit.deploy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.starexec.test.TemporaryFolders.newFolder;

import java.io.File;
import java.io.InputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.util.LogbackMDCAdapter;
import ch.qos.logback.core.Appender;
import ch.qos.logback.core.rolling.RollingFileAppender;
import ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy;

/**
 * Guards where the production {@code logback.xml} writes the application log file.
 *
 * <p>The file was configured at build time as {@code /usr/local/tomcat/logs/starexec.log}, a
 * path that does not exist in the image: Tomcat lives in {@code /opt/tomcat}. Every start logged
 * a {@code FileNotFoundException} and the file was never written, while the image creates
 * {@code /var/log/starexec} for it and the observability and security guides send operators
 * there. The location is now resolved at runtime from {@code STAREXEC_LOG_DIR}.
 *
 * <p>These tests load the copy Maven filters onto the classpath, not {@code logback-test.xml},
 * each into a private {@link LoggerContext} so the suite's own logging is untouched.
 */
public class ProductionLogFileTest {

    @TempDir
    public File tmp;

    private static URL productionConfig() {
        URL config = ProductionLogFileTest.class.getResource("/logback.xml");
        assertNotNull(config, "the production logback.xml must be on the test classpath");
        return config;
    }

    private static LoggerContext configure(String logDir) throws Exception {
        return configure(logDir, Map.of());
    }

    private static LoggerContext configure(String logDir, Map<String, String> properties) throws Exception {
        LoggerContext context = new LoggerContext();
        context.setMDCAdapter(new LogbackMDCAdapter());
        if (logDir != null) {
            context.putProperty("STAREXEC_LOG_DIR", logDir);
        }
        properties.forEach(context::putProperty);
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(productionConfig());
        return context;
    }

    private static RollingFileAppender<?> fileAppender(LoggerContext context) {
        Appender<?> appender = context.getLogger(Logger.ROOT_LOGGER_NAME).getAppender("STAREXEC");
        assertTrue(appender instanceof RollingFileAppender,
                "STAREXEC must be a rolling file appender: " + appender);
        return (RollingFileAppender<?>) appender;
    }

    @Test
    public void theFileIsWrittenUnderStarexecLogDir() throws Exception {
        File dir = newFolder(tmp, "logs");
        File expected = new File(dir, "starexec.log");
        LoggerContext context = configure(dir.getAbsolutePath());
        try {
            assertEquals(expected.getAbsolutePath(), fileAppender(context).getFile());
            context.getLogger("org.starexec.test").info("written by ProductionLogFileTest");
            assertTrue(expected.isFile(), "the appender must have created its file");
        } finally {
            context.stop();
        }
    }

    @Test
    public void withoutTheVariableItUsesTheDirectoryTheImageCreates() throws Exception {
        assumeTrue(System.getenv("STAREXEC_LOG_DIR") == null,
                "STAREXEC_LOG_DIR is set in this environment and would take precedence");
        LoggerContext context = configure(null);
        try {
            assertEquals("/var/log/starexec/starexec.log", context.getProperty("STAREXEC_LOG_FILE"));
        } finally {
            context.stop();
        }
    }

    /**
     * The file sits in the container's writable layer and {@code org.starexec} logs at DEBUG,
     * so rotation by age alone has no ceiling on disk use.
     */
    @Test
    public void rotationIsBoundedBySizeAsWellAsAge() throws Exception {
        LoggerContext context = configure(newFolder(tmp, "bounded").getAbsolutePath());
        try {
            Object policy = fileAppender(context).getRollingPolicy();
            assertTrue(policy instanceof SizeAndTimeBasedRollingPolicy,
                    "rotation must cap size, not only age: " + policy);
        } finally {
            context.stop();
        }
        String text;
        try (InputStream in = productionConfig().openStream()) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(text.contains("<totalSizeCap>"), "logback.xml must cap the total size of the archive");
        assertTrue(text.contains("<maxFileSize>"), "logback.xml must cap the size of each file");
        assertTrue(text.contains("<fileNamePattern>${STAREXEC_LOG_FILE}.%d.%i.gz</fileNamePattern>"),
                "rolled application log files must be gzip-compressed");
    }

    @Test
    public void patternHasSingleDefinitionAndEmitsNoBlankLinesBetweenEvents() throws Exception {
        String text;
        try (InputStream in = productionConfig().openStream()) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        int first = text.indexOf("name=\"APP_PATTERN\"");
        assertTrue(first >= 0, "logback.xml must define APP_PATTERN");
        assertEquals(-1, text.indexOf("name=\"APP_PATTERN\"", first + 1),
                "APP_PATTERN must be defined once without duplicate overrides");
        assertFalse(text.contains("%n%rEx%n"), "APP_PATTERN must not emit trailing blank lines");

        File dir = newFolder(tmp, "lines");
        LoggerContext context = configure(dir.getAbsolutePath());
        try {
            Logger logger = context.getLogger("org.starexec.test.lines");
            logger.info("first event");
            logger.info("second event");
        } finally {
            context.stop();
        }
        List<String> lines = Files.readAllLines(new File(dir, "starexec.log").toPath(), StandardCharsets.UTF_8);
        assertEquals(2, lines.size(), "two log events must produce exactly two lines without blank separators: " + lines);
    }

    @Test
    public void defaultLevelIsInfoAndSupportsRuntimeOverrideWithoutPipelineDebugFlood() throws Exception {
        assumeTrue(System.getenv("LOG_LEVEL") == null,
                "LOG_LEVEL is set in this environment and would override the default");
        assumeTrue(System.getenv("STAREXEC_PIPELINE_LOG_LEVEL") == null,
                "STAREXEC_PIPELINE_LOG_LEVEL is set in this environment");

        LoggerContext defaultCtx = configure(newFolder(tmp, "default-level").getAbsolutePath());
        try {
            assertEquals(Level.INFO, defaultCtx.getLogger("org.starexec").getEffectiveLevel());
            assertEquals(Level.INFO, defaultCtx.getLogger("org.starexec.data.to.pipelines.JoblineStage").getEffectiveLevel());
        } finally {
            defaultCtx.stop();
        }

        LoggerContext debugCtx = configure(
                newFolder(tmp, "debug-level").getAbsolutePath(),
                Map.of("LOG_LEVEL", "DEBUG"));
        try {
            assertEquals(Level.DEBUG, debugCtx.getLogger("org.starexec").getEffectiveLevel());
            assertEquals(Level.INFO, debugCtx.getLogger("org.starexec.data.to.pipelines.JoblineStage").getEffectiveLevel());
        } finally {
            debugCtx.stop();
        }

        LoggerContext pipelineDebugCtx = configure(
                newFolder(tmp, "pipeline-debug-level").getAbsolutePath(),
                Map.of("LOG_LEVEL", "DEBUG", "STAREXEC_PIPELINE_LOG_LEVEL", "DEBUG"));
        try {
            assertEquals(Level.DEBUG, pipelineDebugCtx.getLogger("org.starexec.data.to.pipelines.JoblineStage").getEffectiveLevel());
        } finally {
            pipelineDebugCtx.stop();
        }
    }
}
