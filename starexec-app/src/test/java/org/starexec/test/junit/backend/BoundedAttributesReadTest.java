package org.starexec.test.junit.backend;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.starexec.backend.KubernetesNativeBackend;
import org.starexec.backend.LocalJobMonitor;
import org.starexec.backend.SafeArtifactFiles;
import org.starexec.constants.R;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies that both LocalJobMonitor and KubernetesNativeBackend read solver-writable
 * attributes.txt through SafeArtifactFiles with NOFOLLOW_LINKS and an explicit byte cap.
 */
public class BoundedAttributesReadTest {

	@TempDir
	Path tempDir;

	private Properties invokeLocalParseAttributes(Path outputDir) throws Exception {
		LocalJobMonitor monitor = new LocalJobMonitor();
		Method m = LocalJobMonitor.class.getDeclaredMethod("parseAttributes", Path.class);
		m.setAccessible(true);
		return (Properties) m.invoke(monitor, outputDir);
	}

	private Properties invokeK8sReadLegacyAttributes(Path outputDir, int pairId) throws Exception {
		KubernetesNativeBackend backend = new KubernetesNativeBackend();
		Class<?> callbackClass = null;
		for (Class<?> inner : KubernetesNativeBackend.class.getDeclaredClasses()) {
			if ("KubernetesJobCompletionCallback".equals(inner.getSimpleName())) {
				callbackClass = inner;
				break;
			}
		}
		if (callbackClass == null) {
			throw new IllegalStateException("KubernetesJobCompletionCallback inner class not found");
		}
		Constructor<?> ctor = callbackClass.getDeclaredConstructor(KubernetesNativeBackend.class);
		ctor.setAccessible(true);
		Object callback = ctor.newInstance(backend);
		Method m = callbackClass.getDeclaredMethod("readLegacyAttributes", Path.class, int.class);
		m.setAccessible(true);
		return (Properties) m.invoke(callback, outputDir, pairId);
	}

	@Test
	public void parsesValidAttributesAndNormalizesEmptyResultInBothBackends() throws Exception {
		Path out = Files.createDirectory(tempDir.resolve("valid"));
		Files.writeString(out.resolve("attributes.txt"),
				"starexec-result=\nfoo=bar\n  spaced_key = spaced_val  \n\nnoequals\n",
				StandardCharsets.UTF_8);

		Properties local = invokeLocalParseAttributes(out);
		assertEquals(R.STAREXEC_UNKNOWN, local.getProperty(R.STAREXEC_RESULT));
		assertEquals("bar", local.getProperty("foo"));
		assertEquals("spaced_val", local.getProperty("spaced_key"));
		assertEquals(3, local.size());

		Properties k8s = invokeK8sReadLegacyAttributes(out, 101);
		assertEquals(R.STAREXEC_UNKNOWN, k8s.getProperty(R.STAREXEC_RESULT));
		assertEquals("bar", k8s.getProperty("foo"));
		assertEquals("spaced_val", k8s.getProperty("spaced_key"));
		assertEquals(3, k8s.size());
	}

	@Test
	@Timeout(5)
	public void refusesDevZeroSymlinkWithoutHangingOrOom() throws Exception {
		Path out = Files.createDirectory(tempDir.resolve("devzero"));
		Files.createSymbolicLink(out.resolve("attributes.txt"), Path.of("/dev/zero"));

		assertTrue(invokeLocalParseAttributes(out).isEmpty(),
				"LocalJobMonitor must refuse /dev/zero symlink attributes.txt");
		assertTrue(invokeK8sReadLegacyAttributes(out, 102).isEmpty(),
				"KubernetesNativeBackend must refuse /dev/zero symlink attributes.txt");
	}

	@Test
	public void refusesSymlinkToExternalRegularFile() throws Exception {
		Path secret = tempDir.resolve("external-secret.txt");
		Files.writeString(secret, "starexec-result=LEAKED\n", StandardCharsets.UTF_8);
		Path out = Files.createDirectory(tempDir.resolve("extlink"));
		Files.createSymbolicLink(out.resolve("attributes.txt"), secret);

		assertTrue(invokeLocalParseAttributes(out).isEmpty(),
				"LocalJobMonitor must refuse symlink to external file");
		assertTrue(invokeK8sReadLegacyAttributes(out, 103).isEmpty(),
				"KubernetesNativeBackend must refuse symlink to external file");
	}

	@Test
	public void refusesOversizedAttributesFile() throws Exception {
		Path out = Files.createDirectory(tempDir.resolve("oversized"));
		String line = "k=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n";
		StringBuilder sb = new StringBuilder((int) SafeArtifactFiles.MAX_ATTRIBUTES_BYTES + 8192);
		while (sb.length() <= SafeArtifactFiles.MAX_ATTRIBUTES_BYTES + 4096) {
			sb.append(line);
		}
		Files.writeString(out.resolve("attributes.txt"), sb.toString(), StandardCharsets.UTF_8);

		assertTrue(invokeLocalParseAttributes(out).isEmpty(),
				"LocalJobMonitor must refuse oversized attributes.txt");
		assertTrue(invokeK8sReadLegacyAttributes(out, 104).isEmpty(),
				"KubernetesNativeBackend must refuse oversized attributes.txt");
	}
}
