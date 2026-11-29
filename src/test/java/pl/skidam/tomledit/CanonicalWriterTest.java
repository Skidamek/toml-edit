package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Random;

import org.junit.jupiter.api.Test;

class CanonicalWriterTest {

	@Test
	void automodpackServerShapeIsCleanAndRoundTrips() {
		TomlValue.Table mainGroup = TomlValue.table()
				.put("description", TomlValue.str("Core modpack files"))
				.put("selection", TomlValue.str("REQUIRED"))
				.put("from-server", TomlValue.array(
						TomlValue.str("mods/*.jar"),
						TomlValue.str("kubejs/**"),
						TomlValue.str("C:\\Users\\admin\\mods")))
				.put("exclude", TomlValue.array(
						TomlValue.str("**/.*"),
						TomlValue.str("**/*.{tmp,disabled,bak}")));

		TomlValue.Table modpack = TomlValue.table()
				.put("name", TomlValue.str("My Pack"))
				.put("General", TomlValue.table().put("main", mainGroup));

		TomlValue.Table root = TomlValue.table()
				.put("modpack-host", TomlValue.bool(true))
				.put("modpack", modpack)
				.put("bind-port", TomlValue.integer(-1));

		Comments comments = Comments.builder()
				.banner("AutoModpack configuration")
				.put(ConfigPath.of("bind-port"), "Server bind port")
				.put(ConfigPath.of("modpack", "General", "main", "from-server"), "extra paths from the server root")
				.build();

		byte[] bytes = TomlEdit.canonical(root, comments);
		String text = new String(bytes, StandardCharsets.UTF_8);

		// Root keys emitted before [modpack], even though modpack was inserted earlier
		assertTrue(text.indexOf("bind-port = -1") < text.indexOf("[modpack]"), text);
		// Intermediate empty [modpack.General] skipped
		assertFalse(text.contains("[modpack.General]\n"), text);
		assertTrue(text.contains("[modpack.General.main]\n"), text);
		// Nested comment emitted above nested key
		assertTrue(text.contains("# extra paths from the server root\nfrom-server = "), text);
		// Windows path uses literal single quotes
		assertTrue(text.contains("'C:\\Users\\admin\\mods'"), text);

		ParseResult parsed = TomlEdit.parse(bytes);
		assertTrue(parsed.isOk(), () -> parsed.error().toString());
		assertEquals(root, parsed.document().tree());

		// Stability: canonical(parse(canonical(t))) == canonical(t)
		byte[] again = TomlEdit.canonical(parsed.document().tree(), comments);
		assertArrayEquals(bytes, again);
	}

	@Test
	void temporalsEmitExplicitSecondsForToml100Compatibility() {
		TomlValue.Table root = TomlValue.table()
				.put("t", TomlValue.localTime(LocalTime.of(14, 15)))
				.put("dt", TomlValue.localDateTime(LocalDateTime.of(2025, 12, 18, 14, 15)))
				.put("odt", TomlValue.offsetDateTime(OffsetDateTime.of(2025, 12, 18, 14, 15, 0, 0, ZoneOffset.UTC)))
				.put("d", TomlValue.localDate(LocalDate.of(2025, 12, 18)));

		String text = new String(TomlEdit.canonical(root), StandardCharsets.UTF_8);
		assertTrue(text.contains("t = 14:15:00\n"), text);
		assertTrue(text.contains("dt = 2025-12-18T14:15:00\n"), text);
		assertTrue(text.contains("odt = 2025-12-18T14:15:00Z\n"), text);
		assertTrue(text.contains("d = 2025-12-18\n"), text);
		assertEquals(root, TomlEdit.parse(text.getBytes(StandardCharsets.UTF_8)).document().tree());
	}

	@Test
	void rejectsCyclicTablesArraysSurrogatesAndUnrepresentableTemporals() {
		TomlValue.Table self = TomlValue.table();
		self.put("loop", self);
		assertThrows(TomlEditException.class, () -> TomlEdit.canonical(self));

		TomlValue.Array arr = TomlValue.array();
		arr.add(arr);
		TomlValue.Table root = TomlValue.table().put("a", arr);
		assertThrows(TomlEditException.class, () -> TomlEdit.canonical(root));

		TomlValue.Table badSurrogate = TomlValue.table().put("s", TomlValue.str("a\uD800b"));
		assertThrows(TomlEditException.class, () -> TomlEdit.canonical(badSurrogate));
		assertThrows(TomlEditException.class, () -> TomlEdit.canonicalString(badSurrogate));

		TomlValue.Table ok = TomlValue.table().put("k", TomlValue.integer(1));
		assertEquals("k = 1\n", TomlEdit.canonicalString(ok));
		assertEquals("# doc\nk = 1\n", TomlEdit.canonicalString(ok, Comments.builder().put(ConfigPath.of("k"), "doc").build()));

		assertThrows(TomlEditException.class, () -> TomlValue.localDate(LocalDate.of(12345, 1, 1)));
		assertThrows(TomlEditException.class, () -> TomlValue.localDate(LocalDate.of(12345, 1, 1), "12345-01-01"));

		OffsetDateTime badOdt = OffsetDateTime.of(2025, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHoursMinutesSeconds(5, 30, 30));
		assertThrows(TomlEditException.class, () -> TomlValue.offsetDateTime(badOdt));
		assertThrows(TomlEditException.class, () -> TomlValue.offsetDateTime(badOdt, "raw"));
	}

	@Test
	void sectionCommentOnAnImplicitTableRidesAboveTheFirstNestedHeader() {
		TomlValue.Table root = TomlValue.table()
				.put("modpack", TomlValue.table().put("name", TomlValue.str("Pack")))
				.put("groups", TomlValue.table().put("main", TomlValue.table().put("selection", TomlValue.str("REQUIRED"))));
		Comments comments = Comments.builder()
				.put(ConfigPath.of("groups"), "Each group maps 1:1 to host-modpack/<id>/.")
				.build();

		byte[] bytes = TomlEdit.canonical(root, comments);
		String text = new String(bytes, StandardCharsets.UTF_8);

		assertFalse(text.contains("[groups]\n"), "a comment alone must not force an empty header:\n" + text);
		assertTrue(text.contains("# Each group maps 1:1 to host-modpack/<id>/.\n[groups.main]\n"), text);

		ParseResult parsed = TomlEdit.parse(bytes);
		assertTrue(parsed.isOk(), () -> parsed.error().toString());
		assertEquals(root, parsed.document().tree());
		assertArrayEquals(bytes, TomlEdit.canonical(parsed.document().tree(), comments));
	}

	@Test
	void commentsOnNestedImplicitTablesStayInOrderAboveTheFirstRealHeader() {
		TomlValue.Table root = TomlValue.table()
				.put("a", TomlValue.table()
						.put("b", TomlValue.table()
								.put("items", TomlValue.array(TomlValue.table().put("x", TomlValue.integer(1))))));
		Comments comments = Comments.builder()
				.put(ConfigPath.of("a"), "a doc")
				.put(ConfigPath.of("a", "b"), "b doc")
				.build();

		String text = new String(TomlEdit.canonical(root, comments), StandardCharsets.UTF_8);

		assertEquals("# a doc\n# b doc\n[[a.b.items]]\nx = 1\n", text);
	}

	@Test
	void preservesSectionDeclarationOrderAcrossTablesAndArraysOfTables() {
		TomlValue.Table root = TomlValue.table()
				.put("first", TomlValue.table().put("a", TomlValue.integer(1)))
				.put("items", TomlValue.array(TomlValue.table().put("x", TomlValue.integer(2))))
				.put("last", TomlValue.table().put("b", TomlValue.integer(3)));
		String text = new String(TomlEdit.canonical(root), StandardCharsets.UTF_8);
		int iFirst = text.indexOf("[first]");
		int iItems = text.indexOf("[[items]]");
		int iLast = text.indexOf("[last]");
		assertTrue(iFirst >= 0 && iFirst < iItems && iItems < iLast, text);
	}

	@Test
	void ignoresInvalidSourceLiteralMetadataWhenWritingCanonical() {
		TomlValue.Table root = TomlValue.table()
				.put("x", TomlValue.floating(1.5, "not_valid_toml"))
				.put("n", TomlValue.integer(42, "bad_literal"));
		byte[] bytes = TomlEdit.canonical(root);
		ParseResult parsed = TomlEdit.parse(bytes);
		assertTrue(parsed.isOk(), () -> parsed.error().toString());
		assertEquals(root, parsed.document().tree());
	}

	@Test
	void randomTreesRoundTripAndStabilize() {
		Random rng = new Random(0x5EED_110L);
		for (int i = 0; i < 200; i++) {
			int iter = i;
			TomlValue.Table tree = randomTable(rng, 0);
			byte[] once = TomlEdit.canonical(tree);
			ParseResult parsed = TomlEdit.parse(once);
			assertTrue(parsed.isOk(), () -> "seed iter " + iter + " failed: " + parsed.error() + "\n" + new String(once, StandardCharsets.UTF_8));
			assertEquals(tree, parsed.document().tree(), () -> "seed iter " + iter + " tree mismatch:\n" + new String(once, StandardCharsets.UTF_8));
			byte[] twice = TomlEdit.canonical(parsed.document().tree());
			assertArrayEquals(once, twice, () -> "seed iter " + iter + " not stable");
		}
	}

	private static TomlValue.Table randomTable(Random rng, int depth) {
		TomlValue.Table t = TomlValue.table();
		int count = rng.nextInt(5);
		for (int i = 0; i < count; i++) {
			String key = randomKey(rng);
			t.put(key, randomValue(rng, depth));
		}
		return t;
	}

	private static String randomKey(Random rng) {
		String[] pool = {"a", "b-1", "k_2", "with space", "with.dot", "", "123", "quote\"k", "uni-\u00e9"};
		return pool[rng.nextInt(pool.length)] + rng.nextInt(4);
	}

	private static TomlValue randomValue(Random rng, int depth) {
		int choice = rng.nextInt(depth >= 2 ? 8 : 10);
		return switch (choice) {
			case 0 -> TomlValue.str(randomString(rng));
			case 1 -> TomlValue.integer(rng.nextLong());
			case 2 -> {
				int f = rng.nextInt(5);
				yield switch (f) {
					case 0 -> TomlValue.floating(Double.NaN);
					case 1 -> TomlValue.floating(Double.POSITIVE_INFINITY);
					case 2 -> TomlValue.floating(Double.NEGATIVE_INFINITY);
					case 3 -> TomlValue.floating(-0.0);
					default -> TomlValue.floating((rng.nextDouble() - 0.5) * 1e6);
				};
			}
			case 3 -> TomlValue.bool(rng.nextBoolean());
			case 4 -> TomlValue.localDate(LocalDate.of(2020 + rng.nextInt(10), 1 + rng.nextInt(12), 1 + rng.nextInt(28)));
			case 5 -> TomlValue.localTime(LocalTime.of(rng.nextInt(24), rng.nextInt(60), rng.nextInt(60), rng.nextBoolean() ? 0 : rng.nextInt(1_000_000_000)));
			case 6 -> TomlValue.localDateTime(LocalDateTime.of(2025, 1 + rng.nextInt(12), 1 + rng.nextInt(28), rng.nextInt(24), rng.nextInt(60)));
			case 7 -> TomlValue.offsetDateTime(OffsetDateTime.of(2025, 6, 15, rng.nextInt(24), rng.nextInt(60), 0, 0, ZoneOffset.ofHours(rng.nextInt(11) - 5)));
			case 8 -> {
				TomlValue.Array arr = TomlValue.array();
				int n = rng.nextInt(4);
				boolean allTables = rng.nextBoolean();
				for (int i = 0; i < n; i++) {
					arr.add(allTables ? randomTable(rng, depth + 1) : randomValue(rng, depth + 1));
				}
				yield arr;
			}
			default -> randomTable(rng, depth + 1);
		};
	}

	private static String randomString(Random rng) {
		String[] pool = {
				"", "hello", "mods/*.jar", "**/*.{tmp,disabled,bak}",
				"C:\\Users\\test\\file", "line1\nline2", "has 'single' and \"double\"",
				"tab\there", "ctrl\u0007bell", "emoji \uD83D\uDE80"
		};
		return pool[rng.nextInt(pool.length)];
	}
}
