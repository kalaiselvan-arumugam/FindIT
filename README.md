# FindIT 🔍

**Instant file search for Windows — a disk-backed, SQLite-powered Everything alternative written in Java.**

FindIT keeps an index of every file and folder on your drives and answers typed queries in milliseconds without ever loading the whole index into RAM. The UI is JavaFX 21, the index is SQLite with an FTS5 trigram full-text table, and the whole application ships as a single runnable JAR.

[![Java](https://img.shields.io/badge/Java-17%2B-orange.svg)](https://adoptium.net/)
[![JavaFX](https://img.shields.io/badge/JavaFX-21-blue.svg)](https://openjfx.io/)
[![SQLite](https://img.shields.io/badge/SQLite-3.45-003B57.svg)](https://www.sqlite.org/)
[![License](https://img.shields.io/badge/License-Apache%202.0-green.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/Platform-Windows%20%7C%20macOS%20%7C%20Linux-lightgrey.svg)](#known-limitations)

---

## Table of contents

- [Features](#features)
- [Quick start](#quick-start)
- [Search syntax](#search-syntax)
- [Keyboard and mouse](#keyboard-and-mouse)
- [Settings reference](#settings-reference)
- [Architecture](#architecture)
- [How the index works](#how-the-index-works)
- [Project layout](#project-layout)
- [Building](#building)
- [Testing](#testing)
- [Troubleshooting](#troubleshooting)
- [Known limitations](#known-limitations)
- [License](#license)

---

## Features

### Indexing
- **Full-drive crawl** of every readable root returned by the OS (`C:\`, `D:\`, mounted volumes under `/media`, `/mnt`, `/Volumes` on non-Windows).
- **Streaming, bounded-memory builds** — entries are flushed to SQLite in 20,000-row batches inside a single transaction, so a 2M-file scan never buffers the index in the heap.
- **One-pass FTS rebuild** — FTS sync triggers are dropped for the duration of the load and the trigram index is rebuilt in a single pass at commit, which is far cheaper than per-row trigger writes.
- **Atomic rebuilds** — a cancelled or failed scan rolls the transaction back and the previous index keeps serving results.
- **Live drive detection** — a 5-second poll picks up newly attached drives (indexed incrementally) and drops entries for removed ones.
- **Real-time watching** — `WatchService` with the Windows `FILE_TREE` modifier tracks create/delete/modify events, coalescing them in 200 ms batches; a watcher overflow triggers a full re-index.
- **Excluded paths** — configure prefixes (e.g. `C:\Windows`, `D:\node_modules`) that are skipped during scans.

### Searching
- **Incremental, debounced queries** — results update while you type (default 150 ms debounce).
- **Progressive rendering** — the first 20 matches are pushed to the table immediately, then the complete result set replaces it.
- **FTS5 acceleration** — a single plain term of 3+ characters is answered by the trigram index; filters, wildcards, regex and multi-term OR queries fall back to a streaming full scan.
- **Zero-allocation matching** — plain terms are matched with `String.regionMatches`, so no per-candidate lowercase copies are created.
- **Case, whole-word, path and regex toggles**, plus the query prefixes below.
- **Sortable columns** — Name, Path, Size, Date Modified.
- **Context actions** — open, open containing folder, copy path, copy name.
- **Result cap** — the status bar shows the match count and elapsed time, and marks the list as `(capped)` when it hits the 5,000-row UI limit, or `index still building` while a scan is running.
- **Honest empty state** — a zero-hit search says which query matched nothing instead of showing the generic prompt.

### Interface
- Frameless dark/light window with custom title bar (drag, double-click to maximise).
- Fixed 30 px result rows, so a list of 5,000 matches scrolls smoothly. The row font size and cell padding live in one file, `styles/base.css`, and load before the theme; `UiLayoutTest` fails if that padding no longer fits the row.
- Native file-type icons fetched off the FX thread, cached in a 200-entry LRU so icon memory stays flat.
- System tray icon with **Open**, **Re-index** and **Exit**; optional start-minimized mode.
- Global hotkey (default `CTRL+SHIFT+F`) to summon the window from anywhere on Windows.
- Settings dialog with General, Exclusions and About pages, persisted through `java.util.prefs`.

---

## Quick start

### Requirements

| Requirement | Version |
|---|---|
| JDK | 17 or newer (built and tested with JDK 21) |
| Maven | 3.6+ |
| OS | Windows 10/11 recommended; macOS and Linux run with reduced watching support |

No separate JavaFX or SQLite installation is needed — the required native libraries ship inside the built JAR.

### Build the fat JAR

```bash
git clone https://github.com/kalaiselvan-arumugam/FindIT.git
cd FindIT
mvn clean package -P fatjar
```

The shaded application is written to `target/FindIT-1.0-fat.jar` (about 28 MB, containing JavaFX, the SQLite JDBC driver, JNA and ControlsFX).

### Run

```bash
java -jar target/FindIT-1.0-fat.jar
```

On first launch the index is empty, so FindIT starts a full scan of all drives automatically and shows progress in the status bar. Subsequent launches open the existing index and go straight to watching.

The JAR does not impose a heap limit on its own; to reproduce the tuned defaults, pass them explicitly:

```bash
java -Xmx512m -Xms128m -XX:+UseG1GC -jar target/FindIT-1.0-fat.jar
```

### Run from source (development)

```bash
mvn javafx:run
```

This uses the `javafx-maven-plugin` with the JVM options from `pom.xml` (`-Xmx512m`, `-Xms128m`, G1GC, 100 ms max pause, string deduplication) and hot-compiles on each run.

---

## Search syntax

Everything is case-insensitive unless **Aa** is enabled. Terms separated by spaces must **all** match a file (AND); the pipe character splits the query into alternative groups (OR).

| Syntax | Meaning | Example |
|---|---|---|
| `word` | Substring of the file or folder **name** | `report` |
| `"two words"` | The quoted phrase is kept as one term | `"annual report"` |
| `a b` | Both terms must match (AND) | `invoice pdf` |
| `a \| b` | Either group may match (OR) | `invoice \| receipt` |
| `!term` | Exclude anything containing `term` | `java !test` |
| `*.txt`, `report?.pdf` | Shell wildcards, matched against the whole name | `*.log`, `IMG_????.jpg` |
| `ext:pdf` | Filter by extension | `ext:pdf` |
| `ext:pdf,docx` | Any of several extensions | `ext:jpeg,jpg,png` |
| `size:>10mb` | Size filter (`<` or `>`, units `k`/`kb`, `m`/`mb`, `g`/`gb`) | `size:>500mb` |
| `size:<2kb` | Files smaller than 2 KB | `size:<2kb` |
| `path:D:\docs` | Substring match against the full path | `path:C:\Users\me\Downloads` |
| `path:D:\docs,E:\media` | Any of several paths | `path:D:\docs,E:\media` |
| `re:^IMG_\d+\.jpg$` | Regular expression (overrides the rest of the pipeline) | `re:^test[0-9]+\.txt$` |

Notes:

- Wildcards match the **entire** name, so `*.txt` matches `notes.txt` but not `notes.txt.bak`.
- A `size:` filter applies to files only; directories are excluded from that query.
- `path:` forces the term to be tested against the full path even when the **Path** toggle is off.
- The **Path** toggle (`Alt+P`) makes *every* plain term match against the full path instead of just the name.
- `re:` and the **Regex** toggle (`.*`, `Alt+R`) compile once per query; invalid patterns are reported and produce no matches.
- Prefixes and quoted phrases can be combined: `ext:log path:D:\dev !node_modules size:>1mb`.

### Example queries

```
report                          files with "report" in the name
"quarterly report"              the exact phrase
*.pdf | *.docx                  PDFs or Word documents
ext:jpg, png path:C:\Pictures    images under a folder
size:>1gb !backup               big files outside backups
re:^20\d\d-\d\d-\d\d.*\.log$    date-prefixed logs
```

---

## Keyboard and mouse

FindIT is keyboard-first: type, arrow down, Enter.

| Input | Action |
|---|---|
| Type in the search field | Search after the debounce interval |
| Type anywhere in the window | Any printable key focuses the search field and starts a query |
| `Ctrl+F` | Focus the search field and select the current query |
| `Esc` | Clear the query and return to the field |
| `↓` (in the field) | Move focus into the results and select the first row |
| `Enter` (in the field) | Open the top result |
| `Enter` (in the table) | Open the selected row |
| `↑` (at the top row) | Return to the search field |
| `Tab` | Move between the field, the four toggles, Re-index, Options and the results |
| `Alt+C` | Toggle Match Case |
| `Alt+W` | Toggle Whole Word |
| `Alt+P` | Toggle Search in Full Path |
| `Alt+R` | Toggle Regular Expression |
| `Ctrl+Shift+F` | Global hotkey — show and focus the window (Windows only, configurable) |
| Double-click a row | Open the file or folder |
| Right-click a row | Open / Open Containing Folder / Copy Path / Copy Name |
| Double-click the title bar | Maximise or restore |
| Click ✕ | Exit (or hide to the tray when **Start Minimized** is on) |

In the settings dialog, `Esc` cancels and `Enter` saves.

---

## Settings reference

Open the gear button in the toolbar. Values are stored in the Java preferences node `com/findit` (the Windows registry on Windows) and take effect immediately after **Save**.

| Setting | Default | Description |
|---|---|---|
| Theme | `dark` | Switches between the dark and light stylesheets. |
| Show File Icons | on | Native file-type icons. Turning it off removes icon lookups entirely, which is the fastest mode for huge result lists. |
| Max Results | `100000` | Upper bound passed to the engine. The table itself renders at most 5,000 rows per query. |
| Debounce (ms) | `150` | Delay after the last keystroke before a search fires. |
| Real-Time Watching | on | Watches index roots for create/delete/modify events. When off, the index only changes on a manual re-index. |
| Enable Global Hotkey | on | Registers the system-wide shortcut. |
| Key Combination | `CTRL+SHIFT+F` | Click the field and press the keys you want; at least one modifier (`CTRL`/`ALT`/`SHIFT`/`WIN`) plus a letter, digit, `SPACE`, `ENTER`, `TAB`, `ESC` or `F1`–`F12`. |
| Start Minimized | off | Launches straight to the system tray instead of showing the window. |
| Excluded Paths | empty | Prefixes skipped during scans, one per line in the dialog (stored comma-separated). |

Invalid numbers are rejected rather than silently ignored: the field turns red, the dialog stays open, and nothing is saved. If the hotkey cannot be registered because another application owns it, a warning appears and the dialog stays open so you can choose another combination.

There is also an `indexRoots` preference (comma-separated list) that is not yet exposed in the dialog. It narrows **which roots the watcher registers**; a full re-index still walks every detected drive.

---

## Architecture

```mermaid
graph TD
    SQLite[(SQLite index<br/>~/.findit/index.db)]
    DiskDrive[(File system)]

    subgraph Engine["Core engine (background threads)"]
        DriveMonitor[Drive monitor<br/>5s poll]
        FileIndexer[File indexer<br/>walkFileTree]
        FileWatcher[File system watcher<br/>WatchService]
        IndexStore[Index store<br/>single synchronized connection]
        SearchEngine[Search engine<br/>query parser + matcher]
    end

    subgraph UI["JavaFX application thread"]
        MainController[Main controller]
        TableView[Results table]
        IconLoader[Async icon loader<br/>200-entry LRU]
        SettingsUI[Settings dialog]
    end

    DiskDrive --> FileIndexer
    DriveMonitor -->|new drive| FileIndexer
    DriveMonitor -->|removed drive| IndexStore
    FileIndexer -->|20k-row batches| IndexStore
    FileWatcher -->|upsert / deleteUnder| IndexStore
    IndexStore <--> SQLite
    MainController -->|debounced query| SearchEngine
    SearchEngine -->|FTS5 match or full scan| IndexStore
    SearchEngine -->|first 20, then final set| MainController
    MainController --> TableView
    TableView --> IconLoader
    SettingsUI --> MainController
```

### Threading model

| Thread | Responsibility |
|---|---|
| JavaFX Application Thread | UI only. All engine callbacks are marshalled back with `Platform.runLater`. |
| `findit-startup` | Opens the database, reports the entry count, starts the watcher and schedules the first index. |
| `findit-indexer` | Single-threaded executor; one full crawl at a time, cancelled cooperatively through interruption. |
| `findit-watcher` | Blocks on the `WatchService`, applies events in 200 ms batches. |
| `findit-drive-monitor` | Polls mounted roots every 5 seconds. |
| `findit-search` | Single-threaded executor; superseded queries are cancelled and ignored via a generation counter. |
| `findit-hotkey` | Windows message poll for the registered global hotkey. |
| `CompletableFuture` pool | Native icon extraction per file extension. |

`IndexStore` keeps two connections. Writes (indexing, watcher events) share one connection guarded by a monitor; searches use a second read-only connection, so WAL lets a query keep answering from the last committed index while a rebuild is staged in the write transaction. The search writer streams rows through a visitor instead of building a list of millions of objects.

---

## How the index works

### Storage

The index is a single SQLite database at `~/.findit/index.db`:

```sql
CREATE TABLE file_index (
    path     TEXT PRIMARY KEY,
    name     TEXT NOT NULL,
    size     INTEGER,          -- bytes, -1 for directories
    modified INTEGER,          -- epoch millis
    is_dir   INTEGER NOT NULL DEFAULT 0
);
CREATE VIRTUAL TABLE file_index_fts USING fts5(
    name,
    content='file_index', content_rowid='rowid',
    tokenize='trigram'
);
```

- The FTS table is an **external-content** table over `file_index`, kept in sync by `AFTER INSERT`, `AFTER DELETE` and `AFTER UPDATE` triggers.
- Only `name` is indexed. Paths average ~120 characters in a real index versus ~20 for a name, so indexing both made the trigram table several times larger and roughly tripled the rebuild: measured on 500k synthetic rows, `path, name` took 14–36 s and produced a 320 MB file, `name` alone took 6–10 s and produced 170 MB.
- The connection runs with `journal_mode=WAL`, `synchronous=NORMAL`, a 64 MB page cache, `temp_store=MEMORY` and a 1 GB mmap window — chosen for fast bulk writes without risking corruption on power loss.
- `path` is the primary key, so re-indexing a file updates the existing row rather than duplicating it. The old `idx_name` index was dropped: nothing queried by name prefix, and its maintenance was pure cost.

### Full rebuild

1. `beginRebuild()` opens one write transaction, drops the three FTS triggers, then **drops and recreates** `file_index` and the FTS table instead of deleting two million rows one at a time. DDL is transactional in SQLite, so the rollback path is unchanged.
2. `walkFileTree` streams entries and every 20,000 records calls `insertBatch()`, which executes a JDBC batch inside that same transaction. Heap use is bounded by the batch, not by the number of files.
3. On completion `finishRebuild()` runs `INSERT INTO file_index_fts(file_index_fts) VALUES('rebuild')` — one linear pass over the table — commits, and restores the triggers.
4. If the scan was cancelled, `abortRebuild()` rolls back, so the old index is never left half-written.
5. A rebuild that replaces the old path+name FTS table runs `VACUUM` once afterwards, returning the freed pages to the filesystem.

Incremental work (a new drive, or a watcher event) uses `upsertBatch()`/`upsert()` instead, committing in small transactions so the triggers keep FTS current.

### Search path

1. The raw query is tokenised (quotes respected, `|` splitting OR groups) and `!term` tokens are pulled out as exclusions.
2. Each remaining term is compiled **once** into a `CompiledTerm`: regex, wildcard pattern, extension pattern, size filter or literal.
3. The access path is chosen in order of cost:
   - `streamFts()` when there is a single AND group holding a plain term of at least 3 characters and path matching is off — the trigram index only covers names, so it may only narrow name searches.
   - `streamLike()` otherwise: the longest literal run of the query (at least 2 characters, wildcards stripped) becomes a `LIKE '%…%'` filter, so SQLite does the scan in C and only matching rows cross the JDBC boundary. This is what makes 1–2 character queries and `*.pdf` fast.
   - `streamAll()` for regex, exclusions-only queries and OR groups, where no single fragment is shared by every alternative.
4. Rows stream through a visitor that applies the matcher and stops as soon as the result limit is reached or a newer query supersedes the current one.
5. The first 20 hits are delivered early for instant feedback; the final list and elapsed time follow.

---

## Project layout

```
FindIT/
├── pom.xml                       Maven build, JavaFX plugin, fatjar profile
├── LICENSE                       Apache License 2.0
├── README.md
└── src/
    ├── main/java/com/findit/
    │   ├── Launcher.java         Non-Application entry point (see Building)
    │   ├── Main.java             JavaFX lifecycle, tray, startup sequence, wiring
    │   ├── MainController.java   Main window controller: search bar, table, icons, menu
    │   ├── model/
    │   │   └── FileEntry.java    Immutable record for one indexed path
    │   ├── engine/
    │   │   ├── DriveMonitor.java Root detection and hot-plug polling
    │   │   ├── FileIndexer.java  Recursive crawl, batched writes, cancellation
    │   │   ├── FileWatcher.java  WatchService loop and incremental updates
    │   │   └── SearchEngine.java Query parsing, term compilation, streaming search
    │   ├── persistence/
    │   │   └── IndexStore.java   SQLite schema, FTS, rebuild/upsert/stream APIs
    │   ├── ui/
    │   │   ├── AppTheme.java     Stylesheet loading
    │   │   └── SettingsController.java  Settings dialog logic
    │   └── util/
    │       ├── GlobalHotkeyManager.java  JNA RegisterHotKey wrapper
    │       ├── SearchQuery.java  Parsed query record
    │       ├── Settings.java     Preferences-backed settings
    │       └── WildcardMatcher.java  `*`/`?` → compiled regex
    ├── main/resources/com/findit/
    │   ├── icons/app-icon.png
    │   ├── styles/base.css      Result-row font size and cell padding, shared by both themes
    │   ├── styles/{dark,light}.css  Colours only
    │   └── ui/{MainWindow,SettingsDialog}.fxml
    └── test/java/com/findit/
        ├── DriveMonitorTest.java
        ├── FileWatcherTest.java
        ├── IndexStoreTest.java
        ├── SearchEngineTest.java
        ├── UiLayoutTest.java
        └── WildcardMatcherTest.java
```

---

## Building

### Maven goals

| Command | Output |
|---|---|
| `mvn clean package` | `target/FindIT-1.0.jar` (thin JAR, needs the dependency classpath) |
| `mvn clean package -P fatjar` | `target/FindIT-1.0-fat.jar` (self-contained, ~28 MB) |
| `mvn clean package -P fatjar -DskipTests` | Same, skipping the test run |
| `mvn test` | Runs the JUnit 5 suites |
| `mvn javafx:run` | Launches the app with the tuned JVM flags |

### The `fatjar` profile

`maven-shade-plugin` bundles every runtime dependency and writes the result outside the normal artifact name so both JARs can coexist. It excludes signature files (`META-INF/*.SF`, `*.DSA`, `*.RSA`) and `module-info.class` (several JavaFX modules would otherwise clash), merges `META-INF/services` so the SQLite JDBC driver is discoverable, and sets `Main-Class` to `com.findit.Launcher`.

### Why `Launcher`?

A class that directly extends `Application` is checked for JavaFX *modules* before it loads, which fails with *"JavaFX runtime components are missing"* when JavaFX is only on the classpath. `Launcher` does not extend `Application`; it just calls `Main.main()`, so `java -jar` works without module flags.

The `Unsupported JavaFX configuration: classes were loaded from 'unnamed module'` warning at startup is expected for a shaded JAR and does not affect behaviour.

---

## Testing

```bash
mvn test
```

46 JUnit 5 tests cover the engine, the persistence layer and the results-table layout:

| Suite | Tests | Focus |
|---|---|---|
| `SearchEngineTest` | 22 | Query parsing, AND/OR/exclusion semantics, wildcards, `ext:`/`size:`/`path:`/`re:` filters, toggles, a million-row timing check |
| `IndexStoreTest` | 11 | Schema creation, upserts, deletes, streaming, FTS rebuild, abort keeping the previous index |
| `WildcardMatcherTest` | 7 | `*`/`?` translation, escaping, case sensitivity |
| `FileWatcherTest` | 3 | Event batching and index updates |
| `UiLayoutTest` | 2 | Row height fits the cell text in both themes; the Name column keeps its width |
| `DriveMonitorTest` | 1 | Root detection |

Tests run against temporary SQLite databases; they never touch your real index. `UiLayoutTest` starts the JavaFX toolkit in the test JVM, loads the real window and measures real cells, but opens no window. If the toolkit cannot start, the two tests are skipped instead of failing.

---

## Troubleshooting

| Symptom | Cause and fix |
|---|---|
| Window opens but stays empty after the first scan | The initial crawl is still running — watch the status bar (`Scanning: …`). A scan of several million files takes a few minutes; the log prints `Index rebuild committed` and `Indexing complete: N entries` when it finishes. |
| Search returns nothing and the count is 0 | The index is empty. Press **Re-index**, or delete `~/.findit/index.db` and restart to force a clean rebuild. |
| `JavaFX runtime components are missing` | Run the fat JAR (`java -jar target/FindIT-1.0-fat.jar`), not the thin `FindIT-1.0.jar`. |
| `RegisterHotKey failed … key may be in use` | Another application owns that combination. Change it in **Settings → Global Hotkey**. |
| High memory use | Disable **Show File Icons**, lower **Max Results**, and launch with an explicit cap: `java -Xmx512m -jar target/FindIT-1.0-fat.jar`. |
| Slow first launch after an upgrade | The index schema or FTS table is rebuilt; subsequent launches are fast. |
| Non-Windows platform | Global hotkey and `FILE_TREE` watching are unavailable; FindIT falls back to re-indexing every 5 minutes. |

Logs are written to the console through SLF4J simple logging (`-Dorg.slf4j.simpleLogger.defaultLogLevel=debug` for detail).

---

## Known limitations

- **Names only** — file *contents* and paths are not in the full-text table; `file_index_fts` covers the name column, so path searches stream the table.
- **One term can use FTS** — OR, wildcard, filter-only and regex queries stream the whole table, which is correct but slower on multi-million-row indexes.
- **Result list is capped** at 5,000 rows per query regardless of the `Max Results` setting, to keep the JavaFX table responsive.
- **Directory sizes** are not computed (`—` in the Size column).
- **Global hotkey is Windows-only** (JNA `RegisterHotKey`).
- **Watching is coarse on non-Windows** systems: 5-minute scheduled re-indexing instead of file-system events.
- **Exclusions apply to scans**; a file created inside an excluded folder by the watcher is still recorded if the folder itself is watched.

---

## Contributing

1. Fork the repository and create a branch from `dev`.
2. Build with `mvn clean package -P fatjar` and make sure `mvn test` passes.
3. Keep engine classes free of JavaFX imports — the backend is meant to be UI-agnostic.
4. Open a pull request describing the change and the behaviour it affects.

---

## License

Released under the [Apache License 2.0](LICENSE).

Inspired by [Everything](https://www.voidtools.com/) by voidtools.
