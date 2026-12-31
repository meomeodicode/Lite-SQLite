<img width="1884" height="976" alt="image" src="https://github.com/user-attachments/assets/f6ab842e-5334-4096-9508-0e892c54c868" />


# Peekabase: peek inside a working database

Ever wonder what happens to your data after you press "Enter"? I did. Reading about it wasn't enough, so I'm building a database in Java, from the ground up, and leaving the curtains open so you can peek 👀. Sometimes you don't need a 200 MB database, just one you can read.

It has 4 KB pages (basically Tetris for database rows :D), B+ tree indexes, and a write-ahead log, so a power cut never loses a statement it reported as done. The name is peekaboo + database: most engines hide how they work, this one lets you look. The database has its own file format, so it can't open SQLite files.

Do break it, read it, and learn from it with me.

## Try it

You need Java 21. On Windows, from the repository folder:

```powershell
.\lite.cmd --demo
```

This opens the engine view: a prompt on the left, and on the right the pages in memory and the log records that each statement used. `--demo` works on a temporary database with sample tables, so you can wreck it freely. There is also a cat.

**New to databases?** I made ten short lessons for you. Keep pressing Enter at the empty prompt. They go from reading rows to indexes, the write-ahead log, atomicity and joins, and each step says what to notice. `.learn` lists them, and `.learn 2` starts one.

| Command | Opens |
|---|---|
| `.\lite.cmd` | Your own database, in `app/database` |
| `.\lite.cmd --demo --plain` | The sample tables in a simple line-by-line shell |
| `./gradlew runCli` | Your own database in the plain shell, on any system |

In the plain shell, end every statement with `;`. I mean it: a statement without one does not run. ([Why so strict?](#bugs-that-taught-me-something)) Leave with `exit;`.

## Example

```sql
CREATE TABLE students (id INTEGER, name VARCHAR(50), grade INTEGER);
INSERT INTO students (id, name, grade) VALUES (1, 'Alice', 85);
INSERT INTO students (id, name, grade) VALUES (2, 'Bob', 92);
CREATE UNIQUE INDEX by_id ON students (id);
SELECT name FROM students WHERE id = 2;
INSERT INTO students (id, name, grade) VALUES (1, 'Eve', 70);
```

The last statement fails, because `by_id` allows each id only once. Sorry, Eve.

## Supported SQL

```text
CREATE TABLE name (column INTEGER | VARCHAR(n), ...)
CREATE [UNIQUE] INDEX name ON table (column)
INSERT INTO table (every column, ...) VALUES (value, ...)
SELECT * | column, ... FROM table [WHERE condition]
UPDATE table SET column = value, ... [WHERE condition]
DELETE FROM table [WHERE condition]

condition:  column = value  |  column < value  |  column > value
```

Anything else, such as `JOIN`, `ORDER BY`, `AND` or `NULL`, gives an error and changes nothing. I would rather have my engine say "no" than guess what you meant with your data.

## How it works

```mermaid
flowchart TD
  A[Shell] --> Q[QueryEngineImpl]
  Q --> P[Parser]
  Q --> T[Table]
  Q --> C[(catalog.dat)]
  T --> I[B+ tree indexes, in memory]
  T --> S[SlottedRecordPage]
  S --> B[BufferPool, 50 pages]
  S --> W[WalWriter]
  B --> D[(table .tbl files)]
  W --> L[(wal.log)]
```

These are the ideas I came here to learn:

- **The log is the truth.** A statement is committed once its COMMIT record is forced to `wal.log`. The table file is written later.
- **Log first, page later.** A page reaches disk only after the log records of its changes.
- **Unfinished work stays in memory.** A failed statement is undone from a copy of each page it changed, so it happens completely or not at all.
- **Recovery can run any number of times.** Each page stores the log position of its last change, so changes it already holds are skipped.
- **LRU-2 eviction.** Pages used only once leave memory first, so one long scan cannot push out pages in regular use.
- **When in doubt, refuse.** If the log cannot repair the damage, the database does not open. Copy the folder before you try to fix it, and never delete `wal.log`.

### Bugs that taught me something

- **The half-read DELETE.** A script that broke off after `DELETE FROM t`, just before its `WHERE`, emptied the whole table. The shell ran what it had so far. Now it wants its semicolon.
- **The cache feature that did nothing.** My LRU-2 counted every page visit twice, so it behaved like plain LRU. No test failed and no result was wrong. Now I ask of every optimization: which test would notice if it stopped working?
- **117 green tests, and a typo could still empty a table.** `DELETE FROM t WHER id = 1` deleted every row. Passing tests only answer the questions I thought to ask.

### Where the code is

Everything is under `app/src/main/java/lite/sqlite/`.

| Folder | Contents |
|---|---|
| `cli/` | Both shells and the lessons |
| `server/parser/` | SQL text to commands |
| `server/queryengine/` | Runs, commits and undoes statements |
| `server/catalog/` | Table and index definitions |
| `server/storage/` | Tables, pages, buffer pool and files |
| `server/datastructure/` | B+ tree |
| `server/wal/` | Write-ahead log and recovery |
| `events/` | Change events, to a file or Kafka |

## Known limits

Things I know about, so you don't have to find them the hard way:

- One statement at a time, and each is its own transaction. There is no `BEGIN`.
- One statement can change at most 50 pages, the size of the buffer pool.
- `wal.log` is never shortened, and indexes are rebuilt each time the database opens.
- An `UPDATE` that makes rows longer can fail when their page has no room.
- If the power fails just after `CREATE TABLE` or `CREATE INDEX`, the new definition may be lost, because the rename that saves it is not forced to disk.

## Tests

```bash
./gradlew :app:test        # everything
./gradlew :app:crashTest   # longer crash run: 100 random workloads
```

The crash suite is the part I trust most. It cuts the power on a simulated disk at thousands of points, even in the middle of recovery, and compares the recovered rows with a model. Other tests check indexes and tables against each other through random changes.

## Built with

I built it on Java 21, Gradle, the Apache ShardingSphere MySQL parser, JLine, Kafka client, JUnit 5 and Mockito.

The cat is not my drawing. It is from [Cat sprites](https://opengameart.org/content/cat-sprites) by Shepardskin (CC0), mirrored and recoloured.
