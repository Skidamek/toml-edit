package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import org.junit.jupiter.api.Test;

/** Verifies INV-1 through INV-6 across surgical edits, array LCS SYNC, comments, and migration verbs. */
class DocumentEditTest {

	private static void assertFidelity(Document doc) {
		byte[] bytes = doc.text();
		ParseResult reparsed = TomlEdit.parse(bytes);
		assertTrue(reparsed.isOk(), () -> "INV-6 violated: edited doc failed to reparse:\n" + new String(bytes, StandardCharsets.UTF_8) + "\nError: " + reparsed.error());
		assertEquals(doc.tree(), reparsed.document().tree(), "INV-6 tree mismatch");
		assertArrayEquals(bytes, reparsed.document().text(), "INV-6 byte tiling mismatch");
	}

	@Test
	void setPreservesBomCrlfCommentsAndIndentation() {
		String src = "\uFEFF# user banner\r\n  # keep this comment\r\n  bind-port = 25565 # custom port\r\n  other = true\r\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		doc.set(ConfigPath.of("bind-port"), TomlValue.integer(25566));
		assertFidelity(doc);

		String expected = "\uFEFF# user banner\r\n  # keep this comment\r\n  bind-port = 25566 # custom port\r\n  other = true\r\n";
		assertEquals(expected, new String(doc.text(), StandardCharsets.UTF_8));

		// INV-3 idempotence
		byte[] once = doc.text();
		doc.set(ConfigPath.of("bind-port"), TomlValue.integer(25566));
		assertArrayEquals(once, doc.text());
	}

	@Test
	void verticalArrayReconcileSyncPreservesKeptElementCommentsAndLayout() {
		String src = """
				[modpack.General.main]
				from-server = [
				  # core mods
				  "mods/*.jar", # keep inline note
				  # dropped rule
				  "old/**",
				  "kubejs/**",
				]
				""";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		TomlValue.Table model = doc.tree();
		TomlValue.Table main = model.getTable("modpack").orElseThrow().getTable("General").orElseThrow().getTable("main").orElseThrow();
		main.put("from-server", TomlValue.array(
				TomlValue.str("mods/*.jar"),
				TomlValue.str("kubejs/**"),
				TomlValue.str("emotes/*")));

		doc.reconcile(model, ReconcilePolicy.SYNC);
		assertFidelity(doc);

		String out = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(out.contains("# core mods\n  \"mods/*.jar\", # keep inline note\n"), out);
		assertFalse(out.contains("old/**"), out);
		assertFalse(out.contains("# dropped rule"), out);
		assertTrue(out.contains("  \"emotes/*\",\n"), out);
		assertEquals(model, doc.tree());

		// INV-3 idempotence
		byte[] once = doc.text();
		doc.reconcile(model, ReconcilePolicy.SYNC);
		assertArrayEquals(once, doc.text());
	}

	@Test
	void arrayReconcileInsertOnlyKeepsExtraUserElements() {
		String src = "items = [\"a\", \"user-extra\", \"b\"]\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		TomlValue.Table model = TomlValue.table().put("items", TomlValue.array(TomlValue.str("a"), TomlValue.str("b"), TomlValue.str("c")));

		doc.reconcile(model, ReconcilePolicy.INSERT_ONLY);
		assertFidelity(doc);
		assertEquals("items = [\"a\", \"user-extra\", \"b\", \"c\"]\n", new String(doc.text(), StandardCharsets.UTF_8));

		// INV-3 idempotence
		byte[] once = doc.text();
		doc.reconcile(model, ReconcilePolicy.INSERT_ONLY);
		assertArrayEquals(once, doc.text());
	}

	@Test
	void attachedCommentAndSetCommentWorkOnEntriesSectionsAndArrayElements() {
		String src = """
				# section doc
				[server]
				# port doc
				port = 25565
				tags = [
				  # first tag
				  "alpha",
				]
				""";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		assertEquals(Optional.of("section doc"), doc.attachedComment(ConfigPath.of("server")));
		assertEquals(Optional.of("port doc"), doc.attachedComment(ConfigPath.of("server", "port")));
		assertEquals(Optional.of("first tag"), doc.attachedComment(ConfigPath.of("server", "tags", 0)));

		doc.setComment(ConfigPath.of("server", "port"), "updated port doc\nsecond line");
		assertFidelity(doc);
		assertEquals(Optional.of("updated port doc\nsecond line"), doc.attachedComment(ConfigPath.of("server", "port")));

		// INV-3 idempotence
		byte[] once = doc.text();
		doc.setComment(ConfigPath.of("server", "port"), "updated port doc\nsecond line");
		assertArrayEquals(once, doc.text());

		// Remove comment
		doc.setComment(ConfigPath.of("server", "port"), null);
		assertFidelity(doc);
		assertEquals(Optional.empty(), doc.attachedComment(ConfigPath.of("server", "port")));
	}

	@Test
	void ensureRenameAndRemoveAreIdempotentAndCarryComments() {
		String src = """
				# keep note
				old-key = "hello" # inline note

				[modpack.General.main]
				selection = "REQUIRED"
				""";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		// rename carries value, attached comment, and inline note
		doc.rename(ConfigPath.of("old-key"), ConfigPath.of("new-key"));
		assertFidelity(doc);
		String afterRename = new String(doc.text(), StandardCharsets.UTF_8);
		assertFalse(afterRename.contains("old-key"), afterRename);
		assertTrue(afterRename.contains("# keep note\nnew-key = \"hello\" # inline note\n"), afterRename);

		// INV-3 idempotence of rename
		byte[] afterRenameBytes = doc.text();
		doc.rename(ConfigPath.of("old-key"), ConfigPath.of("new-key"));
		assertArrayEquals(afterRenameBytes, doc.text());

		// ensure adds missing nested key with comment, materializing ancestor if needed
		doc.ensure(ConfigPath.of("network", "bind-port"), TomlValue.integer(25565), "server port");
		assertFidelity(doc);
		assertEquals(Optional.of(25565L), doc.tree().getTable("network").orElseThrow().getLong("bind-port"));
		assertEquals(Optional.of("server port"), doc.attachedComment(ConfigPath.of("network", "bind-port")));

		// INV-3 idempotence of ensure
		byte[] afterEnsure = doc.text();
		doc.ensure(ConfigPath.of("network", "bind-port"), TomlValue.integer(9999), "different");
		assertArrayEquals(afterEnsure, doc.text());

		// remove deletes key and is idempotent
		doc.remove(ConfigPath.of("network", "bind-port"));
		assertFidelity(doc);
		assertFalse(doc.tree().getTable("network").orElseThrow().containsKey("bind-port"));
		byte[] afterRemove = doc.text();
		doc.remove(ConfigPath.of("network", "bind-port"));
		assertArrayEquals(afterRemove, doc.text());
	}

	@Test
	void failingOperationsAreStrictlyAtomic() {
		String src = "a = 1\n[sec]\nb = [10, 20]\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		byte[] before = doc.text();

		assertThrows(TomlEditException.class, () -> doc.set(ConfigPath.of("missing"), TomlValue.integer(2)));
		assertThrows(NullPointerException.class, () -> doc.set(null, TomlValue.integer(2)));
		assertEquals(Optional.empty(), doc.attachedComment(ConfigPath.of("missing")));
		assertThrows(TomlEditException.class, () -> doc.arrayInsert(ConfigPath.of("sec", "b"), 5, TomlValue.integer(30)));
		assertThrows(TomlEditException.class, () -> doc.arrayRemove(ConfigPath.of("sec", "b"), 5));
		assertThrows(TomlEditException.class, () -> doc.ensure(ConfigPath.of("a", "nested", "x"), TomlValue.integer(1), null));
		assertThrows(TomlEditException.class, () -> doc.rename(ConfigPath.of("sec"), ConfigPath.of("sec", "child")));
		assertThrows(TomlEditException.class, () -> doc.rename(ConfigPath.of("a"), ConfigPath.of("sec", "b", 99, "x")));
		assertThrows(TomlEditException.class, () -> doc.insertMember(ConfigPath.root(), "a", TomlValue.integer(9), null));

		// INV-5: zero bytes changed
		assertArrayEquals(before, doc.text());
		assertFidelity(doc);
	}

	@Test
	void reconcileLeavesSparseFilesSparseAndUnknownKeysIntact() {
		String src = "# user file\nbind-port = 25565\nfuture-option = \"keep-me\"\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		TomlValue.Table model = TomlValue.table()
				.put("bind-port", TomlValue.integer(25566))
				.put("absent-default", TomlValue.bool(true));

		doc.reconcile(model, ReconcilePolicy.SYNC);
		assertFidelity(doc);
		String out = new String(doc.text(), StandardCharsets.UTF_8);
		assertEquals("# user file\nbind-port = 25566\nfuture-option = \"keep-me\"\n", out);
	}

	@Test
	void insertSubTableUnderNonLastArrayOfTablesElementBindsToTargetElement() {
		String src = "[[a]]\nx = 1\n\n[[a]]\nx = 2\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		doc.insertMember(ConfigPath.of("a", 0), "sub", TomlValue.table().put("z", TomlValue.integer(9)), null);
		assertFidelity(doc);

		TomlValue.Array a = doc.tree().getArray("a").orElseThrow();
		assertEquals(Optional.of(9L), ((TomlValue.Table) a.get(0)).getTable("sub").orElseThrow().getLong("z"));
		assertFalse(((TomlValue.Table) a.get(1)).containsKey("sub"));
	}

	@Test
	void dottedKeysInsideInlineTablesPreventDuplicatesAndAllowNestedInsert() {
		String src = "t = { b.c = 1 }\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		assertThrows(TomlEditException.class, () -> doc.insertMember(ConfigPath.of("t"), "b", TomlValue.integer(5), null));
		assertFidelity(doc);

		doc.insertMember(ConfigPath.of("t", "b"), "d", TomlValue.integer(2), null);
		assertFidelity(doc);
		TomlValue.Table b = doc.tree().getTable("t").orElseThrow().getTable("b").orElseThrow();
		assertEquals(Optional.of(1L), b.getLong("c"));
		assertEquals(Optional.of(2L), b.getLong("d"));
	}

	@Test
	void commentsSanitizeControlCharsRejectSurrogatesAndPreserveDanglingComments() {
		String src = "# dangling banner\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		doc.ensure(ConfigPath.of("k"), TomlValue.integer(1), "clean\u0001text\u007f");
		assertFidelity(doc);
		assertEquals(Optional.of("cleantext"), doc.attachedComment(ConfigPath.of("k")));

		byte[] before = doc.text();
		assertThrows(TomlEditException.class, () -> doc.setComment(ConfigPath.of("k"), "bad\uD800surrogate"));
		assertArrayEquals(before, doc.text());

		// Rename cannot move child onto its own ancestor
		Document nested = TomlEdit.parse("[x]\ny = 1\n".getBytes(StandardCharsets.UTF_8)).document();
		assertThrows(TomlEditException.class, () -> nested.rename(ConfigPath.of("x", "y"), ConfigPath.of("x")));
	}

	@Test
	void setAndReconcileHandleDottedKeysInsideInlineTables() {
		Document doc = TomlEdit.parse("t = { a.b = 1, a.c = 2, z = 9 }\n".getBytes(StandardCharsets.UTF_8)).document();
		doc.set(ConfigPath.of("t", "a"), TomlValue.integer(5));
		assertFidelity(doc);
		assertEquals("t = { a = 5, z = 9 }\n", new String(doc.text(), StandardCharsets.UTF_8));

		// Idempotence
		byte[] once = doc.text();
		doc.set(ConfigPath.of("t", "a"), TomlValue.integer(5));
		assertArrayEquals(once, doc.text());

		// Via reconcile on multiline inline table
		String multi = "t = {\n  z = 9,\n  a.b = 1,\n  a.c = 2\n}\n";
		Document doc2 = TomlEdit.parse(multi.getBytes(StandardCharsets.UTF_8)).document();
		TomlValue.Table model = TomlValue.table().put("t", TomlValue.table().put("z", TomlValue.integer(9)).put("a", TomlValue.integer(5)));
		doc2.reconcile(model, ReconcilePolicy.SYNC);
		assertFidelity(doc2);
		assertEquals(Optional.of(5L), doc2.tree().getTable("t").orElseThrow().getLong("a"));
		assertEquals(Optional.of(9L), doc2.tree().getTable("t").orElseThrow().getLong("z"));
	}

	@Test
	void insertSubTableUnderDottedTableInsideNonLastArrayOfTablesBindsToTargetElement() {
		String src = "[[a]]\nb.c = 1\n\n[[a]]\nx = 2\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		doc.insertMember(ConfigPath.of("a", 0, "b"), "sub", TomlValue.table().put("z", TomlValue.integer(9)), null);
		assertFidelity(doc);

		TomlValue.Array a = doc.tree().getArray("a").orElseThrow();
		TomlValue.Table elem0 = (TomlValue.Table) a.get(0);
		TomlValue.Table elem1 = (TomlValue.Table) a.get(1);
		assertEquals(Optional.of(1L), elem0.getTable("b").orElseThrow().getLong("c"));
		assertEquals(Optional.of(9L), elem0.getTable("b").orElseThrow().getTable("sub").orElseThrow().getLong("z"));
		assertFalse(elem1.containsKey("b"));
	}

	@Test
	void arrayOfTablesSupportsInsertRemoveCommentsAndLcsReconcile() {
		String src = "# server list\n[[servers]]\n# keep alpha\nhost = \"a\"\nport = 80\n\n[[servers]]\n# keep beta\nhost = \"b\"\nport = 443\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();

		// attachedComment and setComment work on [[servers]] path directly
		assertEquals(Optional.of("server list"), doc.attachedComment(ConfigPath.of("servers")));
		doc.setComment(ConfigPath.of("servers"), "updated servers");
		assertFidelity(doc);
		assertEquals(Optional.of("updated servers"), doc.attachedComment(ConfigPath.of("servers")));

		// arrayInsert preserves existing elements' comments
		doc.arrayInsert(ConfigPath.of("servers"), 1, TomlValue.table().put("host", TomlValue.str("mid")).put("port", TomlValue.integer(8080)));
		assertFidelity(doc);
		String afterInsert = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(afterInsert.contains("# keep alpha"), afterInsert);
		assertTrue(afterInsert.contains("# keep beta"), afterInsert);
		assertEquals(3, doc.tree().getArray("servers").orElseThrow().size());
		assertEquals(Optional.of("mid"), ((TomlValue.Table) doc.tree().getArray("servers").orElseThrow().get(1)).getString("host"));

		// arrayRemove removes only targeted element
		doc.arrayRemove(ConfigPath.of("servers"), 1);
		assertFidelity(doc);
		assertEquals(2, doc.tree().getArray("servers").orElseThrow().size());
		assertTrue(new String(doc.text(), StandardCharsets.UTF_8).contains("# keep beta"));

		// reconcile INSERT_ONLY appends missing element without touching existing elements
		TomlValue.Table insertModel = TomlValue.table().put("servers", TomlValue.array(
				TomlValue.table().put("host", TomlValue.str("a")).put("port", TomlValue.integer(80)),
				TomlValue.table().put("host", TomlValue.str("b")).put("port", TomlValue.integer(443)),
				TomlValue.table().put("host", TomlValue.str("c")).put("port", TomlValue.integer(9000))));
		doc.reconcile(insertModel, ReconcilePolicy.INSERT_ONLY);
		assertFidelity(doc);
		assertEquals(3, doc.tree().getArray("servers").orElseThrow().size());
		String afterReconcileInsert = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(afterReconcileInsert.contains("# keep alpha"), afterReconcileInsert);
		assertTrue(afterReconcileInsert.contains("# keep beta"), afterReconcileInsert);
		byte[] onceInsert = doc.text();
		doc.reconcile(insertModel, ReconcilePolicy.INSERT_ONLY);
		assertArrayEquals(onceInsert, doc.text());

		// reconcile SYNC edits element 0 in place, drops element 2, and preserves comments on kept elements
		TomlValue.Table syncModel = TomlValue.table().put("servers", TomlValue.array(
				TomlValue.table().put("host", TomlValue.str("a")).put("port", TomlValue.integer(8081)),
				TomlValue.table().put("host", TomlValue.str("b")).put("port", TomlValue.integer(443))));
		doc.reconcile(syncModel, ReconcilePolicy.SYNC);
		assertFidelity(doc);
		String afterSync = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(afterSync.contains("# updated servers"), afterSync);
		assertTrue(afterSync.contains("# keep alpha"), afterSync);
		assertTrue(afterSync.contains("# keep beta"), afterSync);
		assertEquals(syncModel, doc.tree());
		byte[] onceSync = doc.text();
		doc.reconcile(syncModel, ReconcilePolicy.SYNC);
		assertArrayEquals(onceSync, doc.text());

		// Removing down to empty converts cleanly to servers = [] preserving header comment
		doc.arrayRemove(ConfigPath.of("servers"), 1);
		doc.arrayRemove(ConfigPath.of("servers"), 0);
		assertFidelity(doc);
		assertTrue(doc.tree().getArray("servers").orElseThrow().isEmpty());
		assertEquals(Optional.of("updated servers"), doc.attachedComment(ConfigPath.of("servers")));
	}

	@Test
	void inlineTableInsertPreservesToml100SingleLineAndMultiline110Comments() {
		// Single-line inline table stays TOML 1.0.0 single-line even when a comment is supplied
		Document doc = TomlEdit.parse("t = { a = 1 }\n".getBytes(StandardCharsets.UTF_8)).document();
		doc.insertMember(ConfigPath.of("t"), "b", TomlValue.integer(2), "omitted for 1.0.0 compat");
		assertFidelity(doc);
		assertEquals("t = { a = 1, b = 2 }\n", new String(doc.text(), StandardCharsets.UTF_8));
		assertEquals(Optional.empty(), doc.attachedComment(ConfigPath.of("t", "b")));

		// Already-multiline TOML 1.1.0 inline table preserves multiline layout and attaches comment
		Document doc2 = TomlEdit.parse("t = {\n  a = 1,\n}\n".getBytes(StandardCharsets.UTF_8)).document();
		doc2.insertMember(ConfigPath.of("t"), "b", TomlValue.integer(2), "comment for b");
		assertFidelity(doc2);
		assertEquals(Optional.of("comment for b"), doc2.attachedComment(ConfigPath.of("t", "b")));
		assertEquals(Optional.of(2L), doc2.tree().getTable("t").orElseThrow().getLong("b"));
	}

	@Test
	void renamePreservesKeyOrderVerticalArraysAndInnerTableComments() {
		// Same-parent vertical array rename preserves position, literal quotes, and element comments
		String arrSrc = "old = [\n  # keep me\n  'mods/*.jar', # inline\n]\nsecond = 2\n";
		Document doc = TomlEdit.parse(arrSrc.getBytes(StandardCharsets.UTF_8)).document();
		doc.rename(ConfigPath.of("old"), ConfigPath.of("renamed"));
		assertFidelity(doc);
		assertEquals("renamed = [\n  # keep me\n  'mods/*.jar', # inline\n]\nsecond = 2\n",
				new String(doc.text(), StandardCharsets.UTF_8));

		// Cross-section array move carries vertical array formatting and element comments
		String moveSrc = "[a]\nold = [\n  # keep me\n  'mods/*.jar',\n]\n\n[b]\nx = 1\n";
		Document docMove = TomlEdit.parse(moveSrc.getBytes(StandardCharsets.UTF_8)).document();
		docMove.rename(ConfigPath.of("a", "old"), ConfigPath.of("b", "moved"));
		assertFidelity(docMove);
		String movedOut = new String(docMove.text(), StandardCharsets.UTF_8);
		assertTrue(movedOut.contains("# keep me\n  'mods/*.jar',\n]"), movedOut);
		assertFalse(docMove.tree().getTable("a").orElseThrow().containsKey("old"));
		assertEquals(TomlValue.array(TomlValue.str("mods/*.jar")),
				docMove.tree().getTable("b").orElseThrow().getArray("moved").orElseThrow());

		// Table & sub-table rename preserves all inner comments, inline notes, and formatting
		String tblSrc = "# header doc\n[old]\n# precious comment\nport = 0x63dd # hex port\n\n[old.sub]\n# sub comment\nflag = true\n";
		Document docTbl = TomlEdit.parse(tblSrc.getBytes(StandardCharsets.UTF_8)).document();
		docTbl.rename(ConfigPath.of("old"), ConfigPath.of("renamed"));
		assertFidelity(docTbl);
		String tblOut = new String(docTbl.text(), StandardCharsets.UTF_8);
		assertEquals("# header doc\n[renamed]\n# precious comment\nport = 0x63dd # hex port\n\n[renamed.sub]\n# sub comment\nflag = true\n", tblOut);

		// Array-of-tables rename preserves all elements and inner sub-sections
		String aotSrc = "# list doc\n[[old]]\n# item 0\nhost = \"a\"\n\n[old.tls]\nenabled = true\n\n[[old]]\nhost = \"b\"\n";
		Document docAot = TomlEdit.parse(aotSrc.getBytes(StandardCharsets.UTF_8)).document();
		docAot.rename(ConfigPath.of("old"), ConfigPath.of("hosts"));
		assertFidelity(docAot);
		String aotOut = new String(docAot.text(), StandardCharsets.UTF_8);
		assertEquals("# list doc\n[[hosts]]\n# item 0\nhost = \"a\"\n\n[hosts.tls]\nenabled = true\n\n[[hosts]]\nhost = \"b\"\n", aotOut);

		// Cross-parent section rename relocates section after dotted-key parent so TOML stays valid
		String relocSrc = "[old]\n# keep\nk = 1\n\n[p]\nx.a = 2\n";
		Document docReloc = TomlEdit.parse(relocSrc.getBytes(StandardCharsets.UTF_8)).document();
		docReloc.rename(ConfigPath.of("old"), ConfigPath.of("p", "x", "sub"));
		assertFidelity(docReloc);
		String relocOut = new String(docReloc.text(), StandardCharsets.UTF_8);
		assertTrue(relocOut.contains("# keep\nk = 1"), relocOut);
		assertEquals(Optional.of(1L),
				docReloc.tree().getTable("p").orElseThrow().getTable("x").orElseThrow().getTable("sub").orElseThrow().getLong("k"));
	}

	@Test
	void editsThatWouldExceedMaxNestingDepthFailAtomicallyWithApiException() {
		String deep255 = "[".repeat(255) + "]".repeat(255);
		String src = "a = " + deep255 + "\nt = { x = 1 }\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		byte[] before = doc.text();

		// Moving a 255-deep array into an inline table would reach depth 256 -> must throw TomlEditException atomically
		assertThrows(TomlEditException.class, () -> doc.rename(ConfigPath.of("a"), ConfigPath.of("t", "moved")));
		assertArrayEquals(before, doc.text());
		assertFidelity(doc);

		// Inserting a 255-deep array into an existing array (depth 256) -> atomic TomlEditException
		TomlValue.Array arr255 = TomlValue.array();
		TomlValue.Array cur = arr255;
		for (int i = 1; i < 255; i++) {
			TomlValue.Array next = TomlValue.array();
			cur.add(next);
			cur = next;
		}
		Document listDoc = TomlEdit.parse("list = []\n".getBytes(StandardCharsets.UTF_8)).document();
		byte[] listBefore = listDoc.text();
		assertThrows(TomlEditException.class, () -> listDoc.arrayInsert(ConfigPath.of("list"), 0, arr255));
		assertArrayEquals(listBefore, listDoc.text());
		assertFidelity(listDoc);

		// Setting a 256-deep array directly -> atomic TomlEditException (not leaked ParseFailure)
		TomlValue.Array arr256 = TomlValue.array(arr255);
		assertThrows(TomlEditException.class, () -> listDoc.set(ConfigPath.of("list"), arr256));
		assertArrayEquals(listBefore, listDoc.text());

		// Cyclic tables and arrays fail fast with TomlEditException before mutating document
		TomlValue.Table cyclicTable = TomlValue.table();
		cyclicTable.put("loop", cyclicTable);
		Document secDoc = TomlEdit.parse("[sec]\nx = 1\n".getBytes(StandardCharsets.UTF_8)).document();
		byte[] secBefore = secDoc.text();
		assertThrows(TomlEditException.class, () -> secDoc.insertMember(ConfigPath.root(), "bad", cyclicTable, null));
		assertThrows(TomlEditException.class, () -> secDoc.ensure(ConfigPath.of("bad"), cyclicTable, null));
		assertThrows(TomlEditException.class, () -> secDoc.set(ConfigPath.of("sec"), cyclicTable));
		assertThrows(TomlEditException.class, () -> secDoc.reconcile(cyclicTable, ReconcilePolicy.SYNC));
		assertArrayEquals(secBefore, secDoc.text());
		assertFidelity(secDoc);
	}

	@Test
	void reconcileSyncOnArrayOfTablesWithDisjointSchemasConvergesAndIsIdempotent() {
		String src = "[[arr]]\na.b.c = 3\na.b.d = 4\n\n[[arr]]\nk = 1\n";
		Document doc = TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
		TomlValue.Table item = TomlValue.table().put("k", TomlValue.str("updated"));
		TomlValue.Table model = TomlValue.table().put("arr", TomlValue.array(item, item));

		doc.reconcile(model, ReconcilePolicy.SYNC);
		assertFidelity(doc);
		assertEquals(model, doc.tree());

		byte[] once = doc.text();
		doc.reconcile(model, ReconcilePolicy.SYNC);
		assertArrayEquals(once, doc.text());
	}

	@Test
	void renameDottedTableIntoImplicitSuperTableMaterializesSectionHeader() {
		// Under an explicit [tbl] + implicit super-table [tbl.a.rn_1.few.dots]
		String src1 = "top.key = 1\n\n[tbl]\na.b.c = 42.666\n\n[tbl.a.rn_1.few.dots]\npolka.dot = \"again?\"\n";
		Document doc1 = TomlEdit.parse(src1.getBytes(StandardCharsets.UTF_8)).document();
		doc1.rename(ConfigPath.of("top"), ConfigPath.of("tbl", "a", "rn_1", "few", "rn_0"));
		assertFidelity(doc1);
		assertEquals(Optional.of(1L), doc1.tree()
				.getTable("tbl").orElseThrow()
				.getTable("a").orElseThrow()
				.getTable("rn_1").orElseThrow()
				.getTable("few").orElseThrow()
				.getTable("rn_0").orElseThrow()
				.getLong("key"));

		// Under an [[array-of-tables]] element's implicit super-table (previously threw ClassCastException in Cst.toTable)
		String src2 = "top.key = 1\n\n[[arr]]\nx = 1\n\n[arr.sub.deep]\ny = 2\n";
		Document doc2 = TomlEdit.parse(src2.getBytes(StandardCharsets.UTF_8)).document();
		doc2.rename(ConfigPath.of("top"), ConfigPath.of("arr", 0, "sub", "rn_0"));
		assertFidelity(doc2);
		TomlValue.Table arr0 = (TomlValue.Table) doc2.tree().getArray("arr").orElseThrow().get(0);
		assertEquals(Optional.of(1L), arr0.getTable("sub").orElseThrow().getTable("rn_0").orElseThrow().getLong("key"));
		assertEquals(Optional.of(2L), arr0.getTable("sub").orElseThrow().getTable("deep").orElseThrow().getLong("y"));
	}

	@Test
	void ensureMaterializesMissingAncestorsWithoutEmptyIntermediateSections() {
		Document scalar = TomlEdit.parse(new byte[0]).document();
		scalar.ensure(ConfigPath.of("groups", "a", "selection"), TomlValue.integer(1), "note");
		assertEquals("[groups.a]\n# note\nselection = 1\n", new String(scalar.text(), StandardCharsets.UTF_8));
		assertEquals(Optional.of(1L), scalar.tree()
				.getTable("groups").orElseThrow()
				.getTable("a").orElseThrow()
				.getLong("selection"));

		Document table = TomlEdit.parse(new byte[0]).document();
		table.ensure(ConfigPath.of("groups", "a"), TomlValue.table().put("selection", TomlValue.str("X")), "group header");
		assertEquals("# group header\n[groups.a]\nselection = \"X\"\n", new String(table.text(), StandardCharsets.UTF_8));

		Document nested = TomlEdit.parse(new byte[0]).document();
		nested.ensure(ConfigPath.of("groups", "a"),
				TomlValue.table().put("sub", TomlValue.table().put("x", TomlValue.integer(1))), "group header");
		assertEquals("# group header\n[groups.a]\n\n[groups.a.sub]\nx = 1\n", new String(nested.text(), StandardCharsets.UTF_8));

		// A non-table ancestor still fails atomically.
		Document conflict = TomlEdit.parse("a = 1\n".getBytes(StandardCharsets.UTF_8)).document();
		byte[] before = conflict.text();
		assertThrows(TomlEditException.class, () -> conflict.ensure(ConfigPath.of("a", "b"), TomlValue.integer(2), null));
		assertArrayEquals(before, conflict.text());
	}

	@Test
	void stringParseEmptyDocumentHasReaderAndAtomicTransactionsWorkCleanly() {
		// TomlEdit.parse(String) succeeds on valid TOML and reports exact position on unpaired surrogates
		Document parsed = TomlEdit.parse("a = 1\n[sec]\nb = 2\n").document();
		assertTrue(parsed.has(ConfigPath.of("a")));
		assertTrue(parsed.has(ConfigPath.of("sec", "b")));
		assertFalse(parsed.has(ConfigPath.of("sec", "missing")));
		assertEquals(1, parsed.reader().requireInt("a"));

		ParseResult badSurrogate = TomlEdit.parse("a = 1\nb = \"\uD800\"\n");
		assertFalse(badSurrogate.isOk());
		assertEquals(ErrorKind.INVALID_UTF8, badSurrogate.error().kind());
		assertEquals(2, badSurrogate.error().line());
		assertEquals(6, badSurrogate.error().column());

		// Document.empty()
		Document empty = Document.empty();
		assertEquals(0, empty.text().length);
		assertTrue(empty.tree().isEmpty());

		// Multi-step atomic transaction commits all steps together and exposes intermediate text()
		Document tx = TomlEdit.parse("old = 1\nkeep = 2\n").document();
		tx.atomic(d -> {
			d.rename(ConfigPath.of("old"), ConfigPath.of("renamed"));
			assertTrue(new String(d.text(), StandardCharsets.UTF_8).contains("renamed = 1"));
			d.ensure(ConfigPath.of("added"), TomlValue.bool(true), "new option");
		});
		assertFidelity(tx);
		assertEquals(Optional.of(1L), tx.tree().getLong("renamed"));
		assertEquals(Optional.of(true), tx.tree().getBoolean("added"));

		// Atomic transaction rolls back ALL earlier steps when a later step fails
		byte[] beforeFail = tx.text();
		assertThrows(TomlEditException.class, () -> tx.atomic(d -> {
			d.set(ConfigPath.of("keep"), TomlValue.integer(999));
			d.ensure(ConfigPath.of("extra"), TomlValue.integer(5), null);
			d.set(ConfigPath.of("does-not-exist"), TomlValue.integer(0));
		}));
		assertArrayEquals(beforeFail, tx.text());
		assertFidelity(tx);

		// Indexed paths count only key segments toward MAX_DEPTH (exact 255 keys under [[a]] is valid)
		Document aot = TomlEdit.parse("[[a]]\nk = 1\n").document();
		TomlValue.Table depth253 = TomlValue.table();
		TomlValue.Table cur = depth253;
		for (int i = 0; i < TomlParser.MAX_DEPTH - 2; i++) {
			TomlValue.Table next = TomlValue.table();
			cur.put("n", next);
			cur = next;
		}
		aot.insertMember(ConfigPath.of("a", 0), "sub", depth253, null);
		assertFidelity(aot);
	}

	@Test
	void lcsTrimsCommonPrefixAndSuffixOnLargeArraysAndPreservesComments() {
		StringBuilder sb = new StringBuilder("items = [\n");
		TomlValue.Array modelArr = TomlValue.array();
		for (int i = 0; i < 1500; i++) {
			if (i == 10) sb.append("  # keep early\n");
			if (i == 1490) sb.append("  # keep late\n");
			sb.append("  \"v").append(i).append("\",\n");
			if (i == 750) modelArr.add(TomlValue.str("inserted-mid"));
			modelArr.add(TomlValue.str("v" + i));
		}
		sb.append("]\n");
		Document doc = TomlEdit.parse(sb.toString()).document();
		doc.reconcile(TomlValue.table().put("items", modelArr), ReconcilePolicy.SYNC);
		assertFidelity(doc);
		String out = new String(doc.text(), StandardCharsets.UTF_8);
		assertTrue(out.contains("# keep early\n  \"v10\",\n"));
		assertTrue(out.contains("# keep late\n  \"v1490\",\n"));
		assertTrue(out.contains("  \"inserted-mid\",\n"));
		assertEquals(1501, doc.tree().getArray("items").orElseThrow().size());
	}

	@Test
	void arrayBoundsThrowWithPathErrorRollsBackAtomicAndSurrogateOffsetHandlesCrAndSupplementaryChars() {
		Document doc = TomlEdit.parse("arr = [1, 2]\nkeep = true\n").document();
		TomlEditException insErr = assertThrows(TomlEditException.class,
				() -> doc.arrayInsert(ConfigPath.of("arr"), 5, TomlValue.integer(3)));
		assertEquals(ConfigPath.of("arr"), insErr.path());
		TomlEditException remErr = assertThrows(TomlEditException.class,
				() -> doc.arrayRemove(ConfigPath.of("arr"), 5));
		assertEquals(ConfigPath.of("arr"), remErr.path());

		byte[] beforeError = doc.text();
		assertThrows(AssertionError.class, () -> doc.atomic(d -> {
			d.set(ConfigPath.of("keep"), TomlValue.bool(false));
			throw new AssertionError("boom");
		}));
		assertArrayEquals(beforeError, doc.text());
		assertFidelity(doc);

		ParseResult surrogate = TomlEdit.parse("a = \"\uD83D\uDE80\"\r\nb = 1\rc = \"\uD800\"\n");
		assertFalse(surrogate.isOk());
		assertEquals(ErrorKind.INVALID_UTF8, surrogate.error().kind());
		assertEquals(3, surrogate.error().line());
		assertEquals(6, surrogate.error().column());
		assertEquals(23, surrogate.error().byteOffset());

		ParseResult leadingLow = TomlEdit.parse("\uDC00");
		assertFalse(leadingLow.isOk());
		assertEquals(1, leadingLow.error().line());
		assertEquals(1, leadingLow.error().column());
		assertEquals(0, leadingLow.error().byteOffset());
	}
}
