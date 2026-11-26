package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * Runs the official BurntSushi toml-test v1.1.0 compliance suite against {@link TomlEdit#parse(byte[])}.
 *
 * <p>For every valid test case, verifies both exact semantic equivalence against the reference JSON
 * and byte-exact CST tiling ({@code Cst.render(doc.cst())} equals the input bytes).
 */
class TomlTestSuiteTest {
	private static final Path SUITE_DIR = Path.of("src/test/resources/toml-test");

	@TestFactory
	List<DynamicTest> officialToml110Suite() throws IOException {
		List<String> lines = Files.readAllLines(SUITE_DIR.resolve("files-toml-1.1.0"), StandardCharsets.UTF_8);
		List<DynamicTest> tests = new ArrayList<>();
		for (String rel : lines) {
			if (!rel.endsWith(".toml")) continue;
			Path tomlFile = SUITE_DIR.resolve(rel);
			if (rel.startsWith("valid/")) {
				Path jsonFile = SUITE_DIR.resolve(rel.substring(0, rel.length() - 5) + ".json");
				tests.add(DynamicTest.dynamicTest(rel, () -> runValid(rel, tomlFile, jsonFile)));
			} else if (rel.startsWith("invalid/")) {
				tests.add(DynamicTest.dynamicTest(rel, () -> runInvalid(rel, tomlFile)));
			}
		}
		assertFalse(tests.isEmpty(), "toml-test manifest was empty");
		return tests;
	}

	private static void runValid(String name, Path tomlFile, Path jsonFile) throws IOException {
		byte[] bytes = Files.readAllBytes(tomlFile);
		ParseResult result = TomlEdit.parse(bytes);
		assertTrue(result.isOk(), () -> name + " failed to parse: " + result.error());
		Document doc = result.document();
		assertArrayEquals(bytes, Cst.render(doc.cst()), () -> name + " failed byte-exact CST tiling");

		JsonObject expected = JsonParser.parseString(Files.readString(jsonFile, StandardCharsets.UTF_8)).getAsJsonObject();
		assertTableMatches(name, expected, doc.tree());
	}

	private static void runInvalid(String name, Path tomlFile) throws IOException {
		byte[] bytes = Files.readAllBytes(tomlFile);
		ParseResult result = TomlEdit.parse(bytes);
		assertFalse(result.isOk(), () -> name + " unexpectedly parsed as valid: " + result.document().tree());
		ParseError err = result.error();
		assertTrue(err.line() >= 1, () -> name + " bad line: " + err);
		assertTrue(err.column() >= 1, () -> name + " bad column: " + err);
		assertTrue(err.byteOffset() >= 0 && err.byteOffset() <= bytes.length, () -> name + " bad offset: " + err);
	}

	private static void assertTableMatches(String path, JsonObject expected, TomlValue.Table actual) {
		assertEquals(expected.keySet(), actual.members().keySet(), () -> path + ": key set mismatch");
		for (Map.Entry<String, JsonElement> entry : expected.entrySet()) {
			String key = entry.getKey();
			assertValueMatches(path + "." + key, entry.getValue(), actual.get(key));
		}
	}

	private static void assertValueMatches(String path, JsonElement expected, TomlValue actual) {
		if (expected.isJsonArray()) {
			assertTrue(actual instanceof TomlValue.Array, () -> path + ": expected array, got " + actual);
			JsonArray expArr = expected.getAsJsonArray();
			TomlValue.Array actArr = (TomlValue.Array) actual;
			assertEquals(expArr.size(), actArr.size(), () -> path + ": array length mismatch");
			for (int i = 0; i < expArr.size(); i++) {
				assertValueMatches(path + "[" + i + "]", expArr.get(i), actArr.get(i));
			}
			return;
		}
		JsonObject obj = expected.getAsJsonObject();
		if (obj.size() == 2 && obj.has("type") && obj.has("value") && obj.get("type").isJsonPrimitive() && obj.get("value").isJsonPrimitive()) {
			String type = obj.get("type").getAsString();
			String val = obj.get("value").getAsString();
			switch (type) {
				case "string" -> {
					assertTrue(actual instanceof TomlValue.Str, () -> path + ": expected string, got " + actual);
					assertEquals(val, ((TomlValue.Str) actual).value(), path);
				}
				case "integer" -> {
					assertTrue(actual instanceof TomlValue.Int, () -> path + ": expected integer, got " + actual);
					assertEquals(Long.parseLong(val), ((TomlValue.Int) actual).value(), path);
				}
				case "float" -> {
					assertTrue(actual instanceof TomlValue.Float, () -> path + ": expected float, got " + actual);
					double actD = ((TomlValue.Float) actual).value();
					if (val.equals("nan")) {
						assertTrue(Double.isNaN(actD), () -> path + ": expected NaN, got " + actD);
					} else if (val.equals("inf") || val.equals("+inf")) {
						assertEquals(Double.POSITIVE_INFINITY, actD, path);
					} else if (val.equals("-inf")) {
						assertEquals(Double.NEGATIVE_INFINITY, actD, path);
					} else {
						double expD = Double.parseDouble(val);
						assertEquals(Double.doubleToLongBits(expD), Double.doubleToLongBits(actD),
								() -> path + ": expected " + expD + " (" + val + "), got " + actD);
					}
				}
				case "bool" -> {
					assertTrue(actual instanceof TomlValue.Bool, () -> path + ": expected bool, got " + actual);
					assertEquals(Boolean.parseBoolean(val), ((TomlValue.Bool) actual).value(), path);
				}
				case "datetime" -> {
					assertTrue(actual instanceof TomlValue.OffsetDateTimeVal, () -> path + ": expected datetime, got " + actual);
					OffsetDateTime expDt = OffsetDateTime.parse(val.replace(' ', 'T'));
					OffsetDateTime actDt = ((TomlValue.OffsetDateTimeVal) actual).value();
					assertEquals(expDt.toInstant(), actDt.toInstant(), path);
					assertEquals(expDt.getOffset(), actDt.getOffset(), path);
				}
				case "datetime-local" -> {
					assertTrue(actual instanceof TomlValue.LocalDateTimeVal, () -> path + ": expected datetime-local, got " + actual);
					assertEquals(LocalDateTime.parse(val.replace(' ', 'T')), ((TomlValue.LocalDateTimeVal) actual).value(), path);
				}
				case "date-local" -> {
					assertTrue(actual instanceof TomlValue.LocalDateVal, () -> path + ": expected date-local, got " + actual);
					assertEquals(LocalDate.parse(val), ((TomlValue.LocalDateVal) actual).value(), path);
				}
				case "time-local" -> {
					assertTrue(actual instanceof TomlValue.LocalTimeVal, () -> path + ": expected time-local, got " + actual);
					assertEquals(LocalTime.parse(val), ((TomlValue.LocalTimeVal) actual).value(), path);
				}
				default -> throw new AssertionError("unknown toml-test type: " + type);
			}
			return;
		}
		assertTrue(actual instanceof TomlValue.Table, () -> path + ": expected table, got " + actual);
		assertTableMatches(path, obj, (TomlValue.Table) actual);
	}
}
