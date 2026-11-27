package pl.skidam.tomledit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.Test;

class ModelContractTest {

	@Test
	void configPathValidatesSegmentsAndPreservesDots() {
		ConfigPath path = ConfigPath.of("modpack", "v1.2", 0, "from-server");
		assertEquals(4, path.size());
		assertFalse(path.isRoot());
		assertEquals(new ConfigPath.Segment.Key("from-server"), path.last());
		assertEquals(ConfigPath.of("modpack", "v1.2", 0), path.parent());
		assertTrue(path.startsWith(ConfigPath.of("modpack", "v1.2")));
		assertFalse(path.startsWith(ConfigPath.of("modpack", "v1")));
		assertEquals("$.modpack.\"v1.2\"[0].from-server", path.toString());

		assertTrue(ConfigPath.root().isRoot());
		assertEquals(0, ConfigPath.root().size());
		assertThrows(IllegalArgumentException.class, () -> ConfigPath.root().parent());
		assertThrows(IllegalArgumentException.class, () -> ConfigPath.root().last());
		assertThrows(IllegalArgumentException.class, () -> ConfigPath.of());
		assertThrows(IllegalArgumentException.class, () -> ConfigPath.of("a", -1));
		assertThrows(IllegalArgumentException.class, () -> ConfigPath.of("a", 1.5));
		assertThrows(NullPointerException.class, () -> ConfigPath.of("a", (Object) null));
		assertThrows(NullPointerException.class, () -> TomlEdit.parse((byte[]) null));
		assertThrows(NullPointerException.class, () -> TomlEdit.parse((String) null));
	}

	@Test
	void tomlValueEqualityIgnoresNumericAndTemporalLiteralSpelling() {
		TomlValue.Int hex = TomlValue.integer(16, "0x10");
		TomlValue.Int dec = TomlValue.integer(16, "1_6");
		assertEquals(hex, dec);
		assertEquals(hex.hashCode(), dec.hashCode());
		assertEquals("0x10", hex.literal());

		TomlValue.Float f1 = TomlValue.floating(1.5, "1.50");
		TomlValue.Float f2 = TomlValue.floating(1.5, "1.5");
		assertEquals(f1, f2);
		assertEquals(f1.hashCode(), f2.hashCode());

		TomlValue.Float nan1 = TomlValue.floating(Double.NaN, "nan");
		TomlValue.Float nan2 = TomlValue.floating(Double.longBitsToDouble(0x7ff8000000000001L), "+nan");
		assertEquals(nan1, nan2);
		assertEquals(nan1.hashCode(), nan2.hashCode());

		assertNotEquals(TomlValue.floating(0.0, "0.0"), TomlValue.floating(-0.0, "-0.0"));

		OffsetDateTime odt = OffsetDateTime.of(2025, 12, 18, 10, 0, 0, 0, ZoneOffset.UTC);
		assertEquals(TomlValue.offsetDateTime(odt, "2025-12-18T10:00:00Z"),
				TomlValue.offsetDateTime(odt, "2025-12-18 10:00:00+00:00"));
		LocalDateTime ldt = LocalDateTime.of(2025, 12, 18, 10, 0);
		assertEquals(TomlValue.localDateTime(ldt, "2025-12-18T10:00"),
				TomlValue.localDateTime(ldt, "2025-12-18T10:00:00"));
		LocalDate ld = LocalDate.of(2025, 12, 18);
		assertEquals(TomlValue.localDate(ld), TomlValue.localDate(ld, "2025-12-18"));
		LocalTime lt = LocalTime.of(14, 15);
		assertEquals(TomlValue.localTime(lt, "14:15"), TomlValue.localTime(lt, "14:15:00"));
	}

	@Test
	void tableAndArrayAccessorsAndNullGuards() {
		TomlValue.Table table = TomlValue.table()
				.put("name", TomlValue.str("pack"))
				.put("port", TomlValue.integer(25565))
				.put("ratio", TomlValue.floating(0.5))
				.put("enabled", TomlValue.bool(true))
				.put("items", TomlValue.array(TomlValue.str("a"), TomlValue.str("b")));

		assertEquals(Optional.of("pack"), table.getString("name"));
		assertEquals(Optional.of(25565L), table.getLong("port"));
		assertEquals(Optional.of(0.5), table.getDouble("ratio"));
		assertEquals(Optional.of(true), table.getBoolean("enabled"));
		assertEquals(2, table.getArray("items").orElseThrow().size());
		assertEquals(Optional.empty(), table.getString("port"));
		assertEquals(List.of("name", "port", "ratio", "enabled", "items"), List.copyOf(table.members().keySet()));

		assertThrows(NullPointerException.class, () -> table.put(null, TomlValue.bool(true)));
		assertThrows(NullPointerException.class, () -> table.put("k", null));
		assertThrows(UnsupportedOperationException.class, () -> table.members().put("x", TomlValue.bool(false)));

		// Mutation, path lookup, Iterable factory, and deep copy
		TomlValue.Table nested = TomlValue.table().put("outer", TomlValue.table().put("list",
				TomlValue.array(List.of(TomlValue.str("x"), TomlValue.str("y")))));
		assertEquals(TomlValue.str("y"), nested.get(ConfigPath.of("outer", "list", 1)));
		assertEquals(nested, nested.get(ConfigPath.root()));
		assertEquals(null, nested.get(ConfigPath.of("outer", "list", 5)));
		assertEquals(null, nested.get(ConfigPath.of("missing", "x")));

		TomlValue.Table cloned = nested.copy();
		TomlValue.Array arr = cloned.getTable("outer").orElseThrow().getArray("list").orElseThrow();
		assertEquals(TomlValue.str("x"), arr.set(0, TomlValue.str("z")));
		assertEquals(TomlValue.str("y"), arr.remove(1));
		assertEquals(TomlValue.str("x"), nested.get(ConfigPath.of("outer", "list", 0)));
		assertEquals(2, nested.getTable("outer").orElseThrow().getArray("list").orElseThrow().size());
		assertEquals(TomlValue.integer(25565), table.remove("port"));
		assertFalse(table.containsKey("port"));
		assertEquals(null, table.remove("port"));

		TomlValue.Table cyclic = TomlValue.table();
		cyclic.put("self", cyclic);
		assertThrows(TomlEditException.class, cyclic::copy);
	}

	@Test
	void commentsSupportArbitraryPathsAndBanner() {
		ConfigPath rootKey = ConfigPath.of("bind-port");
		ConfigPath nestedKey = ConfigPath.of("modpack", "General", "main", "from-server");
		Comments comments = Comments.builder()
				.banner("AutoModpack configuration")
				.put(rootKey, "Server bind port")
				.put(nestedKey, "Extra paths from the server root")
				.build();

		assertEquals("AutoModpack configuration", comments.banner());
		assertEquals(Optional.of("Server bind port"), comments.get(rootKey));
		assertEquals(Optional.of("Extra paths from the server root"), comments.get(nestedKey));
		assertEquals(Optional.empty(), comments.get(ConfigPath.of("missing")));
		assertThrows(UnsupportedOperationException.class, () -> comments.byPath().put(ConfigPath.of("x"), "y"));
	}

	@Test
	void parseErrorContract() {
		ParseError err = new ParseError(ErrorKind.UNEXPECTED_TOKEN, "expected '='", 3, 7, 42);
		assertFalse(err.isOk());
		assertEquals(err, err.error());
		assertThrows(IllegalStateException.class, err::document);
		assertTrue(err.toString().contains("line 3:7"));
	}
}
