package pl.skidam.tomledit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Byte-level mutation and random edit-sequence fuzzer for TOML 1.1.0 parsing, canonical writing,
 * and surgical CST editing (INV-1 through INV-6).
 */
public final class FuzzMain {
	private static final Path SUITE_DIR = Path.of("src/test/resources/toml-test");

	private FuzzMain() {}

	public static void main(String[] args) throws IOException {
		long seed = Long.parseLong(System.getProperty("tomledit.seed", "0"));
		int iters = Integer.parseInt(System.getProperty("tomledit.iters", "50000"));
		runFuzz(seed, iters);
		System.out.println("Fuzz passed: " + iters + " iterations (seed=" + seed + ")");
	}

	static void runFuzz(long seed, int iters) throws IOException {
		List<byte[]> corpus = loadCorpus();
		if (corpus.size() < 100) {
			throw new AssertionError("Fuzz corpus too small (" + corpus.size() + "): missing toml-test manifest?");
		}
		Random rng = new Random(seed);
		int parsedOk = 0;
		int editOps = 0;

		for (int i = 0; i < iters; i++) {
			byte[] base = corpus.get(rng.nextInt(corpus.size()));
			byte[] mutated = (i % 5 == 0) ? base : mutate(base, rng);

			ParseResult res;
			try {
				res = TomlEdit.parse(mutated);
			} catch (Throwable t) {
				throw new AssertionError("Parser threw uncaught exception at iter " + i + " (seed=" + seed + "): "
						+ preview(mutated), t);
			}

			if (!res.isOk()) {
				ParseError err = res.error();
				if (err.line() < 1 || err.column() < 1 || err.byteOffset() < 0 || err.byteOffset() > mutated.length) {
					throw new AssertionError("Invalid ParseError bounds at iter " + i + ": " + err);
				}
				continue;
			}

			parsedOk++;
			Document doc = res.document();
			if (!Arrays.equals(mutated, Cst.render(doc.cst()))) {
				throw new AssertionError("Byte-exact CST tiling failed at iter " + i + ": " + preview(mutated));
			}

			// Canonical round-trip check (INV-4)
			TomlValue.Table tree = doc.tree();
			byte[] canon = TomlEdit.canonical(tree);
			ParseResult canonParsed = TomlEdit.parse(canon);
			if (!canonParsed.isOk()) {
				throw new AssertionError("Canonical output failed to parse at iter " + i + ": " + canonParsed.error()
						+ "\n" + new String(canon, StandardCharsets.UTF_8));
			}
			if (!tree.equals(canonParsed.document().tree())) {
				throw new AssertionError("Canonical round-trip tree mismatch at iter " + i);
			}

			if (parsedOk % 4 == 0) {
				editOps += runEditBurst(doc, rng, i, seed);
			}
		}
		if (parsedOk == 0 || editOps == 0) {
			throw new AssertionError("Fuzz exercised too few valid documents (parsedOk=" + parsedOk + ", editOps=" + editOps + ")");
		}
	}

	private static int runEditBurst(Document doc, Random rng, int iter, long seed) {
		int ops = 0;
		for (int step = 0; step < 5; step++) {
			byte[] beforeBytes = doc.text();
			TomlValue.Table beforeTree = doc.tree();
			List<ConfigPath> memberPaths = new ArrayList<>();
			List<ConfigPath> tablePaths = new ArrayList<>();
			List<ConfigPath> arrayPaths = new ArrayList<>();
			tablePaths.add(ConfigPath.root());
			collectPaths(beforeTree, ConfigPath.root(), memberPaths, tablePaths, arrayPaths);

			int op = rng.nextInt(10);
			Runnable idempotenceCheck = null;
			try {
				switch (op) {
					case 0 -> { // set + INV-2
						if (memberPaths.isEmpty()) continue;
						ConfigPath p = memberPaths.get(rng.nextInt(memberPaths.size()));
						TomlValue v = randomVal(rng);
						doc.set(p, v);
						if (!v.equals(CstNavigator.valueAt(doc.tree(), p))) {
							throw new AssertionError("INV-2 set value mismatch at " + p);
						}
						idempotenceCheck = () -> doc.set(p, v);
					}
					case 1 -> { // ensure + INV-2
						ConfigPath parent = tablePaths.get(rng.nextInt(tablePaths.size()));
						ConfigPath p = parent.appended("fz_" + rng.nextInt(5));
						TomlValue v = randomVal(rng);
						String c = rng.nextBoolean() ? "fuzz note" : null;
						doc.ensure(p, v, c);
						if (CstNavigator.valueAt(doc.tree(), p) == null) {
							throw new AssertionError("INV-2 ensure did not materialize " + p);
						}
						idempotenceCheck = () -> doc.ensure(p, v, c);
					}
					case 2 -> { // remove + INV-2
						if (memberPaths.isEmpty()) continue;
						ConfigPath p = memberPaths.get(rng.nextInt(memberPaths.size()));
						doc.remove(p);
						if (CstNavigator.valueAt(doc.tree(), p) != null) {
							throw new AssertionError("INV-2 remove left key present at " + p);
						}
						idempotenceCheck = () -> doc.remove(p);
					}
					case 3 -> { // rename (same-parent, root, and nested destinations) + INV-2
						if (memberPaths.isEmpty()) continue;
						ConfigPath from = memberPaths.get(rng.nextInt(memberPaths.size()));
						ConfigPath toParent = switch (rng.nextInt(3)) {
							case 0 -> from.parent();
							case 1 -> ConfigPath.root();
							default -> tablePaths.get(rng.nextInt(tablePaths.size()));
						};
						ConfigPath to = toParent.appended("rn_" + rng.nextInt(5));
						TomlValue prevFrom = CstNavigator.valueAt(beforeTree, from);
						TomlValue prevTo = CstNavigator.valueAt(beforeTree, to);
						doc.rename(from, to);
						if (!from.equals(to)) {
							TomlValue.Table afterTree = doc.tree();
							if (CstNavigator.valueAt(afterTree, from) != null) {
								throw new AssertionError("INV-2 rename left source present: " + from + " -> " + to);
							}
							TomlValue expectedTo = prevTo != null ? prevTo : prevFrom;
							if (!expectedTo.equals(CstNavigator.valueAt(afterTree, to))) {
								throw new AssertionError("INV-2 rename destination mismatch: " + from + " -> " + to);
							}
						}
						idempotenceCheck = () -> doc.rename(from, to);
					}
					case 4 -> { // reconcile with real mutated model
						TomlValue.Table mutatedModel = mutateModel(beforeTree, rng);
						ReconcilePolicy policy = rng.nextBoolean() ? ReconcilePolicy.SYNC : ReconcilePolicy.INSERT_ONLY;
						doc.reconcile(mutatedModel, policy);
						idempotenceCheck = () -> doc.reconcile(mutatedModel, policy);
					}
					case 5 -> { // setComment + attachedComment
						if (memberPaths.isEmpty()) continue;
						ConfigPath p = memberPaths.get(rng.nextInt(memberPaths.size()));
						String c = rng.nextBoolean() ? "c" + rng.nextInt(10) : null;
						doc.setComment(p, c);
						doc.attachedComment(p);
						idempotenceCheck = () -> doc.setComment(p, c);
					}
					case 6 -> { // arrayInsert (scalars and tables, including [[array-of-tables]]) + INV-2
						if (arrayPaths.isEmpty()) continue;
						ConfigPath p = arrayPaths.get(rng.nextInt(arrayPaths.size()));
						TomlValue.Array arr = (TomlValue.Array) CstNavigator.valueAt(beforeTree, p);
						if (arr == null) continue;
						int idx = rng.nextInt(arr.size() + 1);
						TomlValue elem = rng.nextBoolean() ? TomlValue.table().put("k", randomScalar(rng)) : randomScalar(rng);
						doc.arrayInsert(p, idx, elem);
						TomlValue.Array afterArr = (TomlValue.Array) CstNavigator.valueAt(doc.tree(), p);
						if (afterArr == null || afterArr.size() != arr.size() + 1 || !elem.equals(afterArr.get(idx))) {
							throw new AssertionError("INV-2 arrayInsert mismatch at " + p + "[" + idx + "]");
						}
					}
					case 7 -> { // arrayRemove + INV-2
						if (arrayPaths.isEmpty()) continue;
						ConfigPath p = arrayPaths.get(rng.nextInt(arrayPaths.size()));
						TomlValue.Array arr = (TomlValue.Array) CstNavigator.valueAt(beforeTree, p);
						if (arr == null || arr.isEmpty()) continue;
						int idx = rng.nextInt(arr.size());
						doc.arrayRemove(p, idx);
						TomlValue.Array afterArr = (TomlValue.Array) CstNavigator.valueAt(doc.tree(), p);
						if (afterArr == null || afterArr.size() != arr.size() - 1) {
							throw new AssertionError("INV-2 arrayRemove size mismatch at " + p);
						}
					}
					case 8 -> { // insertMember
						ConfigPath parent = tablePaths.get(rng.nextInt(tablePaths.size()));
						String k = "ins_" + rng.nextInt(6);
						doc.insertMember(parent, k, randomVal(rng), rng.nextBoolean() ? "ins doc" : null);
					}
					default -> { // removeMember
						if (memberPaths.isEmpty()) continue;
						ConfigPath p = memberPaths.get(rng.nextInt(memberPaths.size()));
						doc.removeMember(p);
					}
				}
			} catch (TomlEditException expected) {
				// INV-5: failed edit must leave both bytes and semantic tree untouched
				if (!Arrays.equals(beforeBytes, doc.text()) || !beforeTree.equals(doc.tree())) {
					throw new AssertionError("INV-5 atomicity violated at iter " + iter + " (seed=" + seed + ")");
				}
				continue;
			}

			// INV-3: check idempotence outside INV-5 catch so a throw on 2nd call fails clearly
			if (idempotenceCheck != null) {
				byte[] once = doc.text();
				idempotenceCheck.run();
				byte[] twice = doc.text();
				if (!Arrays.equals(once, twice)) {
					throw new AssertionError("INV-3 op " + op + " not idempotent at iter " + iter + " (seed=" + seed + ")\n"
							+ "--- BEFORE ---\n" + new String(beforeBytes, StandardCharsets.UTF_8) + "\n"
							+ "--- ONCE ---\n" + new String(once, StandardCharsets.UTF_8) + "\n"
							+ "--- TWICE ---\n" + new String(twice, StandardCharsets.UTF_8));
				}
			}

			ops++;
			// INV-6: edited document must reparse cleanly to identical tree
			byte[] after = doc.text();
			ParseResult reparsed = TomlEdit.parse(after);
			if (!reparsed.isOk()) {
				throw new AssertionError("INV-6 reparse failed at iter " + iter + " (seed=" + seed + "): "
						+ reparsed.error() + "\n" + new String(after, StandardCharsets.UTF_8));
			}
			if (!doc.tree().equals(reparsed.document().tree())) {
				throw new AssertionError("INV-6 tree mismatch at iter " + iter + " (seed=" + seed + ")\n"
						+ "live:     " + doc.tree() + "\n"
						+ "reparsed: " + reparsed.document().tree() + "\n"
						+ "--- DOC ---\n" + new String(after, StandardCharsets.UTF_8));
			}
		}
		return ops;
	}

	private static TomlValue.Table mutateModel(TomlValue.Table tbl, Random rng) {
		TomlValue.Table copy = TomlValue.table();
		for (var e : tbl.members().entrySet()) {
			TomlValue v = e.getValue();
			if (v instanceof TomlValue.Table sub) {
				copy.put(e.getKey(), mutateModel(sub, rng));
			} else if (v instanceof TomlValue.Array arr) {
				TomlValue.Array next = TomlValue.array();
				boolean aot = !arr.isEmpty() && arr.elements().stream().allMatch(el -> el instanceof TomlValue.Table);
				for (TomlValue item : arr.elements()) {
					if (rng.nextInt(3) != 0) {
						next.add(aot && item instanceof TomlValue.Table t && rng.nextBoolean() ? mutateModel(t, rng) : item);
					}
				}
				if (rng.nextBoolean()) {
					next.add(aot && rng.nextBoolean() ? TomlValue.table().put("k", randomScalar(rng)) : randomScalar(rng));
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

	private static void collectPaths(TomlValue.Table tbl, ConfigPath base,
			List<ConfigPath> members, List<ConfigPath> tables, List<ConfigPath> arrays) {
		for (var e : tbl.members().entrySet()) {
			ConfigPath p = base.appended(e.getKey());
			members.add(p);
			if (e.getValue() instanceof TomlValue.Table sub) {
				tables.add(p);
				collectPaths(sub, p, members, tables, arrays);
			} else if (e.getValue() instanceof TomlValue.Array arr) {
				arrays.add(p);
				for (int i = 0; i < arr.size(); i++) {
					if (arr.get(i) instanceof TomlValue.Table elemTbl) {
						ConfigPath ep = p.appended(i);
						tables.add(ep);
						collectPaths(elemTbl, ep, members, tables, arrays);
					}
				}
			}
		}
	}

	private static TomlValue randomScalar(Random rng) {
		return switch (rng.nextInt(10)) {
			case 0 -> TomlValue.str("mods/*.jar");
			case 1 -> TomlValue.str("C:\\Users\\admin\\pack");
			case 2 -> TomlValue.str("line1\nline2\t\"quoted\"");
			case 3 -> TomlValue.integer(rng.nextBoolean() ? rng.nextInt(100) - 50 : Long.MAX_VALUE);
			case 4 -> TomlValue.bool(rng.nextBoolean());
			case 5 -> {
				int f = rng.nextInt(4);
				yield switch (f) {
					case 0 -> TomlValue.floating(Double.NaN);
					case 1 -> TomlValue.floating(Double.POSITIVE_INFINITY);
					case 2 -> TomlValue.floating(-0.0);
					default -> TomlValue.floating(rng.nextInt(20) * 0.5);
				};
			}
			case 6 -> TomlValue.localDate(LocalDate.of(2025, 12, 18));
			case 7 -> TomlValue.localTime(LocalTime.of(14, 15, 30));
			case 8 -> TomlValue.localDateTime(LocalDateTime.of(2025, 12, 18, 14, 15));
			default -> TomlValue.offsetDateTime(OffsetDateTime.of(2025, 12, 18, 14, 15, 0, 0, ZoneOffset.UTC));
		};
	}

	private static TomlValue randomVal(Random rng) {
		int pick = rng.nextInt(8);
		if (pick == 0) {
			TomlValue.Array arr = TomlValue.array();
			int n = rng.nextInt(3);
			for (int i = 0; i < n; i++) arr.add(randomScalar(rng));
			return arr;
		}
		if (pick == 1) {
			return TomlValue.table().put("x", randomScalar(rng));
		}
		return randomScalar(rng);
	}

	private static List<byte[]> loadCorpus() throws IOException {
		List<byte[]> out = new ArrayList<>();
		out.add("# automodpack\nmodpack-host = true\nbind-port = 25565\n\n[modpack.General.main]\nfrom-server = ['mods/*.jar', 'kubejs/**']\n"
				.getBytes(StandardCharsets.UTF_8));
		out.add("a.b = 1\nt = { x.y = 2 }\n[[arr]]\nk = 1\n\n[[arr]]\nk = 2\n".getBytes(StandardCharsets.UTF_8));
		Path manifest = SUITE_DIR.resolve("files-toml-1.1.0");
		if (Files.isRegularFile(manifest)) {
			for (String rel : Files.readAllLines(manifest, StandardCharsets.UTF_8)) {
				if (rel.startsWith("valid/") && rel.endsWith(".toml")) {
					out.add(Files.readAllBytes(SUITE_DIR.resolve(rel)));
				}
			}
		}
		return out;
	}

	private static byte[] mutate(byte[] src, Random rng) {
		byte[] buf = src.clone();
		int edits = 1 + rng.nextInt(3);
		for (int e = 0; e < edits; e++) {
			int kind = rng.nextInt(5);
			if (kind == 0 && buf.length > 0) {
				buf[rng.nextInt(buf.length)] = randomByte(rng);
			} else if (kind == 1) {
				int idx = rng.nextInt(buf.length + 1);
				byte[] next = new byte[buf.length + 1];
				System.arraycopy(buf, 0, next, 0, idx);
				next[idx] = randomByte(rng);
				System.arraycopy(buf, idx, next, idx + 1, buf.length - idx);
				buf = next;
			} else if (kind == 2 && buf.length > 0) {
				int start = rng.nextInt(buf.length);
				int len = Math.min(1 + rng.nextInt(6), buf.length - start);
				byte[] next = new byte[buf.length - len];
				System.arraycopy(buf, 0, next, 0, start);
				System.arraycopy(buf, start + len, next, start, buf.length - start - len);
				buf = next;
			} else if (kind == 3 && buf.length > 1) {
				// Truncate at random offset
				buf = Arrays.copyOf(buf, rng.nextInt(buf.length));
			} else {
				// Nesting burst around boundary (250..265)
				int depth = 250 + rng.nextInt(16);
				return ("a = " + "[".repeat(depth) + "]".repeat(depth) + "\n").getBytes(StandardCharsets.UTF_8);
			}
		}
		return buf;
	}

	private static byte randomByte(Random rng) {
		byte[] interesting = {'[', ']', '{', '}', '=', '.', ',', '"', '\'', '#', '\\', '\n', '\r', '\t', ' ', 0, (byte) 0xFF, (byte) 0x80, (byte) 0xEF};
		if (rng.nextBoolean()) return interesting[rng.nextInt(interesting.length)];
		return (byte) rng.nextInt(256);
	}

	private static String preview(byte[] bytes) {
		int len = Math.min(bytes.length, 200);
		return new String(bytes, 0, len, StandardCharsets.UTF_8);
	}
}
