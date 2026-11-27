package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class MaterializeTest {

	private static Document doc(String src) {
		return TomlEdit.parse(src.getBytes(StandardCharsets.UTF_8)).document();
	}

	private static String text(Document doc) {
		return new String(doc.text(), StandardCharsets.UTF_8);
	}

	@Test
	void materializesOnlyMissingMembersAndDocumentsInsertedSubtrees() {
		Document doc = doc("[a]\nx = 1 # keep\n");
		TomlValue.Table additions = TomlValue.table()
				.put("x", TomlValue.integer(2))
				.put("y", TomlValue.integer(3))
				.put("sub", TomlValue.table()
						.put("z", TomlValue.integer(4))
						.put("nested", TomlValue.table().put("w", TomlValue.integer(5))));
		Comments comments = Comments.builder()
				.put(ConfigPath.of("a", "y"), "doc y")
				.put(ConfigPath.of("a", "sub"), "doc sub")
				.put(ConfigPath.of("a", "sub", "z"), "doc z")
				.put(ConfigPath.of("a", "sub", "nested"), "doc nested")
				.put(ConfigPath.of("a", "sub", "nested", "w"), "doc w")
				.build();

		doc.atomicEdit(() -> DocumentEditor.materialize(doc.cst(), ConfigPath.of("a"), additions, comments));

		String out = text(doc);
		assertTrue(out.contains("x = 1 # keep"), out);
		assertTrue(out.contains("# doc y\ny = 3"), out);
		assertTrue(out.contains("# doc sub\n[a.sub]"), out);
		assertTrue(out.contains("# doc z\nz = 4"), out);
		assertTrue(out.contains("# doc nested\n[a.sub.nested]"), out);
		assertTrue(out.contains("# doc w\nw = 5"), out);
		assertEquals(TomlValue.integer(1), doc.tree().getTable("a").orElseThrow().get("x"));
	}

	@Test
	void repeatedMaterializationIsIdempotentAndPreservesUserComments() {
		Document doc = doc("[a]\n# user note\ny = 3\n");
		TomlValue.Table additions = TomlValue.table().put("y", TomlValue.integer(3));
		Comments comments = Comments.builder().put(ConfigPath.of("a", "y"), "schema y").build();

		doc.atomicEdit(() -> DocumentEditor.materialize(doc.cst(), ConfigPath.of("a"), additions, comments));
		byte[] once = doc.text();
		doc.atomicEdit(() -> DocumentEditor.materialize(doc.cst(), ConfigPath.of("a"), additions, comments));

		assertTrue(text(doc).contains("# user note\ny = 3"), text(doc));
		assertArrayEquals(once, doc.text());
	}

	@Test
	void materializesMissingPrefixWithSectionCommentsAndRejectsNonTableAncestors() {
		Document empty = doc("");
		Comments comments = Comments.builder()
				.put(ConfigPath.of("outer"), "outer doc")
				.put(ConfigPath.of("outer", "inner"), "inner doc")
				.put(ConfigPath.of("outer", "inner", "k"), "k doc")
				.build();

		empty.atomicEdit(() -> DocumentEditor.materialize(empty.cst(), ConfigPath.of("outer", "inner"),
				TomlValue.table().put("k", TomlValue.integer(1)), comments));
		assertEquals("# outer doc\n[outer]\n\n# inner doc\n[outer.inner]\n# k doc\nk = 1\n", text(empty));

		Document conflict = doc("root = 1\n");
		assertThrows(TomlEditException.class, () -> conflict.atomicEdit(() ->
				DocumentEditor.materialize(conflict.cst(), ConfigPath.of("root"),
						TomlValue.table().put("x", TomlValue.integer(1)), Comments.NONE)));
		assertEquals("root = 1\n", text(conflict));
	}
}
