package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

/**
 * Property tests verifying INV-1 through INV-6 over randomized TOML documents and random
 * operation sequences (including CRLF, BOM, vertical/inline arrays, inline tables, dotted keys,
 * and nested sections).
 */
class EditPropertyTest {

	@Test
	void randomOperationSequencesPreserveInvariantsAndIdempotence() {
		String[] seeds = {
				// 1. AutoModpack-like CRLF with BOM and vertical arrays
				"\uFEFF# banner\r\nmodpack-host = true # keep\r\nbind-port = 25565\r\n\r\n[modpack]\r\nname = \"Pack\"\r\n\r\n[modpack.General.main]\r\n# doc\r\nfrom-server = [\r\n  # mods\r\n  \"mods/*.jar\", # inline\r\n  \"kubejs/**\",\r\n]\r\n",
				// 2. Dotted keys, inline tables (including dotted keys inside inline tables), mixed arrays
				"a.b = 1\na.c = 2\ninline = { x = 10, y.z = 20 }\nlist = [1, 2, 3]\nempty = []\n",
				// 3. Array of tables (with dotted keys & sub-sections) and empty sections
				"title = \"demo\"\n\n# servers\n[[servers]]\nhost = \"a\"\nport = 80\ndot.k = 1\n\n[[servers]]\nhost = \"b\"\nport = 443\n\n[empty]\n",
				// 4. Empty document
				"",
				// 5. Comment-only document without trailing newline
				"# just a comment"
		};

		Random rng = new Random(0xE017_5001L);
		for (int s = 0; s < seeds.length; s++) {
			for (int trial = 0; trial < 20; trial++) {
				int seedIdx = s;
				int trialIdx = trial;
				Document doc = TomlEdit.parse(seeds[s].getBytes(StandardCharsets.UTF_8)).document();
				for (int step = 0; step < 12; step++) {
					int stepIdx = step;
					applyRandomOp(doc, rng, seedIdx, trialIdx, stepIdx);
					assertInvariants(doc, seedIdx, trialIdx, stepIdx);
				}
			}
		}
	}

	private static void applyRandomOp(Document doc, Random rng, int s, int t, int step) {
		TomlValue.Table tree = doc.tree();
		List<ConfigPath> allPaths = new ArrayList<>();
		List<ConfigPath> tablePaths = new ArrayList<>();
		List<ConfigPath> arrayPaths = new ArrayList<>();
		tablePaths.add(ConfigPath.root());
		collectPaths(tree, ConfigPath.root(), allPaths, tablePaths, arrayPaths);

		int op = rng.nextInt(9);
		switch (op) {
			case 0 -> { // set existing path + idempotence check
				if (allPaths.isEmpty()) return;
				ConfigPath target = allPaths.get(rng.nextInt(allPaths.size()));
				TomlValue val = randomScalarOrArray(rng);
				doc.set(target, val);
				byte[] once = doc.text();
				doc.set(target, val);
				assertArrayEquals(once, doc.text(), () -> "set not idempotent at " + target + " (s=" + s + ",t=" + t + ",step=" + step + ")");
			}
			case 1 -> { // arrayInsert (including [[array-of-tables]])
				if (arrayPaths.isEmpty()) return;
				ConfigPath arrPath = arrayPaths.get(rng.nextInt(arrayPaths.size()));
				TomlValue.Array arr = (TomlValue.Array) CstNavigator.valueAt(tree, arrPath);
				if (arr == null) return;
				int idx = rng.nextInt(arr.size() + 1);
				TomlValue elem = isArrayOfTables(arr) && rng.nextBoolean()
						? TomlValue.table().put("host", randomScalar(rng)).put("port", TomlValue.integer(rng.nextInt(1000)))
						: randomScalar(rng);
				doc.arrayInsert(arrPath, idx, elem);
			}
			case 2 -> { // arrayRemove (including [[array-of-tables]])
				if (arrayPaths.isEmpty()) return;
				ConfigPath arrPath = arrayPaths.get(rng.nextInt(arrayPaths.size()));
				TomlValue.Array arr = (TomlValue.Array) CstNavigator.valueAt(tree, arrPath);
				if (arr == null || arr.isEmpty()) return;
				int idx = rng.nextInt(arr.size());
				doc.arrayRemove(arrPath, idx);
			}
			case 3 -> { // ensure + idempotence
				ConfigPath parent = tablePaths.get(rng.nextInt(tablePaths.size()));
				// Avoid ensuring inside an inline table parent when adding a subtable
				ConfigPath target = parent.appended("k" + rng.nextInt(6));
				TomlValue val = randomScalarOrArray(rng);
				String comment = rng.nextBoolean() ? "doc for " + target.last() : null;
				doc.ensure(target, val, comment);
				byte[] once = doc.text();
				doc.ensure(target, val, comment);
				assertArrayEquals(once, doc.text(), () -> "ensure not idempotent at " + target);
			}
			case 4 -> { // rename (same-parent and cross-parent) + idempotence
				List<ConfigPath> memberPaths = allPaths.stream().filter(p -> p.last() instanceof ConfigPath.Segment.Key).toList();
				if (memberPaths.isEmpty()) return;
				ConfigPath from = memberPaths.get(rng.nextInt(memberPaths.size()));
				ConfigPath toParent = rng.nextBoolean() ? from.parent() : tablePaths.get(rng.nextInt(tablePaths.size()));
				ConfigPath to = toParent.appended("r" + rng.nextInt(6));
				if (to.startsWith(from) || from.startsWith(to) || from.equals(to)) return;
				doc.rename(from, to);
				byte[] once = doc.text();
				doc.rename(from, to);
				assertArrayEquals(once, doc.text(), () -> "rename not idempotent " + from + " -> " + to);
			}
			case 5 -> { // remove + idempotence
				List<ConfigPath> memberPaths = allPaths.stream().filter(p -> p.last() instanceof ConfigPath.Segment.Key).toList();
				if (memberPaths.isEmpty()) return;
				ConfigPath target = memberPaths.get(rng.nextInt(memberPaths.size()));
				doc.remove(target);
				byte[] once = doc.text();
				doc.remove(target);
				assertArrayEquals(once, doc.text(), () -> "remove not idempotent at " + target);
			}
			case 6 -> { // setComment + idempotence (entries, sections, and [[array-of-tables]])
				List<ConfigPath> memberPaths = allPaths.stream().filter(p -> p.last() instanceof ConfigPath.Segment.Key).toList();
				if (memberPaths.isEmpty()) return;
				ConfigPath target = memberPaths.get(rng.nextInt(memberPaths.size()));
				CstNavigator.Target resolved = CstNavigator.resolve(doc.cst(), target);
				if (!(resolved instanceof CstNavigator.EntryTarget
						|| resolved instanceof CstNavigator.SectionTarget
						|| resolved instanceof CstNavigator.ArrayOfTablesTarget)) return;
				String comment = rng.nextBoolean() ? "note " + rng.nextInt(10) : null;
				doc.setComment(target, comment);
				byte[] once = doc.text();
				doc.setComment(target, comment);
				assertArrayEquals(once, doc.text(), () -> "setComment not idempotent at " + target);
			}
			case 7 -> { // reconcile SYNC + idempotence
				TomlValue.Table model = mutateTableCopy(doc.tree(), rng);
				doc.reconcile(model, ReconcilePolicy.SYNC);
				byte[] once = doc.text();
				doc.reconcile(model, ReconcilePolicy.SYNC);
				assertArrayEquals(once, doc.text(), "reconcile SYNC not idempotent");
			}
			default -> { // reconcile INSERT_ONLY + idempotence
				TomlValue.Table model = mutateTableCopy(doc.tree(), rng);
				doc.reconcile(model, ReconcilePolicy.INSERT_ONLY);
				byte[] once = doc.text();
				doc.reconcile(model, ReconcilePolicy.INSERT_ONLY);
				assertArrayEquals(once, doc.text(), "reconcile INSERT_ONLY not idempotent");
			}
		}
	}

	private static void assertInvariants(Document doc, int s, int t, int step) {
		byte[] bytes = doc.text();
		ParseResult reparsed = TomlEdit.parse(bytes);
		assertTrue(reparsed.isOk(), () -> "INV-6 reparse failed (s=" + s + ",t=" + t + ",step=" + step + "): "
				+ reparsed.error() + "\n--- DOC ---\n" + new String(bytes, StandardCharsets.UTF_8));
		assertEquals(doc.tree(), reparsed.document().tree(), () -> "INV-6 tree mismatch (s=" + s + ",t=" + t + ",step=" + step + ")");
		assertArrayEquals(bytes, reparsed.document().text(), () -> "INV-6 byte mismatch");
	}

	private static void collectPaths(TomlValue.Table table, ConfigPath base,
			List<ConfigPath> all, List<ConfigPath> tables, List<ConfigPath> arrays) {
		for (var e : table.members().entrySet()) {
			ConfigPath p = base.appended(e.getKey());
			all.add(p);
			if (e.getValue() instanceof TomlValue.Table sub) {
				tables.add(p);
				collectPaths(sub, p, all, tables, arrays);
			} else if (e.getValue() instanceof TomlValue.Array arr) {
				arrays.add(p);
				for (int i = 0; i < arr.size(); i++) {
					if (arr.get(i) instanceof TomlValue.Table elemTbl) {
						ConfigPath ep = p.appended(i);
						tables.add(ep);
						collectPaths(elemTbl, ep, all, tables, arrays);
					}
				}
			}
		}
	}

	private static TomlValue.Table mutateTableCopy(TomlValue.Table tbl, Random rng) {
		TomlValue.Table copy = TomlValue.table();
		for (var e : tbl.members().entrySet()) {
			TomlValue v = e.getValue();
			if (v instanceof TomlValue.Table sub) {
				copy.put(e.getKey(), mutateTableCopy(sub, rng));
			} else if (v instanceof TomlValue.Array arr) {
				TomlValue.Array next = TomlValue.array();
				boolean aot = isArrayOfTables(arr);
				for (TomlValue item : arr.elements()) {
					if (rng.nextInt(3) != 0) {
						next.add(aot && item instanceof TomlValue.Table t && rng.nextBoolean() ? mutateTableCopy(t, rng) : item);
					}
				}
				if (rng.nextBoolean()) {
					next.add(aot
							? TomlValue.table().put("host", randomScalar(rng)).put("port", TomlValue.integer(rng.nextInt(1000)))
							: randomScalar(rng));
				}
				copy.put(e.getKey(), next);
			} else if (rng.nextInt(3) == 0) {
				copy.put(e.getKey(), randomScalar(rng));
			} else {
				copy.put(e.getKey(), v);
			}
		}
		return copy;
	}

	private static boolean isArrayOfTables(TomlValue.Array arr) {
		if (arr.isEmpty()) return false;
		for (int i = 0; i < arr.size(); i++) {
			if (!(arr.get(i) instanceof TomlValue.Table)) return false;
		}
		return true;
	}

	private static TomlValue randomScalar(Random rng) {
		return switch (rng.nextInt(4)) {
			case 0 -> TomlValue.str(new String[] {"mods/*.jar", "C:\\tmp\\x", "hello", "val-" + rng.nextInt(5)}[rng.nextInt(4)]);
			case 1 -> TomlValue.integer(rng.nextInt(100) - 20);
			case 2 -> TomlValue.bool(rng.nextBoolean());
			default -> TomlValue.floating(rng.nextInt(20) * 0.5);
		};
	}

	private static TomlValue randomScalarOrArray(Random rng) {
		if (rng.nextInt(4) == 0) {
			TomlValue.Array arr = TomlValue.array();
			int n = rng.nextInt(3);
			for (int i = 0; i < n; i++) arr.add(randomScalar(rng));
			return arr;
		}
		return randomScalar(rng);
	}
}
