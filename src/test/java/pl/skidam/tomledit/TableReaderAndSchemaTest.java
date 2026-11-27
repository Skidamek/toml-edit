package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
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

	enum MixedMode {
		Camel_Case
	}

	private static Document doc(String src) {
		return TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
	}

	private static String text(Document doc) {
		return new String(doc.text(), StandardCharsets.UTF_8);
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

		// [[groups]] arrays of tables are a different shape and are rejected by tableMap.
		TableReader aotRoot = TableReader.of(TomlEdit.parse("[[groups]]\nx = 1\n".getBytes(StandardCharsets.UTF_8)).document().tree());
		TomlValidationException aotErr = assertThrows(TomlValidationException.class, () -> aotRoot.tableMap("groups"));
		assertEquals(ConfigPath.of("groups"), aotErr.path());

		// Inline tables expose the same map shape.
		TableReader inlineRoot = TableReader.of(TomlEdit.parse("groups = { a = { selection = \"X\" } }\n".getBytes(StandardCharsets.UTF_8)).document().tree());
		Map<String, TableReader> inlineGroups = inlineRoot.tableMapOrEmpty("groups");
		assertEquals(List.of("a"), List.copyOf(inlineGroups.keySet()));
		assertEquals("X", inlineGroups.get("a").requireString("selection"));
		assertTrue(inlineRoot.unknownKeys().isEmpty());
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

	@Test
	void dynamicTableMaterializesEntryDefaultsAndCommentsForNewAndExistingEntries() {
		TomlSchema entry = TomlSchema.builder()
				.comment(ConfigPath.root(), "group entry")
				.field(ConfigPath.of("selection"), TomlValue.str("OPTIONAL"), "player selection policy")
				.field(ConfigPath.of("limits", "max"), TomlValue.integer(10), "max players")
				.build();
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"), entry).build();

		Document doc = doc("[groups.main]\n");
		TomlValue.Table model = TomlValue.table().put("groups", TomlValue.table()
				.put("main", TomlValue.table())
				.put("new", TomlValue.table().put("selection", TomlValue.str("REQUIRED"))));

		schema.apply(doc, model, ReconcilePolicy.INSERT_ONLY);
		String out = text(doc);
		assertTrue(out.contains("[groups.main]\n# player selection policy\nselection = \"OPTIONAL\""), out);
		assertTrue(out.contains("# max players\nmax = 10"), out);
		assertTrue(out.contains("# group entry\n[groups.new]"), out);
		assertTrue(out.contains("# player selection policy\nselection = \"REQUIRED\""), out);
		assertTrue(out.contains("# max players\nmax = 10"), out);

		String canonical = new String(schema.canonical(model), StandardCharsets.UTF_8);
		assertTrue(canonical.contains("# group entry\n[groups.main]"), canonical);
		assertTrue(canonical.contains("# group entry\n[groups.new]"), canonical);
		assertTrue(canonical.contains("# player selection policy\nselection = \"REQUIRED\""), canonical);
	}

	@Test
	void dynamicTableModelAbsenceLeavesSectionUntouchedAndExplicitEmptyMapPrunes() {
		TomlSchema entry = TomlSchema.builder().field(ConfigPath.of("selection"), TomlValue.str("OPTIONAL")).build();
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"), entry).build();

		String src = "[groups.legacy]\nselection = \"X\"\nextra = 1\n";
		Document doc = doc(src);
		schema.apply(doc, TomlValue.table(), ReconcilePolicy.SYNC);
		assertEquals(src, text(doc));

		schema.apply(doc, TomlValue.table().put("groups", TomlValue.table()), ReconcilePolicy.SYNC);
		assertFalse(text(doc).contains("groups.legacy"), text(doc));
	}

	@Test
	void insertOnlyPreservesUserEntriesAndDocumentsTheirMissingDefaults() {
		TomlSchema entry = TomlSchema.builder()
				.comment(ConfigPath.root(), "group entry")
				.field(ConfigPath.of("selection"), TomlValue.str("OPTIONAL"), "player selection policy")
				.build();
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"), entry).build();

		Document doc = doc("[groups.user]\ncustom = 1\n");
		schema.apply(doc, TomlValue.table().put("groups", TomlValue.table()), ReconcilePolicy.INSERT_ONLY);
		String out = text(doc);
		assertTrue(out.contains("custom = 1"), out);
		assertTrue(out.contains("# player selection policy\nselection = \"OPTIONAL\""), out);
		assertFalse(out.contains("# group entry"), out);

		schema.apply(doc, TomlValue.table().put("groups", TomlValue.table()), ReconcilePolicy.SYNC);
		assertFalse(text(doc).contains("groups.user"), text(doc));
	}

	@Test
	void nestedDynamicTablesReconcileRecursively() {
		TomlSchema mod = TomlSchema.builder()
				.field(ConfigPath.of("enabled"), TomlValue.bool(true), "enabled doc")
				.build();
		TomlSchema entry = TomlSchema.builder().dynamicTable(ConfigPath.of("mods"), mod).build();
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"), entry).build();

		Document doc = doc("");
		TomlValue.Table model = TomlValue.table().put("groups", TomlValue.table().put("g", TomlValue.table()
				.put("mods", TomlValue.table().put("m", TomlValue.table().put("enabled", TomlValue.bool(false))))));
		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String out = text(doc);
		assertTrue(out.contains("[groups.g.mods.m]"), out);
		assertTrue(out.contains("# enabled doc\nenabled = false"), out);

		TomlValue.Table pruned = TomlValue.table().put("groups", TomlValue.table().put("g", TomlValue.table()
				.put("mods", TomlValue.table())));
		schema.apply(doc, pruned, ReconcilePolicy.SYNC);
		assertFalse(text(doc).contains("mods.m"), text(doc));
	}

	@Test
	void canonicalToleratesNonTableDynamicEntries() {
		TomlSchema entry = TomlSchema.builder()
				.comment(ConfigPath.root(), "group entry")
				.field(ConfigPath.of("selection"), TomlValue.str("OPTIONAL"), "player selection policy")
				.build();
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"), entry).build();
		TomlValue.Table model = TomlValue.table().put("groups", TomlValue.table()
				.put("valid", TomlValue.table().put("selection", TomlValue.str("REQUIRED")))
				.put("bad", TomlValue.integer(1)));

		String canonical = new String(schema.canonical(model), StandardCharsets.UTF_8);
		assertTrue(canonical.contains("bad = 1"), canonical);
		assertTrue(canonical.contains("# group entry\n[groups.valid]"), canonical);
	}

	@Test
	void builderRejectsConflictingDynamicTableDeclarations() {
		TomlSchema.Builder duplicate = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"));
		assertThrows(IllegalArgumentException.class, () -> duplicate.dynamicTable(ConfigPath.of("groups")));
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder()
				.dynamicTable(ConfigPath.of("groups"))
				.field(ConfigPath.of("groups", "fixed"), TomlValue.bool(true)));
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder()
				.field(ConfigPath.of("groups", "fixed"), TomlValue.bool(true))
				.dynamicTable(ConfigPath.of("groups")));
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder()
				.dynamicTable(ConfigPath.of("groups", "nested"))
				.dynamicTable(ConfigPath.of("groups")));
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder()
				.field(ConfigPath.of("scalar"), TomlValue.bool(true))
				.field(ConfigPath.of("scalar", "nested"), TomlValue.bool(true)));
		assertDoesNotThrow(() -> TomlSchema.builder().comment(ConfigPath.root(), "sub-schema header").build());
	}

	@Test
	void applyUsesModelValueForMissingDeclaredField() {
		TomlSchema schema = TomlSchema.builder()
				.field(ConfigPath.of("x"), TomlValue.integer(1), "x doc")
				.build();
		Document doc = doc("");
		schema.apply(doc, TomlValue.table().put("x", TomlValue.integer(7)), ReconcilePolicy.SYNC);
		assertTrue(text(doc).contains("# x doc\nx = 7"), text(doc));
	}

	@Test
	void entrySchemaCommentsMaterializeVirtualSectionHeaders() {
		TomlSchema entry = TomlSchema.builder()
				.comment(ConfigPath.of("meta"), "meta header")
				.field(ConfigPath.of("meta", "deep", "x"), TomlValue.integer(1), "x doc")
				.build();
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"), entry).build();
		Document doc = doc("");
		TomlValue.Table model = TomlValue.table().put("groups", TomlValue.table().put("a", TomlValue.table()
				.put("meta", TomlValue.table().put("deep", TomlValue.table().put("x", TomlValue.integer(1))))));

		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String out = text(doc);
		assertTrue(out.contains("# meta header\n[groups.a.meta]"), out);
		assertTrue(out.contains("[groups.a.meta.deep]\n# x doc\nx = 1"), out);
	}

	@Test
	void dynamicTableWithoutEntrySchemaInsertAndSyncsAtNestedPath() {
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("a", "b")).build();
		Document doc = doc("[a]\nkeep = 1\n");
		TomlValue.Table model = TomlValue.table().put("a", TomlValue.table().put("b", TomlValue.table()
				.put("x", TomlValue.table().put("v", TomlValue.integer(1)))
				.put("y", TomlValue.table().put("v", TomlValue.integer(2)))));

		schema.apply(doc, model, ReconcilePolicy.INSERT_ONLY);
		String out = text(doc);
		assertTrue(out.contains("[a]\nkeep = 1"), out);
		assertTrue(out.contains("[a.b.x]\nv = 1"), out);
		assertTrue(out.contains("[a.b.y]\nv = 2"), out);

		TomlValue.Table pruned = TomlValue.table().put("a", TomlValue.table().put("b", TomlValue.table()
				.put("x", TomlValue.table().put("v", TomlValue.integer(1)))));
		schema.apply(doc, pruned, ReconcilePolicy.SYNC);
		out = text(doc);
		assertTrue(out.contains("[a.b.x]"), out);
		assertFalse(out.contains("[a.b.y]"), out);
	}

	@Test
	void rawAndConsumeTreatWholeSubtreesAsKnown() {
		String src = """
				[groups.a]
				x = 1
				unknown = 2

				[other]
				y = 3
				z = 4
				""";

		TableReader consumed = TableReader.of(doc(src).tree());
		consumed.consume("groups");
		assertEquals(List.of(ConfigPath.of("other")), consumed.unknownKeys());

		TableReader raw = TableReader.of(doc(src).tree());
		assertNotNull(raw.raw("groups"));
		assertEquals(List.of(ConfigPath.of("other")), raw.unknownKeys());

		TableReader opened = TableReader.of(doc(src).tree());
		TableReader groupA = opened.table("groups").orElseThrow().table("a").orElseThrow();
		groupA.consume("x");
		assertEquals(List.of(ConfigPath.of("groups", "a", "unknown"), ConfigPath.of("other")), opened.unknownKeys());
	}

	@Test
	void editAndValidationExceptionsSharePathAwareBase() {
		TomlException validation = assertThrows(TomlException.class, () -> {
			TableReader reader = TableReader.of(doc("x = 1\n").tree());
			reader.requireString("x");
		});
		assertEquals(ConfigPath.of("x"), validation.path());

		TomlException edit = assertThrows(TomlException.class,
				() -> doc("").set(ConfigPath.of("missing"), TomlValue.integer(1)));
		assertEquals(ConfigPath.of("missing"), edit.path());
	}

	@Test
	void builderRejectsDuplicateFieldsButAllowsTableDefaultsWithRefinements() {
		TomlSchema.Builder duplicate = TomlSchema.builder().field(ConfigPath.of("x"), TomlValue.integer(1));
		assertThrows(IllegalArgumentException.class, () -> duplicate.field(ConfigPath.of("x"), TomlValue.integer(2)));

		TomlSchema refined = TomlSchema.builder()
				.field(ConfigPath.of("t"), TomlValue.table().put("a", TomlValue.integer(1)))
				.field(ConfigPath.of("t", "b"), TomlValue.integer(2))
				.build();
		TomlValue.Table tree = refined.defaultTree().getTable("t").orElseThrow();
		assertEquals(TomlValue.integer(1), tree.get("a"));
		assertEquals(TomlValue.integer(2), tree.get("b"));
	}

	@Test
	void builderRejectsCyclicAndOverlyDeepDefaults() {
		TomlValue.Table cyclicTable = TomlValue.table();
		cyclicTable.put("self", cyclicTable);
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder().field(ConfigPath.of("a"), cyclicTable));

		TomlValue.Array cyclicArray = TomlValue.array();
		cyclicArray.add(cyclicArray);
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder().field(ConfigPath.of("a"), cyclicArray));

		TomlValue.Table deep = TomlValue.table();
		TomlValue.Table current = deep;
		for (int i = 0; i < TomlParser.MAX_DEPTH + 5; i++) {
			TomlValue.Table next = TomlValue.table();
			current.put("n", next);
			current = next;
		}
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder().field(ConfigPath.of("deep"), deep));

		// Shared but acyclic values are valid and copied independently.
		TomlValue.Table shared = TomlValue.table().put("x", TomlValue.integer(1));
		TomlValue.Table dag = TomlValue.table().put("a", shared).put("b", shared);
		TomlValue.Table defaults = TomlSchema.builder().field(ConfigPath.of("dag"), dag).build().defaultTree();
		assertEquals(TomlValue.integer(1), defaults.getTable("dag").orElseThrow().getTable("a").orElseThrow().get("x"));
		assertEquals(TomlValue.integer(1), defaults.getTable("dag").orElseThrow().getTable("b").orElseThrow().get("x"));
		// Failed field declaration must not pollute the builder with orphan intermediate nodes.
		TomlSchema.Builder isolated = TomlSchema.builder();
		assertThrows(IllegalArgumentException.class, () -> isolated.field(ConfigPath.of("bad", "nested"), cyclicTable));
		assertDoesNotThrow(() -> isolated.dynamicTable(ConfigPath.of("bad")).build());

		// Combined path depth + value depth must not exceed MAX_DEPTH; exact MAX_DEPTH is valid.
		TomlValue.Table depth254 = TomlValue.table();
		TomlValue.Table cur = depth254;
		for (int i = 0; i < TomlParser.MAX_DEPTH - 2; i++) {
			TomlValue.Table next = TomlValue.table();
			cur.put("n", next);
			cur = next;
		}
		assertDoesNotThrow(() -> TomlSchema.builder().field(ConfigPath.of("a", "b"), depth254).build().canonical());
		assertThrows(IllegalArgumentException.class,
				() -> TomlSchema.builder().field(ConfigPath.of("a", "b", "c"), depth254));
	}

	@Test
	void applyRejectsCyclicModelWithoutTouchingDocument() {
		TomlSchema schema = TomlSchema.builder().field(ConfigPath.of("x"), TomlValue.integer(1)).build();
		Document doc = doc("x = 1\n");
		byte[] before = doc.text();
		TomlValue.Table cyclic = TomlValue.table();
		cyclic.put("self", cyclic);

		TomlException err = assertThrows(TomlEditException.class, () -> schema.apply(doc, cyclic, ReconcilePolicy.SYNC));
		assertNotNull(err.getMessage());
		assertArrayEquals(before, doc.text());
	}

	@Test
	void applyDoesNotInsertModelOnlyKeysOutsideDynamicSections() {
		TomlSchema schema = TomlSchema.builder().field(ConfigPath.of("a", "x"), TomlValue.integer(0)).build();
		Document doc = doc("[a]\nx = 1\n");
		TomlValue.Table model = TomlValue.table().put("a", TomlValue.table()
				.put("x", TomlValue.integer(2))
				.put("model-only", TomlValue.integer(3)));

		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String out = text(doc);
		assertTrue(out.contains("x = 2"), out);
		assertFalse(out.contains("model-only"), out);
	}

	@Test
	void applyDoesNotRetrofitBannerOrStaticSectionComments() {
		TomlSchema schema = TomlSchema.builder()
				.banner("Banner")
				.comment(ConfigPath.of("network"), "Network settings")
				.field(ConfigPath.of("network", "port"), TomlValue.integer(1), "port doc")
				.build();
		String src = "[network]\n# custom\nport = 2\n";
		Document doc = doc(src);

		schema.apply(doc, doc.tree(), ReconcilePolicy.SYNC);
		assertEquals(src, text(doc));

		String canonical = new String(schema.canonical(), StandardCharsets.UTF_8);
		assertTrue(canonical.startsWith("# Banner\n"), canonical);
		assertTrue(canonical.contains("# Network settings\n[network]\n"), canonical);
		assertTrue(canonical.contains("# port doc\nport = 1"), canonical);
	}

	@Test
	void staticSectionCommentsMaterializeWhenCreatedAndNeverRetrofitWhenExisting() {
		TomlSchema schema = TomlSchema.builder()
				.comment(ConfigPath.of("outer"), "outer section doc")
				.field(ConfigPath.of("outer", "inner"), TomlValue.integer(1), "inner doc")
				.build();

		Document emptyEnsure = doc("");
		schema.ensureDefaults(emptyEnsure);
		assertEquals("# outer section doc\n[outer]\n# inner doc\ninner = 1\n", text(emptyEnsure));

		Document emptyApply = doc("");
		schema.apply(emptyApply, TomlValue.table(), ReconcilePolicy.SYNC);
		assertEquals("# outer section doc\n[outer]\n# inner doc\ninner = 1\n", text(emptyApply));

		// Intermediate section comment in a deeper hierarchy is also materialized when absent.
		TomlSchema deep = TomlSchema.builder()
				.comment(ConfigPath.of("a"), "a doc")
				.comment(ConfigPath.of("a", "b"), "b doc")
				.field(ConfigPath.of("a", "b", "c"), TomlValue.integer(1), "c doc")
				.build();

		Document deepEmpty = doc("");
		deep.ensureDefaults(deepEmpty);
		assertEquals("# a doc\n[a]\n\n# b doc\n[a.b]\n# c doc\nc = 1\n", text(deepEmpty));

		// When [a] already exists, only the newly created [a.b] gets its section comment.
		Document partial = doc("[a]\nkeep = true\n");
		deep.apply(partial, partial.tree(), ReconcilePolicy.SYNC);
		String partialOut = text(partial);
		assertFalse(partialOut.contains("# a doc"), partialOut);
		assertTrue(partialOut.contains("# b doc\n[a.b]\n# c doc\nc = 1\n"), partialOut);

		// Sub-schema root comment is emitted when materializing a missing prefix, not retrofitted on existing.
		TomlSchema sub = TomlSchema.builder()
				.comment(ConfigPath.root(), "sub header")
				.field(ConfigPath.of("x"), TomlValue.integer(7), "x doc")
				.build();
		Document missingPrefix = doc("");
		sub.ensureDefaults(missingPrefix, ConfigPath.of("groups", "alpha"));
		assertEquals("# sub header\n[groups.alpha]\n# x doc\nx = 7\n", text(missingPrefix));

		Document existingPrefix = doc("[groups.alpha]\nkeep = 1\n");
		sub.ensureDefaults(existingPrefix, ConfigPath.of("groups", "alpha"));
		String existingOut = text(existingPrefix);
		assertFalse(existingOut.contains("# sub header"), existingOut);
		assertTrue(existingOut.contains("# x doc\nx = 7\n"), existingOut);
	}

	@Test
	void commentOverridesLastWinsEvenAfterFieldDeclaration() {
		TomlSchema afterField = TomlSchema.builder()
				.field(ConfigPath.of("port"), TomlValue.integer(25565), "first")
				.comment(ConfigPath.of("port"), "second")
				.build();
		assertEquals("# second\nport = 25565\n", new String(afterField.canonical(), StandardCharsets.UTF_8));

		TomlSchema beforeField = TomlSchema.builder()
				.comment(ConfigPath.of("port"), "kept")
				.field(ConfigPath.of("port"), TomlValue.integer(25565))
				.build();
		assertEquals("# kept\nport = 25565\n", new String(beforeField.canonical(), StandardCharsets.UTF_8));
	}

	@Test
	void dynamicEntryMergesModelMembersAndMissingSchemaDefaultsInSameSubtable() {
		TomlSchema entry = TomlSchema.builder()
				.comment(ConfigPath.root(), "group header")
				.comment(ConfigPath.of("meta"), "meta header")
				.field(ConfigPath.of("meta", "deep", "x"), TomlValue.integer(1), "x doc")
				.field(ConfigPath.of("meta", "deep", "y"), TomlValue.integer(2), "y doc")
				.build();
		TomlSchema schema = TomlSchema.builder()
				.comment(ConfigPath.of("groups"), "groups header")
				.dynamicTable(ConfigPath.of("groups"), entry)
				.build();

		Document doc = doc("");
		TomlValue.Table model = TomlValue.table().put("groups", TomlValue.table().put("a", TomlValue.table()
				.put("meta", TomlValue.table().put("deep", TomlValue.table().put("x", TomlValue.integer(99))))));

		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String out = text(doc);
		assertTrue(out.contains("# groups header\n[groups]"), out);
		assertTrue(out.contains("# group header\n[groups.a]"), out);
		assertTrue(out.contains("# meta header\n[groups.a.meta]"), out);
		assertTrue(out.contains("[groups.a.meta.deep]\n# x doc\nx = 99\n# y doc\ny = 2\n"), out);

		// Idempotence: second apply changes zero bytes.
		byte[] once = doc.text();
		schema.apply(doc, model, ReconcilePolicy.SYNC);
		assertArrayEquals(once, doc.text());
	}

	@Test
	void readerRequireTableAccessorsLongListDefaultAndInvertedBoundsWork() {
		String src = """
				[net]
				port = 8080

				[[servers]]
				host = "a"

				[groups.main]
				enabled = true
				""";
		TableReader r = TomlEdit.parse(src).document().reader();
		assertEquals(8080, r.requireTable("net").requireInt("port"));
		assertEquals("a", r.requireTableList("servers").get(0).requireString("host"));
		assertTrue(r.requireTableMap("groups").get("main").requireBool("enabled"));
		assertEquals(List.of(10L, 20L), r.longList("missing-nums", List.of(10L, 20L)));
		assertTrue(r.unknownKeys().isEmpty());

		assertEquals(ConfigPath.of("absent"), assertThrows(TomlValidationException.class, () -> r.requireTable("absent")).path());
		assertEquals(ConfigPath.of("absent"), assertThrows(TomlValidationException.class, () -> r.requireTableList("absent")).path());
		assertEquals(ConfigPath.of("absent"), assertThrows(TomlValidationException.class, () -> r.requireTableMap("absent")).path());

		assertThrows(IllegalArgumentException.class, () -> r.intVal("x", 0, 10, 5));
		assertThrows(IllegalArgumentException.class, () -> r.longVal("x", 0L, 10L, 5L));
		assertThrows(IllegalArgumentException.class, () -> r.doubleVal("x", 0.0, 2.0, 1.0));
		assertThrows(IllegalArgumentException.class, () -> r.requireDouble("x", Double.NaN, 1.0));
	}

	@Test
	void applyReplacesScalarAtStaticSectionOrDynamicTableWithoutLeakingModelOnlyKeys() {
		TomlSchema entry = TomlSchema.builder()
				.comment(ConfigPath.root(), "entry header")
				.field(ConfigPath.of("enabled"), TomlValue.bool(true), "enabled doc")
				.build();
		TomlSchema schema = TomlSchema.builder()
				.comment(ConfigPath.of("outer"), "outer doc")
				.field(ConfigPath.of("outer", "x"), TomlValue.integer(0), "x doc")
				.comment(ConfigPath.of("groups"), "groups doc")
				.dynamicTable(ConfigPath.of("groups"), entry)
				.build();

		Document doc = doc("outer = 42\ngroups = 99\n");
		TomlValue.Table model = TomlValue.table()
				.put("outer", TomlValue.table()
						.put("x", TomlValue.integer(7))
						.put("model-only", TomlValue.integer(9)))
				.put("groups", TomlValue.table()
						.put("main", TomlValue.table().put("enabled", TomlValue.bool(false))));

		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String out = doc.textString();
		assertTrue(out.contains("# outer doc\n[outer]\n# x doc\nx = 7\n"), out);
		assertFalse(out.contains("model-only"), out);
		assertTrue(out.contains("# groups doc\n[groups]\n"), out);
		assertTrue(out.contains("# entry header\n[groups.main]\n# enabled doc\nenabled = false\n"), out);
		assertEquals(new String(schema.canonical(), StandardCharsets.UTF_8), schema.canonicalString());
		assertEquals(new String(schema.canonical(model), StandardCharsets.UTF_8), schema.canonicalString(model));
	}

	@Test
	void readerIntListEnumListAndRequireListHelpersValidateElementsWithExactPaths() {
		String src = """
				ports = [80, 443]
				overflow = [1, 999999999999]
				modes = ["http", "my-mode"]
				bad-modes = ["http", "nope"]
				tags = ["a", "b"]
				nums = [10, 20]
				""";
		TableReader r = TomlEdit.parse(src).document().reader();
		assertEquals(List.of(80, 443), r.intList("ports", List.of()));
		assertEquals(List.of(1, 2), r.intList("absent-ints", List.of(1, 2)));
		assertEquals(ConfigPath.of("overflow", 1), assertThrows(TomlValidationException.class, () -> r.intList("overflow")).path());

		assertEquals(List.of(Mode.HTTP, Mode.MY_MODE), r.enumList("modes", Mode.class, List.of()));
		assertEquals(List.of(Mode.HTTP), r.enumList("absent-modes", Mode.class, List.of(Mode.HTTP)));
		assertEquals(ConfigPath.of("bad-modes", 1), assertThrows(TomlValidationException.class, () -> r.enumList("bad-modes", Mode.class)).path());

		assertEquals(List.of("a", "b"), r.requireStringList("tags"));
		assertEquals(List.of(10L, 20L), r.requireLongList("nums"));
		assertEquals(ConfigPath.of("missing"), assertThrows(TomlValidationException.class, () -> r.requireStringList("missing")).path());
		assertEquals(ConfigPath.of("missing"), assertThrows(TomlValidationException.class, () -> r.requireLongList("missing")).path());
		assertTrue(r.unknownKeys().isEmpty());
	}

	@Test
	void tableDefaultRefinementsMatchAcrossDefaultTreeCanonicalAndEnsureDefaults() {
		TomlSchema schema = TomlSchema.builder()
				.field(ConfigPath.of("t"), TomlValue.table()
						.put("a", TomlValue.integer(1))
						.put("keep", TomlValue.bool(true))
						.put("sub", TomlValue.table()
								.put("keep-sub", TomlValue.str("stay"))
								.put("x", TomlValue.integer(1))))
				.field(ConfigPath.of("t", "a"), TomlValue.integer(2), "refined a")
				.field(ConfigPath.of("t", "sub", "x"), TomlValue.integer(9), "refined x")
				.build();

		TomlValue.Table expected = TomlValue.table().put("t", TomlValue.table()
				.put("a", TomlValue.integer(2))
				.put("keep", TomlValue.bool(true))
				.put("sub", TomlValue.table()
						.put("keep-sub", TomlValue.str("stay"))
						.put("x", TomlValue.integer(9))));

		assertEquals(expected, schema.defaultTree());

		String canonical = schema.canonicalString();
		assertEquals(expected, TomlEdit.parse(canonical).document().tree());
		assertTrue(canonical.contains("# refined a\na = 2\n"), canonical);
		assertTrue(canonical.contains("# refined x\nx = 9\n"), canonical);

		Document emptyEnsure = Document.empty();
		schema.ensureDefaults(emptyEnsure);
		assertEquals(expected, emptyEnsure.tree());
		assertEquals("refined a", emptyEnsure.attachedComment(ConfigPath.of("t", "a")).orElseThrow());
		assertEquals("refined x", emptyEnsure.attachedComment(ConfigPath.of("t", "sub", "x")).orElseThrow());
	}

	@Test
	void applyReplacesScalarWithModelTableWhenSchemaHasRefinedTableDefault() {
		TomlSchema schema = TomlSchema.builder()
				.comment(ConfigPath.of("t"), "t doc")
				.field(ConfigPath.of("t"), TomlValue.table().put("a", TomlValue.integer(1)))
				.field(ConfigPath.of("t", "a"), TomlValue.integer(2), "a doc")
				.field(ConfigPath.of("t", "b"), TomlValue.integer(3), "b doc")
				.build();

		Document doc = doc("t = 42\n");
		TomlValue.Table model = TomlValue.table().put("t", TomlValue.table().put("a", TomlValue.integer(99)));
		schema.apply(doc, model, ReconcilePolicy.SYNC);

		String out = doc.textString();
		assertTrue(out.contains("# t doc\n[t]\n"), out);
		assertTrue(out.contains("# a doc\na = 99\n"), out);
		assertTrue(out.contains("# b doc\nb = 3\n"), out);
	}

	@Test
	void applyReplacesScalarWithUnmentionedNestedDynamicTableViaReconcile() {
		TomlSchema schema = TomlSchema.builder()
				.comment(ConfigPath.of("outer"), "outer doc")
				.dynamicTable(ConfigPath.of("outer", "groups"))
				.build();

		Document doc = doc("outer = 42\n");
		TomlValue.Table model = TomlValue.table().put("outer", TomlValue.table().put("other", TomlValue.integer(1)));
		schema.apply(doc, model, ReconcilePolicy.SYNC);
		assertEquals(model, doc.tree());
		assertEquals("outer = { other = 1 }\n", doc.textString());
	}

	@Test
	void dynamicEntryReplacesScalarWithTableKeepingBothModelMembersAndEntryDefaults() {
		TomlSchema entry = TomlSchema.builder()
				.comment(ConfigPath.of("meta"), "meta doc")
				.field(ConfigPath.of("meta", "x"), TomlValue.integer(1), "x doc")
				.build();
		TomlSchema schema = TomlSchema.builder().dynamicTable(ConfigPath.of("groups"), entry).build();

		Document doc = doc("[groups.a]\nmeta = 42\n");
		TomlValue.Table model = TomlValue.table().put("groups", TomlValue.table()
				.put("a", TomlValue.table().put("meta", TomlValue.table().put("y", TomlValue.integer(9)))));

		schema.apply(doc, model, ReconcilePolicy.SYNC);
		String out = doc.textString();
		assertTrue(out.contains("# meta doc\n[groups.a.meta]\n"), out);
		assertTrue(out.contains("y = 9\n"), out);
		assertTrue(out.contains("# x doc\nx = 1\n"), out);

		byte[] once = doc.text();
		schema.apply(doc, model, ReconcilePolicy.SYNC);
		assertArrayEquals(once, doc.text());
	}

	@Test
	void dynamicTableEnforcesMaxDepthBoundaryForNullEntrySchema() {
		List<ConfigPath.Segment> segs255 = new ArrayList<>();
		for (int i = 0; i < TomlParser.MAX_DEPTH; i++) segs255.add(new ConfigPath.Segment.Key("k"));
		ConfigPath path255 = new ConfigPath(segs255);
		assertThrows(IllegalArgumentException.class, () -> TomlSchema.builder().dynamicTable(path255));

		ConfigPath path254 = path255.parent();
		assertDoesNotThrow(() -> TomlSchema.builder().dynamicTable(path254).build());
	}

	@Test
	void readerRequireCollectionsAndMixedCaseEnumMatchingWork() {
		String src = """
				tags = ["a", "b", "a"]
				ports = [80, 443]
				modes = ["http", "my-mode"]
				mixed = "camel-case"
				""";
		TableReader r = TomlEdit.parse(src).document().reader();

		assertEquals(Set.of("a", "b"), r.requireStringSet("tags"));
		assertEquals(List.of(80, 443), r.requireIntList("ports"));
		assertEquals(List.of(Mode.HTTP, Mode.MY_MODE), r.requireEnumList("modes", Mode.class));
		assertEquals(MixedMode.Camel_Case, r.requireEnum("mixed", MixedMode.class));
		assertTrue(r.unknownKeys().isEmpty());

		assertEquals(ConfigPath.of("missing-set"),
				assertThrows(TomlValidationException.class, () -> r.requireStringSet("missing-set")).path());
		assertEquals(ConfigPath.of("missing-ints"),
				assertThrows(TomlValidationException.class, () -> r.requireIntList("missing-ints")).path());
		assertEquals(ConfigPath.of("missing-enums"),
				assertThrows(TomlValidationException.class, () -> r.requireEnumList("missing-enums", Mode.class)).path());
	}
}
