# toml-edit

Zero-dependency Java 17 lossless TOML 1.1.0 concrete syntax tree (CST) editor for configuration files that humans edit by hand and programs update.

## Why toml-edit

Most Java TOML libraries either rewrite the whole file on save (destroying comments, blank lines, and formatting) or only support read-only parsing. `toml-edit` keeps the parsed file as a structured CST where every source byte lives in a token. Programmatic edits touch only the targeted node, leaving comments, blank lines, indentation, key order, and LF/CRLF endings intact.

- **TOML 1.1.0 parser:** Verified against all 720 cases of the official BurntSushi `toml-test` v1.1.0 suite, with byte-exact CST round-tripping on every valid document.
- **Canonical writer:** Emits the TOML 1.0.0-compatible subset (UTF-8, no BOM, LF), so generated files work with older 1.0.0 readers. Uses single-quoted literal strings where legal for values containing `\` or `"` (such as Windows paths).
- **Zero dependencies:** Pure Java 17 standard library, ~145 KB JAR.

## Installation

Gradle (Kotlin DSL):

```kotlin
repositories {
    maven("https://skidamek.github.io/maven/")
}

dependencies {
    implementation("pl.skidam:toml-edit:0.2.0")
}
```

## Example

```toml
# AutoModpack server configuration
modpack-host = true
legacy-flag = false # migrated below

[network]
bind-port = 25565 # custom port

[secrets]
lifetime-hours = 336

[modpack]
name = "My Pack"

[modpack.groups.General.main]
selection = "REQUIRED"
# extra paths from the server root
from-server = [
  # core mods
  'mods/*.jar',
  'kubejs/**',
]
```

```java
ParseResult result = TomlEdit.parse(bytes);
if (!result.isOk()) {
    throw new IllegalArgumentException(result.error().toString());
}
Document doc = result.document();

// Update a scalar in place; trailing comment and layout survive.
doc.set(ConfigPath.of("network", "bind-port"), TomlValue.integer(25566));

// Materialize a new option once with its comment; no-op if already present.
doc.ensure(ConfigPath.of("secrets", "validate"), TomlValue.bool(true), "require login-issued download secret");

// Reconcile arrays with full LCS diff (keeps existing elements' layout and comments).
TomlValue.Table model = doc.tree();
TomlValue.Table mainGroup = model.getTable("modpack").orElseThrow()
        .getTable("groups").orElseThrow()
        .getTable("General").orElseThrow()
        .getTable("main").orElseThrow();
mainGroup.put("from-server", TomlValue.array(
        TomlValue.str("mods/*.jar"),
        TomlValue.str("kubejs/**"),
        TomlValue.str("emotes/*")));
doc.reconcile(model, ReconcilePolicy.SYNC);

// Rename an option across releases, carrying its value and trailing comment.
doc.rename(ConfigPath.of("legacy-flag"), ConfigPath.of("modern-flag"));

byte[] updated = doc.text();
```

## Public API

- `TomlEdit.parse(byte[])` — returns `ParseResult` (`Document` or positioned `ParseError`).
- `TomlEdit.canonical(TomlValue.Table)` / `TomlEdit.canonical(TomlValue.Table, Comments)` — generates fresh canonical TOML with optional banner and per-path comments at any nesting depth.
- `TomlValue` — sealed value tree with factory methods (`table`, `array`, `str`, `integer`, `floating`, `bool`, `offsetDateTime`, `localDateTime`, `localDate`, `localTime`).
- `TableReader` — strict, reflection-free typed reader (`string`, `bool`, `intVal`, `longVal`, `doubleVal`, `enumVal`, temporals, `stringList`, `stringSet`, `longList`, `table`, `tableList`, `tableMap`, `tableMapOrEmpty`) with path-aware `TomlValidationException` errors and recursive `unknownKeys()` tracking.
- `TomlSchema` — declarative defaults and comments for fresh canonical generation (`canonical()`) and lossless convergence (`ensureDefaults(...)`, `apply(...)`), including `dynamicTable(...)` support for dynamic map-of-tables sections.
- `Document` — atomic mutations (rolling back cleanly on `TomlEditException`), supporting regular arrays and `[[array-of-tables]]`:
  - `text()`, `tree()`
  - `set(ConfigPath, TomlValue)`
  - `arrayInsert(ConfigPath, int, TomlValue)`, `arrayRemove(ConfigPath, int)`
  - `attachedComment(ConfigPath)`, `setComment(ConfigPath, String)` (`null` removes)
  - `insertMember(ConfigPath, String, TomlValue, String)`, `removeMember(ConfigPath)`
  - `reconcile(TomlValue.Table, ReconcilePolicy)` (`SYNC` or `INSERT_ONLY`)
  - `ensure(ConfigPath, TomlValue, String)`, `rename(ConfigPath, ConfigPath)`, `remove(ConfigPath)`

## Build and verify

```sh
./gradlew check javadoc        # toml-test v1.1.0, property tests, README checks, 5k fuzz smoke, strict Javadoc
./gradlew fuzz -Piters=50000   # extended mutation + edit-sequence fuzz
./gradlew publishToMavenLocal  # install pl.skidam:toml-edit:0.2.0 locally
```

## License

Licensed under the [BSD 3-Clause License](LICENSE).
