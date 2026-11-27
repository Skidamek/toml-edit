package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class TableReaderAndSchemaTest {
	enum Mode {
		HOLEPUNCH,
		MY_MODE,
		HTTP
	}

	@Test
	void readsTypedValuesAndTracksUnknownKeysRecursively() {
		String src = """
				host = true
				unknown-root = 123

				[network]
				port = 25565
				mode = "my-mode"
				rate = 1.5
				extra-net = "ignored"

				[[groups]]
				name = "main"
				files = ['mods/*.jar', 'kubejs/**']
				stray = true

				[[groups]]
				name = "shaders"
				files = ['shaderpacks/**']
				""";

		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		TableReader root = TableReader.of(doc.tree());

		assertTrue(root.bool("host", false));

		TableReader net = root.table("network").orElseThrow();
		assertEquals(25565, net.intVal("port", -1, -1, 65535));
		assertEquals(Mode.MY_MODE, net.enumVal("mode", Mode.class, Mode.HOLEPUNCH));
		assertEquals(1.5, net.doubleVal("rate", 0.0, 0.0, 10.0));
		// Second lookup returns same child reader so consumed keys accumulate
		assertTrue(root.table("network").orElseThrow().has("port"));

		// Missing optional table returns empty reader without adding unknown keys
		TableReader missing = root.tableOrEmpty("absent");
		assertEquals(42, missing.intVal("x", 42));

		List<TableReader> groups = root.tableListOrEmpty("groups");
		assertEquals(2, groups.size());
		assertEquals("main", groups.get(0).requireString("name"));
		assertEquals(List.of("mods/*.jar", "kubejs/**"), groups.get(0).stringList("files", List.of()));
		assertEquals("shaders", groups.get(1).requireString("name"));
		assertEquals(Set.of("shaderpacks/**"), groups.get(1).stringSet("files", Set.of()));

		assertEquals(
				List.of(
						ConfigPath.of("unknown-root"),
						ConfigPath.of("network", "extra-net"),
						ConfigPath.of("groups", 0, "stray")),
				root.unknownKeys());
	}

	@Test
	void validatesTypesBoundsEnumsAndElementPaths() {
		String src = """
				big = 999999999999
				port = 70000
				nan-val = nan
				mode = "bogus"
				bad-list = ["ok", 42]
				not-a-table = "oops"
				""";

		TableReader r = TableReader.of(TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document().tree());

		TomlValidationException overflow = assertThrows(TomlValidationException.class, () -> r.intVal("big"));
		assertEquals(ConfigPath.of("big"), overflow.path());
		assertEquals(999999999999L, r.longVal("big", 0L));

		TomlValidationException portErr = assertThrows(TomlValidationException.class, () -> r.intVal("port", -1, -1, 65535));
		assertEquals(ConfigPath.of("port"), portErr.path());

		TomlValidationException nanErr = assertThrows(TomlValidationException.class, () -> r.doubleVal("nan-val", 0.0, 0.0, 1.0));
		assertEquals(ConfigPath.of("nan-val"), nanErr.path());

		TomlValidationException enumErr = assertThrows(TomlValidationException.class, () -> r.enumVal("mode", Mode.class));
		assertEquals(ConfigPath.of("mode"), enumErr.path());
		assertTrue(enumErr.getMessage().contains("HOLEPUNCH"));

		TomlValidationException elemErr = assertThrows(TomlValidationException.class, () -> r.stringList("bad-list"));
		assertEquals(ConfigPath.of("bad-list", 1), elemErr.path());

		TomlValidationException tblErr = assertThrows(TomlValidationException.class, () -> r.tableOrEmpty("not-a-table"));
		assertEquals(ConfigPath.of("not-a-table"), tblErr.path());

		TomlValidationException reqErr = assertThrows(TomlValidationException.class, () -> r.requireInt("missing"));
		assertEquals(ConfigPath.of("missing"), reqErr.path());
	}

	@Test
	void readsTemporalsAndLongLists() {
		String src = """
				odt = 2026-05-01T10:20:30Z
				ldt = 2026-05-01T10:20:30
				ld = 2026-05-01
				lt = 10:20:30
				nums = [1, 2, 3]
				""";

		TableReader r = TableReader.of(TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document().tree());
		assertEquals(OffsetDateTime.of(2026, 5, 1, 10, 20, 30, 0, ZoneOffset.UTC), r.offsetDateTime("odt").orElseThrow());
		assertEquals(LocalDateTime.of(2026, 5, 1, 10, 20, 30), r.localDateTime("ldt").orElseThrow());
		assertEquals(LocalDate.of(2026, 5, 1), r.localDate("ld").orElseThrow());
		assertEquals(LocalTime.of(10, 20, 30), r.localTime("lt").orElseThrow());
		assertEquals(List.of(1L, 2L, 3L), r.longList("nums").orElseThrow());
		assertTrue(r.unknownKeys().isEmpty());
	}

	@Test
	void schemaGeneratesCanonicalAndConvergesExistingDocumentsLosslessly() {
		TomlSchema schema = TomlSchema.builder()
				.banner("AutoModpack server configuration")
				.field(ConfigPath.of("modpack-host"), TomlValue.bool(true))
				.comment(ConfigPath.of("network"), "Network settings")
				.field(ConfigPath.of("network", "bind-port"), TomlValue.integer(-1), "port to bind; -1 uses default")
				.field(ConfigPath.of("network", "validate-secrets"), TomlValue.bool(true), "require login-issued secret")
				.build();

		// 1. Fresh canonical output contains banner, section comment, and field comments
		String fresh = new String(schema.canonical(), StandardCharsets.UTF_8);
		assertTrue(fresh.startsWith("# AutoModpack server configuration\n"));
		assertTrue(fresh.contains("# Network settings\n[network]\n"));
		assertTrue(fresh.contains("# port to bind; -1 uses default\nbind-port = -1\n"));

		// 2. Mutating defaultTree() does not corrupt schema
		TomlValue.Table copy = schema.defaultTree();
		copy.put("modpack-host", TomlValue.bool(false));
		assertEquals(TomlValue.bool(true), schema.defaultTree().get("modpack-host"));

		// 3. Existing hand-edited doc: user comment & value survive, missing field is materialized with its comment
		String existing = """
				# user header
				modpack-host = true

				[network]
				bind-port = 25566 # user port
				""";
		Document doc = TomlEdit.parse(existing.getBytes(StandardCharsets.UTF_8)).document();
		TomlValue.Table model = doc.tree();
		model.put("modpack-host", TomlValue.bool(false));

		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String updated = new String(doc.text(), StandardCharsets.UTF_8);

		assertTrue(updated.contains("# user header\nmodpack-host = false\n"));
		assertTrue(updated.contains("bind-port = 25566 # user port\n"));
		assertTrue(updated.contains("# require login-issued secret\nvalidate-secrets = true\n"));
	}

	@Test
	void scopedSubSchemaDocumentsAndEnsuresDynamicTables() {
		TomlSchema groupSchema = TomlSchema.builder()
				.field(ConfigPath.of("selection"), TomlValue.str("OPTIONAL"), "REQUIRED, RECOMMENDED, or OPTIONAL")
				.field(ConfigPath.of("from-server"), TomlValue.array(TomlValue.str("mods/*.jar")), "extra paths from server root")
				.build();

		String src = """
				[modpack.General.main]
				selection = "REQUIRED"
				""";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		ConfigPath mainPath = ConfigPath.of("modpack", "General", "main");
		groupSchema.ensureDefaults(doc, mainPath);

		String updated = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(updated.contains("selection = \"REQUIRED\""));
		assertTrue(updated.contains("# extra paths from server root\nfrom-server = "));
		assertEquals("extra paths from server root", doc.attachedComment(mainPath.appended("from-server")).orElseThrow());
		assertEquals(
				List.of("mods/*.jar"),
				TableReader.of(doc.tree()).table("modpack").orElseThrow()
						.table("General").orElseThrow()
						.table("main").orElseThrow()
						.stringList("from-server").orElseThrow());

		Comments.Builder cb = Comments.builder();
		groupSchema.addCommentsTo(cb, mainPath);
		Comments comments = cb.build();
		assertEquals("REQUIRED, RECOMMENDED, or OPTIONAL", comments.get(mainPath.appended("selection")).orElseThrow());
	}

	@Test
	void schemaRejectsRootOrIndexedPaths() {
		TomlSchema.Builder b = TomlSchema.builder();
		assertThrows(IllegalArgumentException.class, () -> b.field(ConfigPath.root(), TomlValue.bool(true)));
		assertThrows(IllegalArgumentException.class, () -> b.field(ConfigPath.of("groups", 0, "name"), TomlValue.str("x")));
		assertThrows(IllegalArgumentException.class, () -> b.comment(ConfigPath.of("groups", 0), "bad"));
	}

	@Test
	void schemaEnsureDefaultsAndApplyAreAtomicOnFailure() {
		TomlSchema schema = TomlSchema.builder()
				.field(ConfigPath.of("added-first"), TomlValue.bool(true), "should roll back")
				.field(ConfigPath.of("scalar", "child"), TomlValue.integer(1))
				.build();

		String src = "keep = 1\nscalar = 42\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		byte[] before = doc.text();

		assertThrows(TomlEditException.class, () -> schema.ensureDefaults(doc));
		assertArrayEquals(before, doc.text());

		TomlValue.Table model = doc.tree();
		model.put("keep", TomlValue.integer(2));
		assertThrows(TomlEditException.class, () -> schema.apply(doc, model, ReconcilePolicy.SYNC));
		assertArrayEquals(before, doc.text());
	}

	@Test
	void temporalTwoArgConstructorsEnforceValidationAndRequireDoubleChecksBounds() {
		assertThrows(TomlEditException.class, () -> TomlValue.localDate(LocalDate.of(12345, 1, 1), "12345-01-01"));
		assertThrows(TomlEditException.class, () -> TomlValue.localDateTime(LocalDateTime.of(12345, 1, 1, 0, 0), "12345-01-01T00:00:00"));
		assertThrows(TomlEditException.class, () -> TomlValue.offsetDateTime(OffsetDateTime.of(2025, 1, 1, 0, 0, 0, 0, ZoneOffset.ofHoursMinutesSeconds(1, 0, 30)), "2025-01-01T00:00:00+01:00"));

		TableReader r = TableReader.of(TomlEdit.parse("rate = 1.5\nbad = nan\n".getBytes(StandardCharsets.UTF_8)).document().tree());
		assertEquals(1.5, r.requireDouble("rate", 0.0, 2.0));
		assertThrows(TomlValidationException.class, () -> r.requireDouble("rate", 2.0, 5.0));
		assertThrows(TomlValidationException.class, () -> r.requireDouble("bad", 0.0, 5.0));
		assertThrows(TomlValidationException.class, () -> r.requireDouble("missing", 0.0, 5.0));
	}

	@Test
	void tableMapPreservesDeclarationOrderTracksUnknownKeysAndRejectsNonTables() {
		String src = """
				[groups.z]
				selection = "REQUIRED"
				extra-z = 1

				[groups.a]
				selection = "OPTIONAL"
				""";
		TableReader root = TableReader.of(TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document().tree());
		Map<String, TableReader> groups = root.tableMapOrEmpty("groups");
		assertEquals(List.of("z", "a"), List.copyOf(groups.keySet()));
		assertEquals("REQUIRED", groups.get("z").requireString("selection"));
		assertEquals("OPTIONAL", groups.get("a").requireString("selection"));
		assertEquals(List.of(ConfigPath.of("groups", "z", "extra-z")), root.unknownKeys());
		assertTrue(root.tableMap("missing").isEmpty());

		String invalid = """
				[groups]
				bad = "not-a-table"
				""";
		TableReader badRoot = TableReader.of(TomlEdit.parse(invalid.getBytes(StandardCharsets.UTF_8)).document().tree());
		TomlValidationException err = assertThrows(TomlValidationException.class, () -> badRoot.tableMap("groups"));
		assertEquals(ConfigPath.of("groups", "bad"), err.path());
	}

	@Test
	void dynamicTableReconcilesAddsSparselyDeletesAndRollsBackAtomically() {
		TomlSchema groupSchema = TomlSchema.builder()
				.field(ConfigPath.of("selection"), TomlValue.str("OPTIONAL"), "player selection policy")
				.build();
		TomlSchema schema = TomlSchema.builder()
				.field(ConfigPath.of("enabled"), TomlValue.bool(true))
				.dynamicTable(ConfigPath.of("groups"), groupSchema)
				.build();

		String src = "# header\r\nenabled = true\r\n\r\n[groups.main]\r\nselection = \"REQUIRED\" # keep\r\ncustom-note = \"stay\"\r\n\r\n[groups.legacy]\r\nselection = \"OPTIONAL\"\r\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		TomlValue.Table model = TomlValue.table()
				.put("enabled", TomlValue.bool(true))
				.put("groups", TomlValue.table()
						.put("main", TomlValue.table().put("description", TomlValue.str("Core pack")).put("selection", TomlValue.str("REQUIRED")))
						.put("shaders", TomlValue.table().put("selection", TomlValue.str("RECOMMENDED"))));

		schema.apply(doc, model, ReconcilePolicy.INSERT_ONLY);
		String afterInsertOnly = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(afterInsertOnly.contains("[groups.shaders]\r\n# player selection policy\r\nselection = \"RECOMMENDED\""), afterInsertOnly);
		assertTrue(afterInsertOnly.contains("description = \"Core pack\""), afterInsertOnly);
		assertTrue(afterInsertOnly.contains("custom-note = \"stay\""), afterInsertOnly);
		assertTrue(afterInsertOnly.contains("[groups.legacy]"), afterInsertOnly);

		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String afterSync = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(afterSync.contains("# header\r\n"), afterSync);
		assertTrue(afterSync.contains("selection = \"REQUIRED\" # keep\r\n"), afterSync);
		assertTrue(afterSync.contains("[groups.shaders]"), afterSync);
		assertFalse(afterSync.contains("[groups.legacy]"), afterSync);
		assertTrue(afterSync.contains("custom-note = \"stay\""), afterSync);

		// Canonical generation attaches entrySchema comments to declared keys without bloating absent ones.
		String canonical = new String(schema.canonical(model), StandardCharsets.UTF_8);
		assertTrue(canonical.contains("# player selection policy\nselection = \"REQUIRED\""), canonical);
		assertTrue(canonical.contains("# player selection policy\nselection = \"RECOMMENDED\""), canonical);

		// Atomicity rollback if a dynamic table target conflicts with a scalar.
		byte[] beforeFail = doc.text();
		TomlValue.Table badModel = TomlValue.table().put("enabled", TomlValue.bool(false)).put("groups", TomlValue.str("broken"));
		assertThrows(TomlEditException.class, () -> schema.apply(doc, badModel, ReconcilePolicy.SYNC));
		assertArrayEquals(beforeFail, doc.text());
	}
}
