package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

/** Verifies CST comment ownership, depth bounds, and exact error positions for Step 5 readiness. */
class CstOwnershipTest {

	@Test
	void sectionAndEntryOwnTheirAttachedComments() {
		String src = """
				# file banner

				# doc for a
				a = 1

				# doc for sec1
				[sec1]
				# doc for x
				x = 10

				# doc for sec2
				[sec2]
				y = 20
				""";
		byte[] bytes = src.getBytes(StandardCharsets.UTF_8);
		Document doc = TomlEdit.parse(bytes).document();
		assertArrayEquals(bytes, Cst.render(doc.cst()));

		// Root banner stays unowned TriviaLine because of the blank line; # doc for a belongs to entry a
		Cst.Entry entryA = (Cst.Entry) doc.cst().rootItems.stream().filter(i -> i instanceof Cst.Entry).findFirst().orElseThrow();
		assertEquals(1, entryA.leadingComments.size());

		// # doc for sec1 belongs to sec1, not rootItems
		Cst.Section sec1 = doc.cst().sections.get(0);
		assertEquals(1, sec1.leadingComments.size());
		// # doc for sec2 belongs to sec2, not sec1.items
		Cst.Section sec2 = doc.cst().sections.get(1);
		assertEquals(1, sec2.leadingComments.size());
		assertTrue(sec1.items.stream().noneMatch(i -> i instanceof Cst.TriviaLine tl && tl.tokens.stream().anyMatch(t -> t.kind() == Cst.TokKind.COMMENT)));
	}

	@Test
	void arrayItemOwnsItsSameLineTrailingComment() {
		String src = """
				arr = [
				  "a", # comment for a
				  # comment for b
				  "b",
				]
				""";
		byte[] bytes = src.getBytes(StandardCharsets.UTF_8);
		Document doc = TomlEdit.parse(bytes).document();
		assertArrayEquals(bytes, Cst.render(doc.cst()));

		Cst.Entry entry = (Cst.Entry) doc.cst().rootItems.get(0);
		Cst.Arr arr = (Cst.Arr) entry.value;
		assertEquals(2, arr.items.size());
		// Item 0 owns "# comment for a" in trailingSameLineTrivia
		assertTrue(arr.items.get(0).trailingSameLineTrivia.stream().anyMatch(t -> t.kind() == Cst.TokKind.COMMENT));
		// Item 1 owns "# comment for b" in leadingTrivia, NOT "# comment for a"
		long bComments = arr.items.get(1).leadingTrivia.stream().filter(t -> t.kind() == Cst.TokKind.COMMENT).count();
		assertEquals(1, bComments);
	}

	@Test
	void deepDottedKeysHitNestingOverflow() {
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < 260; i++) {
			if (i > 0) sb.append('.');
			sb.append('a');
		}
		sb.append(" = 1\n");
		ParseResult res = TomlEdit.parse(sb.toString().getBytes(StandardCharsets.UTF_8));
		assertFalse(res.isOk());
		assertEquals(ErrorKind.NESTING_OVERFLOW, res.error().kind());
	}

	@Test
	void controlCharInLiteralStringReportsExactColumnAndOffset() {
		byte[] bytes = "a = 'x\u0001y'\n".getBytes(StandardCharsets.UTF_8);
		ParseResult res = TomlEdit.parse(bytes);
		assertFalse(res.isOk());
		assertEquals(ErrorKind.CONTROL_CHARACTER, res.error().kind());
		assertEquals(1, res.error().line());
		assertEquals(7, res.error().column());
		assertEquals(6, res.error().byteOffset());
	}

	@Test
	void bomDoesNotShiftFirstLineColumn() {
		byte[] bytes = "\uFEFFa = @\n".getBytes(StandardCharsets.UTF_8);
		ParseResult res = TomlEdit.parse(bytes);
		assertFalse(res.isOk());
		assertEquals(1, res.error().line());
		assertEquals(5, res.error().column());
	}
}
