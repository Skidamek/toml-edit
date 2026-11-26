package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Compiles and executes both the TOML and Java fenced examples directly from {@code README.md}
 * so documentation can never drift from the shipped API.
 */
class ReadmeExamplesTest {
	private static final Pattern TOML_FENCE = Pattern.compile("```toml\\R(.*?)```", Pattern.DOTALL);
	private static final Pattern JAVA_FENCE = Pattern.compile("```java\\R(.*?)```", Pattern.DOTALL);

	@TempDir
	Path tempDir;

	@Test
	void readmeTomlAndJavaExamplesCompileAndExecute() throws Exception {
		String readme = Files.readString(Path.of("README.md"), StandardCharsets.UTF_8);

		List<String> tomlBlocks = extractBlocks(readme, TOML_FENCE);
		assertFalse(tomlBlocks.isEmpty(), "README.md must contain at least one ```toml block");
		for (String block : tomlBlocks) {
			byte[] bytes = block.getBytes(StandardCharsets.UTF_8);
			ParseResult res = TomlEdit.parse(bytes);
			assertTrue(res.isOk(), () -> "README TOML block failed to parse: " + res.error() + "\n" + block);
			assertArrayEquals(bytes, res.document().text());
		}

		List<String> javaBlocks = extractBlocks(readme, JAVA_FENCE);
		assertFalse(javaBlocks.isEmpty(), "README.md must contain at least one ```java block");

		// Compile and execute the exact Java snippet from README.md against the TOML example
		String snippet = javaBlocks.get(0);
		String source = """
				import pl.skidam.tomledit.*;
				public final class ReadmeRunner {
				    public static byte[] run(byte[] bytes) {
				""" + snippet + """
				        return updated;
				    }
				}
				""";
		Path javaFile = tempDir.resolve("ReadmeRunner.java");
		Files.writeString(javaFile, source, StandardCharsets.UTF_8);

		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		assertNotNull(compiler, "JDK compiler required to verify README Java example");
		String classpath = System.getProperty("java.class.path");
		int rc = compiler.run(null, null, null, "-cp", classpath, "-d", tempDir.toString(), javaFile.toString());
		assertEquals(0, rc, "README Java example failed to compile");

		try (URLClassLoader loader = new URLClassLoader(new URL[] {tempDir.toUri().toURL()}, getClass().getClassLoader())) {
			Class<?> runner = loader.loadClass("ReadmeRunner");
			Method run = runner.getMethod("run", byte[].class);
			byte[] input = tomlBlocks.get(0).getBytes(StandardCharsets.UTF_8);
			byte[] updated = (byte[]) run.invoke(null, (Object) input);

			String out = new String(updated, StandardCharsets.UTF_8);
			assertTrue(out.contains("bind-port = 25566 # custom port"), out);
			assertTrue(out.contains("# require login-issued download secret\nvalidate = true"), out);
			assertTrue(out.contains("modern-flag = false # migrated below"), out);
			assertFalse(out.contains("legacy-flag"), out);
			assertTrue(out.contains("# core mods\n  'mods/*.jar',"), out);
			assertTrue(out.contains("\"emotes/*\""), out);

			TomlValue.Table tree = TomlEdit.parse(updated).document().tree();
			assertEquals(Optional.of(25566L), tree.getTable("network").orElseThrow().getLong("bind-port"));
			assertEquals(Optional.of(true), tree.getTable("secrets").orElseThrow().getBoolean("validate"));
			assertEquals(Optional.of(false), tree.getBoolean("modern-flag"));
		}
	}

	private static List<String> extractBlocks(String text, Pattern pattern) {
		Matcher m = pattern.matcher(text);
		List<String> out = new ArrayList<>();
		while (m.find()) out.add(m.group(1));
		return out;
	}
}
