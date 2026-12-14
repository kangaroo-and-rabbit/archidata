Backup and restore
==================

`BackupEngine` (`org.atriasoft.archidata.backup`) writes the MongoDB collections
(and optionally the media files of the data folder) into a single `.tar.gz`
archive, restores such an archive into an empty database, and prunes old
archives with a retention policy. It can also make an in-memory snapshot of the
collections, which is meant for tests.

This page covers the archive layout and naming, full and delta backups,
restore, retention, the snapshot API, the traps around file names, and
`BackupService`, the shared job that applications plug in.


When to use it
--------------

Use it for scheduled application-level backups (nightly full backup, a delta
every few minutes) and for seeding a fresh database from an archive. Karideo
and karusic schedule a nightly `BackupJob` with it; karideo's `RestoreBackup`
and `Initialization` restore from it. For a nightly full backup, use
[`BackupService`](#backupservice-the-backups-of-an-application) rather than
writing such a job again: it also runs the delta every 15 minutes.

It is not a replacement for `mongodump` on a very large deployment: it reads
the collections through a cursor and writes JSON. It does not capture indexes
(declare them in the code and let the `IndexEngine` of
[Indexes](indexes.md) recreate them) and it does not capture users, roles or any database configuration.
For the incremental capture of modified documents see also the
[Change Journal](change_journal.md).


Minimal example
---------------

```java
final BackupEngine engine = new BackupEngine(
        Path.of(ConfigVariable.getBackupFolder()),   // where the archives live
        ConfigBaseVariable.getDBName(),              // archive prefix AND database name
        BackupEngine.EngineBackupType.JSON_EXTENDED);
engine.setEnableStoreOrRestoreData(false);           // collections only, no media files
engine.addClass(User.class, Media.class);            // or addCollection("counters")

// nightly, off the cron thread: see BackupService below
final String sequence = ZonedDateTime.now(ZoneOffset.UTC)
        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH:mm:ss.SSS")) + "_full";
engine.store(sequence);                              // -> <dir>/<db>_<sequence>.tar.gz

// pruning, which BackupService does after each full
engine.clean(new RetentionPolicy());                 // 7 days all, 3 months daily, 24 months weekly
```

Restore into an empty database:

```java
engine.restoreLatest();   // latest full archive, then the latest delta based on it
```


Archive format
--------------

- File name: `<baseName>_<sequence>.tar.gz`, in the directory given to the
  constructor (created if missing), or `<baseName>_<sequence>.tar.gz.age` when
  the engine has age recipients (see [Encryption](#encryption)). The archive is
  first written to a hidden file `.<name>_tmp` then moved into place, so a crash
  never leaves a truncated archive under the final name. A failed store deletes
  this file: it is a partial dump (in clear when the engine does not encrypt),
  and neither `clean(...)` nor a listing sees it.
- One tar entry per collection: `<collection>.json`, newline-delimited JSON, one
  document per line. A big collection is split in chunks
  `<collection>__000001.json`, `__000002.json`... when a chunk reaches
  `setChunkMaxBytes` (default 32 MiB) or `setChunkMaxDocuments` (default
  100 000). The memory used by a backup is bounded by the chunk size, not by the
  collection size.
- Media files, when enabled, are stored under `data/` and restored into
  `ConfigBaseVariable.getDataFolder()` (see [tools.md](tools.md)).
- A SHA-256 sum is written next to the archive, `<archive>.sha256` (`sha256sum`
  format), and checked before any restore (`restoreFile`, `restoreDeltaFile`,
  `restore`, `restoreLatest`): a mismatch throws `IOException` and nothing is
  restored. An archive without sidecar (older version, hand-made archive) is
  restored with a warning, unless `setRequireChecksum(true)`. `clean(...)`
  deletes the sidecar with its archive. The sum detects a corruption or an
  accidental change, not a deliberate one by someone who can write both files.
  For an encrypted archive it is the sum of the encrypted file, so
  `sha256sum -c` checks it without the private key.

Security
--------

**An archive holds the whole database**: every field of every document,
`@DataNotRead` ones included (password hashes, tokens), the change journal, and
the media files. Configure age recipients so that it is encrypted
([Encryption](#encryption)); without them it is written in clear, and only the
`@DataEncrypt` fields stay encrypted, as long as their keys are not stored with
the archives.

- The archive and its sidecar are created `rw-------` (owner only) on a POSIX
  file system; a store directory created by the engine is `rwx------`. An
  existing directory keeps its permissions: make it private to the service.
- Do not store the archives on a volume shared with other services or users.
  Encryption does not replace this: the names and sizes stay readable, and a
  deleted or replaced archive is not detected by the encryption.

Encryption
----------

The archives are encrypted with [age](https://age-encryption.org) (format
`age-encryption.org/v1`, X25519 recipients), through the Java library
[Jagged](https://github.com/exceptionfactory/jagged) (Apache 2.0, JDK crypto
only). The server holds only **public keys** (`age1...`): it can write archives
but never read them back. The private key stays offline (a USB key), and is only
needed to restore. One key pair per deployment serves every application.

The stream is `tar → gzip → age → file`: the clear archive is never written to
the disk, not even as a temporary file.

### Key generation

On an offline machine, with the reference tool (`age` package):

```bash
age-keygen -o key.txt          # prints "Public key: age1..."
```

Keep `key.txt` offline (two copies on two USB keys, or two key pairs, one per
USB key). Only the `age1...` line goes to the server.

### Configuration

| Variable | Content |
|---|---|
| `BACKUP_AGE_RECIPIENTS` | one or more `age1...` public keys, separated by commas or blanks |
| `BACKUP_AGE_RECIPIENTS_FILE` | path of a file of public keys, one per line, `#` comments and blank lines ignored (the format of `age -R`) |

Both may be set: the archive is encrypted for the union of the keys (each of
them can decrypt it alone). These are public keys, not secrets: they do not go
through `SecretReader`. `BackupService` reads them at construction; a key that
is not a valid `age1...` recipient, an `AGE-SECRET-KEY-...` given by mistake
(refused without being written in the error), or a file that can not be read or
holds no key makes the construction throw, so the application does not start.
With neither variable set, the archives stay in clear and `BackupService` logs a
`WARN` at startup: existing deployments keep working. A `BackupEngine` used
alone takes the keys with `setAgeRecipients(Collection<String>)`.

### What stays in clear

Nothing of the content: collection names, documents and media are inside the
encrypted stream. Visible to whoever reads the folder:

- the file names: base name, date and time of each backup, full / delta /
  partial type, date of the full a delta is based on;
- the sizes and modification times of the files, so the rhythm of the changes;
- the `.sha256` sidecar, the sum of the encrypted file (it reveals nothing of the
  content).

No index or clear copy of the content is written anywhere. `storeDeltaIfChanged`
needs to compare a new delta with the previous one: for an encrypted archive the
engine keeps the sums of the delta it wrote last **in memory only**, so after a
restart the first delta is always kept (see
[Full, delta and restore](#full-delta-and-restore)).

### Restore

The private key is never configured on the server. Two ways:

1. **Offline (recommended)**: copy the archive and its sidecar, check and
   decrypt them on the machine that holds the key, then restore the clear
   archive:

   ```bash
   sha256sum -c karoto_2026-12-14_03:00:00.000_full.tar.gz.age.sha256
   age -d -i key.txt -o karoto_2026-12-14_03:00:00.000_full.tar.gz \
       karoto_2026-12-14_03:00:00.000_full.tar.gz.age
   ```

   then `engine.restoreFile(clearArchive, collection)` /
   `restoreDeltaFile(clearDelta)` on an engine pointed at the folder of the
   decrypted files (a clear archive without sidecar is restored with a warning,
   unless `setRequireChecksum(true)`). Delete the clear files afterwards.
2. **On the fly**: a restore tool calls `engine.setRestoreIdentities(content)`
   with the content of `key.txt`, read from the USB key at the moment of the
   restore; it is kept in memory only, never written, and `setRestoreIdentities(null)`
   forgets it. `restoreFile`, `restoreDeltaFile`, `restore(sequence)` and
   `restoreLatest` then decrypt as they read. `restoreLatest` first checks that
   the keys given open every archive of the chain, so a missing key stops it
   before anything is written.

Without the key, restoring an encrypted archive throws an `IOException` that
names the offline procedure, before anything is written. A wrong key throws an
`IOException` too. Neither `BackupService` nor `BackupResource` has a restore
route.

A truncated or modified encrypted archive fails at decryption (age authenticates
each 64 KiB chunk and the last one): the restore stops with an `IOException`,
possibly after earlier chunks were applied, as for a damaged clear archive, which
the `.sha256` check run first prevents.

Restoring an archive whose origin is not certain is bounded:

- Media entries are extracted only inside the media folder: the target path is
  normalized and compared as a `Path` (a sibling folder sharing the prefix,
  `/data/media-other`, is refused), and an existing symbolic link of the media
  folder that resolves elsewhere is never followed. Symbolic and hard link
  entries, and special entries, are skipped with a warning.
- The declared size of each entry (`setRestoreMaxEntryBytes`, 64 GiB by
  default) and the total of an archive (`setRestoreMaxTotalBytes`, 1 TiB) are
  bounded, as is the length of one document line (`setRestoreMaxLineChars`,
  64 Mi characters): beyond them the restore stops with an `IOException`.
- A collection name must match `[A-Za-z0-9_-][A-Za-z0-9_.-]{0,119}` and must not
  be `system.*` (`system.js` holds functions run by `$where`): otherwise the
  restore stops with an `IOException`.
- A sequence containing `/`, `\`, `..` or a NUL is refused
  (`IllegalArgumentException`): it can never leave the store directory.

A delta restore still replaces existing documents by `_id`: restore only the
archives you produced.

`EngineBackupType` selects the JSON dialect:

| Value | Output | Round trip |
|---|---|---|
| `JSON_EXTENDED` | BSON extended JSON | lossless (ObjectId, dates, longs keep their type). Recommended, used by every kar* back |
| `JSON_STANDARD` | BSON relaxed JSON | types may be widened (a long can come back as an int) |
| `JSON_EXTERNAL` | Jackson via `ContextGenericTools.createObjectMapper()`: dates as ISO strings, ObjectId as plain strings | lossy, not suitable for a faithful restore |

(The constant name `JSON_STANDARD` selects relaxed mode in the code, not the
canonical mode of the BSON specification.)


The sequence string
-------------------

`sequence` is free text chosen by the caller and put in the file name, but the
engine **parses a date from it** to sort the archives, apply the retention and
find the latest full backup. Supported prefixes:

```
yyyy-MM-dd
yyyy-MM-dd'T'HH-mm-ss
yyyy-MM-dd_HH-mm-ss
yyyy-MM-dd_HH:mm:ss
yyyy-MM-dd_HH:mm:ss.SSS
```

Every trailing alphabetic suffix is stripped before parsing (`_full`, `_delta`,
`_partial`..., possibly several: `2026-10-15_full_delta` parses as
2026-10-15). Suffixes the engine understands:

| Suffix | Meaning |
|---|---|
| `_delta` | incremental archive. Appended automatically by `storeDelta` / `storeAllDelta` when missing |
| `_base<yyyyMMddHHmmssSSS>_delta` | same, naming the date of its full (`BackupEngine.deltaSequence`, used by `BackupService`) |
| `_partial` | a subset of the collections: never chosen as the base of a restore. The engine never adds it, the caller writes it into the sequence |
| anything else | ignored (`_full` is only a convention) |

Static helpers `parseDateFromSequence(String)` (returns `LocalDate` or `null`)
and `parseDateTimeFromSequence(String)` (returns `LocalDateTime` or `null`)
expose the parsing. Archives whose name cannot be parsed are ignored with a
warning by retention and restore-chain resolution. They are never deleted.


Full, delta and restore
-----------------------

```java
final Date fullDate = engine.storeAll("2026-10-15_03:00:00.000_full");
// ... later, only what changed since the full backup:
engine.storeAllDelta("2026-10-15_03:15:00.000", fullDate);   // becomes ..._delta
```

A delta contains the documents whose `updatedAt` or `createdAt` is at or after
`since`, plus every document that has neither field. Media files are filtered
on their modification time. Restoring is `restoreFile(full)` then
`restoreDeltaFile(delta)`, or simply `restoreLatest()`, which pairs the latest
full with the latest delta that belongs to it (`getLatestRestoreChain()` shows the
pair). `getLastFullBackupDate()` returns the date to pass as `since`.

An archive dated more than a day after the current UTC time, full or delta, is left
out of the chain with a `WARN` (the day is for sequences named in local time, and
inside it the `_base` of a delta is what protects it): the chain takes the latest full that remains and its deltas, and with
no valid full it is empty and `restoreLatest()` restores nothing and returns `false`.
A delta belongs to a full when it is later than it and, if its name gives a `_base`,
gives this full. The others are left out with a `WARN`, and the chain falls back on
the latest delta that belongs: under a
clock that jumped forward, an old delta looks newer than the full, and applying it
would write old documents over it. A delta without `_base` is judged on its date
alone.

Deltas based on the same full are cumulative: the last one holds everything, the
others are only earlier points. `storeDeltaIfChanged(sequence, since)` keeps the
archive only if it differs from the delta a restore would apply, and returns
`null` otherwise: the same documents give the same bytes, so it compares the
SHA-256 with the one of the file of that delta, recomputed. A damaged delta does not
stop the next one, the `.sha256` plays no part, and a delta that can not be read
keeps the new archive. The comparison sees the content, not the
dates: a `counters` document, an undated document changed in place or a document
removed since the previous delta make a new archive. The first delta after a full
has nothing to be compared with and is always kept. An encrypted delta can not be
read back without the private key: the engine compares the clear stream with the
sums of the delta it wrote last, kept in memory (never on the disk) and only
while that delta is still the latest file; the first delta after a restart is
therefore always kept. It works on database-only
archives: with the media, the archive always differs and is always kept.

Limits of a delta, by design: it never records deletions (a restore does not
remove documents), and a document without `updatedAt` that is modified in place
cannot be detected (it is however always included because it has no date).

On restore the target collections must be empty. `restoreFile(path, null)`
returns `false` (and logs an error) when the database already has collections;
with a collection name it restores only that collection, and leaves the media
folder as it is (nothing moved, nothing extracted); a name the archive does not
hold restores nothing, returns `true` all the same and logs a WARN naming the
archive and the collection. By default the inserts
use a relaxed write concern (`w:1`, no journal, unordered), which is much
faster and safe because a failed restore is re-run from scratch;
`setRestoreRelaxedWriteConcern(false)` restores the connection default.
When media are restored by a full `restoreFile(path, null)`, the previous content
of the media folder is first moved into `<media>/history_restore/<timestamp>/`.
A restore of one collection never touches the media: the files of the archive
stay in the archive.


Retention
---------

`RetentionPolicy(int keepAllDays, int keepDailyMonths, int keepWeeklyMonths)`
is a record; its compact constructor rejects negative values and
`keepWeeklyMonths < keepDailyMonths`. `new RetentionPolicy()` is `(7, 3, 24)`.

| Age of the archive | Kept |
|---|---|
| younger than `keepAllDays` days | all of them |
| up to `keepDailyMonths` months | the latest one of each day |
| up to `keepWeeklyMonths` months | the latest one of each week (week fields of the default `Locale`) |
| older | none |

Delta archives are outside this table: a delta is kept only if it belongs to the
latest full backup, because a newer full supersedes it, and that whatever its age:
`keepAllDays` keeps no delta. Without any full backup, no delta is deleted.

**The latest full backup is never deleted**, whatever its age and the policy, even
if the clock jumped, if no archive is recent or with `RetentionPolicy(0, 0, 0)`.
Only this one: the older ones follow the table. A clock behind the archives
deletes nothing, because a date in the future falls in the first zone.

`clean` removes the `.sha256` file with its archive. A `.sha256` left alone is not
looked at. It only touches names that start with `<baseName>_` and whose sequence
holds a date: another base in the same folder, and an archive named by hand without
a date, stay. A deletion that fails throws `IOException` and leaves the rest for
the next run.

`clean(policy)` and `clean(policy, referenceDate)` delete and return the removed
paths; `cleanDryRun(policy)` and `cleanDryRun(policy, referenceDate)` return the
same list without deleting anything. Run a dry run first when you change the
policy.


Snapshots (tests and small data sets)
-------------------------------------

```java
final BackupSnapshot before = engine.snapshotAll();   // every collection but system.*
// ... a test mutates the database ...
engine.restore(before);                               // drops and refills those collections
```

`snapshot()` captures only the registered collections, `snapshotAll()` all of
them. A `BackupSnapshot` is a record holding a read-only
`Map<String, byte[]> collections()` (newline-delimited JSON bytes, same format as
the archive entries; the arrays are not copied, do not write to them) with
`size()` and `isEmpty()`. Unlike the archive restore, `restore(BackupSnapshot)`
**drops** every collection present in the snapshot first; collections absent
from it are left alone. The whole content is held in memory: do not use it on
large data.


BackupService: the backups of an application
--------------------------------------------

`BackupService` (`org.atriasoft.archidata.backup`) is the job every application
needs, so that it only declares its folder, its classes and its extra
collections:

```java
final BackupService backup = new BackupService(
        Path.of(ConfigVariable.getBackupFolder()),   // created if missing, rwx------
        ConfigBaseVariable.getDBName(),              // archive prefix AND database name
        Initialization.CLASSES_BASE,                 // model classes
        List.of());                                  // collections no class describes
scheduler.addTask("backup", "0 0 * * *", backup::startAsync);
scheduler.addTask("backup-delta", "*/15 * * * *", backup::startDeltaAsync);
```

- Database only: `setEnableStoreOrRestoreData(false)`, the media files are not
  in these archives, full or delta. No image and no media ever goes in a delta.
- `counters` and the migration collection are always added, because a restored
  base needs them. There is no need to list them.
- A collection whose name a restore refuses (see [Security](#security)) makes
  the constructor throw `IOException`: the server does not start, rather than
  writing archives that cannot be restored.
- It writes `<baseName>_yyyy-MM-dd_HH:mm:ss.SSS_full.tar.gz`, and `..._delta.tar.gz`
  for a delta, the date in UTC.
- The constructor deletes the `.<baseName>_<sequence>.tar.gz_tmp` and
  `.<baseName>_<sequence>.tar.gz.sha256_tmp` files a killed process left, only
  regular files, only this exact form with a date in the sequence: another base
  in the same folder keeps its files. Do not start a second server on a folder
  where another one is writing: it would delete the file in progress.
- **One backup at a time, full or delta.** `startAsync()` (full) and
  `startDeltaAsync()` are the only ways in, for the cron tasks as for a manual
  start. They work in a daemon thread and return at once: the dump must not hold
  the single consumer thread of the scheduler, which would delay every other task
  for minutes (see [cron.md](cron.md)). They return `STARTED`, `ALREADY_RUNNING` or
  `INSUFFICIENT_SPACE` (`BackupStart`). The lock is per process: two instances on
  the same folder do not see each other.
- **A full never gives way to a delta.** The scheduler does not order two tasks of
  the same minute, and `0 0 * * *` meets `*/15 * * * *` every night. A
  `startAsync()` during a delta answers `STARTED` and runs as soon as the delta is
  written, in the same thread, without a gap in which a delta could slip in. A
  second one answers `ALREADY_RUNNING`.
- **Free space.** Before each start, the volume must have twice the size of the
  last full archive plus `BackupService.SPACE_MARGIN_BYTES` (1 GiB) free. When it
  has not, the retention runs on the archives already there and the space is checked
  again, otherwise a volume too full would stay so: only a full frees space, and it
  would be refused. The retention keeps every delta of the last full, which can be
  what fills the volume: as a last resort, `deleteDeltasExceptLatest()` leaves only the
  latest one, the one `restoreLatest()` uses, and the space is checked a last time.
  The way back to a time of the day is lost, the backups go on. The last full and the
  last valid delta never go. The last refusal starts nothing. With the retention
  turned off, nothing is deleted. There is no limit on how
  often a backup can start, only this check. A refused start is logged and recorded
  as a failed attempt, whoever asked: the cron task drops the answer of
  `startAsync()`, so the state is all that is left of it.
- A folder or a free space that cannot be read throws `UncheckedIOException`,
  also recorded as a failed attempt. A missing folder is not created again here:
  it may be a volume no longer mounted, and the archive would land on what lies
  under it.
- **Failures** are caught, `Error` included, logged with their stack trace, and
  shown as `success = false`, never with their text.
- **Retention after each full.** Once a full backup is written, the service deletes
  the deltas dated after it, written under a clock that was ahead, and calls
  `engine.clean(policy)`, see [Retention](#retention). Never after a failed backup,
  which must not cost an archive, and never after a delta. The only other moment is a
  start refused for lack of space, see above. The
  policy is `new RetentionPolicy()` (all for 7 days, one a day for 3 months, one a
  week for 24 months), or the last argument of the constructor; `null` there turns
  it off, for an application that handles its archives by itself, and nothing in the
  service deletes an archive any more. So each full removes
  the deltas of the previous one, whatever the age: a point older than the last full
  can only be restored as a full, at the granularity of the policy. A failure of
  `clean` is logged as an `ERROR`, the backup stays a success, and the next full
  tries again. The service has no restore.

### The delta every 15 minutes

`startDeltaAsync()` follows the rules above, with what follows.

- **Reference.** `since` is the date of the latest full archive found on the disk,
  read in the name, not in memory: a restart changes nothing. Minus 2 minutes:
  `updatedAt` is set at the write, not at the commit, and a Mongo transaction lives up
  to 60 seconds by default, so a document dated just before the full can become
  visible behind the cursor of the dump. Taking it twice is harmless, a delta replaces
  a document by its `_id`. The first delta after a full therefore also holds what was
  written in the 2 minutes before it.
- **Cumulative.** Every delta holds everything since the full, so
  `restoreLatest()` needs the full and the last delta only, and
  `getLatestRestoreChain()` returns exactly this pair.
- **All the deltas stay until the next full**, on purpose: they are the way back to
  a precise time of the day, by restoring the full and then one chosen delta with
  `restoreDeltaFile`. They add up. With a regular activity, the sizes grow from
  almost nothing to `X`, the size of the last delta of the day, so 96 deltas take
  about `96 × X / 2 = 48 × X`: 1 MiB of compressed changes a day needs about 48 MiB
  until the next full, 100 MiB about 5 GiB. Add the undated collections, copied in
  every delta. The check of the free space does not count them: it looks at the
  last full only. A start refused for lack of space is the one exception, see above.
- **During a backup**, it answers `ALREADY_RUNNING` with an `INFO` line, no `WARN`,
  and records nothing: the next delta holds everything this one would have held.
- **Without a full archive** on the disk (a new server, an emptied folder), it
  starts a full backup instead and answers `STARTED`. A delta could not be restored
  on anything, and skipping would leave the base with no backup until the night. A
  `_partial` archive or a delta is no base. As long as the full fails, it is tried
  again at each turn, which is the point, and shows as a failed attempt. A folder
  that no longer exists is another case: nothing starts, the folder is not created
  again, and the failure is recorded as the one of a delta. **An empty mount point
  can not be told from a new folder**: a volume no longer mounted over a folder that
  still exists gets a full backup on what lies under it. No marker file sorts this
  out; a monitoring of the volume has to.
- **Nothing new.** `storeDeltaIfChanged` drops an archive with the same content as
  the delta a restore would apply: an attempt is recorded, successful, with no
  archive of this date, and the comparison with the file makes it survive a restart. The
  first delta after a full is always kept, since `counters` makes it non empty: one
  file per full instead of 96 a day. Each turn still reads the changes, compresses
  them and drops them.
- **A full dated after the current time** (a clock that jumped) fails the delta, as
  a failed attempt and an `ERROR` in the log: it would hold nothing, and a restore
  would stop at this full. Remove or rename this archive once the clock is right.

What a delta holds:

| Documents | In a delta |
|---|---|
| `updatedAt` or `createdAt` at or after `since`, soft deletion and its undoing included (both write `updatedAt`) | yes |
| with neither field: `counters` and any undated collection | all of them, in every delta |
| `KAR_migration` | as a dated collection, its model has both fields |
| removed for good since the full | **no: a restore brings them back**, until the next full |
| changed without `updatedAt`: `updateBsonDocuments`, `DirectData`, a raw driver write | **no**, unless the writer sets `updatedAt` itself |
| with `createdAt` but no `updatedAt`, changed in place | **no** |
| `@UpdateTimestamp` under another field name | **no**: the names `updatedAt` and `createdAt` are fixed |

So a migration that rewrites documents through the driver is not in the deltas that
follow it, whereas its line of `KAR_migration` is: after one, start a full by hand
(`POST /backups`). An undated collection is copied whole every 15 minutes: keep such
collections small, or give them dates. A delta also reads every registered
collection with no index on these dates: on a very large base, measure it before
adopting a 15 minute period.

### State

`getState()` returns a `BackupState`, `listArchives()` only its list. Neither
holds a path, a file name or the text of an exception:

| `BackupState` | |
|---|---|
| `running` | a backup is being written |
| `lastAttempt` | `BackupAttempt(date, success)`, `null` until the first attempt finishes. Kept in memory: lost at a restart. The last full if it failed, until a full works, otherwise the most recent attempt: a full that failed is not out of sight 15 minutes later |
| `archives` | list of `BackupArchive`, most recent first |

| `BackupArchive` | |
|---|---|
| `date` | `Instant`, read from the sequence as UTC |
| `size` | in bytes |
| `type` | `FULL`, `DELTA` or `PARTIAL` (`BackupArchiveType`), read from the suffix of the sequence |
| `hasChecksum` | the `.sha256` file is there |

A file `.<name>_tmp` is an archive being written and is not listed. A name that
cannot be parsed, a directory or a symbolic link is left out with a warning in
the log. The date is not validated: the parser is lenient, and an impossible day
it accepts (`2026-02-30`) is listed as the day it resolves to. A date with no
time zone is read as UTC: the archives of the former
`BackupJob` were written in the default time zone of the JVM, which the
applications set to UTC. A folder that cannot be read or does not exist any more
throws `IOException`, not an empty list, which would hide a volume no longer
mounted. Its message names the folder: it must not reach a client.

On a read-only container, the folder must be a volume: the constructor throws
`IOException` when it cannot create it. An existing folder is set to `rwx------`,
with a WARN when that fails: the names of the archives tell the backup times, and
without age recipients their content is in clear.

The constructor reads `BACKUP_AGE_RECIPIENTS` and `BACKUP_AGE_RECIPIENTS_FILE`
([Encryption](#encryption)): with keys it logs at `INFO` the number of
recipients, without them a `WARN` says that the backups are not encrypted. An
invalid key or file makes it throw. The admin page lists the encrypted archives
like the others (`name` ends with `.tar.gz.age`).

The service writes chunks of 4 MiB, about 8 MiB of memory during a backup, so that
the nightly run and the deltas fit on a server already busy with imports.


BackupResource: list and start from an administration page
----------------------------------------------------------

`BackupResource` (`org.atriasoft.archidata.api`) publishes the service:

```java
// at startup, next to the scheduler
BackupResource.setService(backup);
// with the other resources of the application
rc.register(BackupResource.class);
```

Add `BackupResource.class` to the resources given to `AnalyzeApi` to generate the
client. A setter, because Jersey builds the resource by itself and the
generators need the class.

| Route | Answer |
|---|---|
| `GET /backups` | 200 and the `BackupState`, described above |
| `POST /backups` | always a full backup. 202 with an empty body and the backup runs in the background, right after the delta in progress if there is one; 409 if a full is already running or waiting, 507 if the volume has too little free space. Read `GET /backups` to follow it |

**No route exposes the content of an archive.** There is no download, no restore,
no deletion, and no parameter that names a file: an archive holds the password
hashes and the whole catalog (in clear when it is not encrypted, and an encrypted
one is still not meant to leave the server this way), and neither its content, its name nor its
path leave the server. Keep it that way: a new route here is a security decision,
not a convenience. The retention of `BackupService` deletes archives, but it is no
route: nothing a client sends chooses what goes.

- `GET` needs `@RolesAllowed("ADMIN:r")` (`READ` or `READ_WRITE`), `POST` needs
  `@RolesAllowed("ADMIN:rw")` (`READ_WRITE` only), checked by the
  `AuthenticationFilter` of the application: without such a filter the annotation
  is ignored (see [security.md](security.md)), so each route also checks its role
  itself, and an application that forgets the filter gets 403 on both. No token
  answers 401, a token without the role 403, whether the service is configured or
  not. A token in the URI is refused (no `@PermitTokenInURI`).
- A service that was never given answers 503 `Backups are not configured`.
- 409 means wait, 507 means free some space: both carry the usual JSON error
  body, without any number or path.
- Each manual start logs `Manual backup by user <id>: <result>`, `STARTED` at
  `INFO`; `ALREADY_RUNNING`, `INSUFFICIENT_SPACE` and `FAILED` at `WARN`. The
  identifier comes from the `SecurityContext`, never a token. The nightly task
  does not pass here: such a line always names a person.
- A folder that cannot be read, or that disappeared, answers the generic 500 of
  `ExceptionCatcher`, on both routes, which keeps the message in the log. A failed
  backup shows only as `lastAttempt.success = false`.
- The failure of the last attempt is known only until the server restarts.


Reference
---------

`BackupEngine`

| Member | Role |
|---|---|
| `BackupEngine(Path pathToStoreDB, String baseName, EngineBackupType type)` | create an engine |
| `addClass(Class<?>...)` (throws `DataAccessException`), `addCollection(String...)` | register the collections for `store`, `storeDelta`, `snapshot`; registered twice, a collection is written once |
| `setEnableStoreOrRestoreData(boolean)` | include the media folder (default `true`) |
| `setChunkMaxBytes(int)`, `setChunkMaxDocuments(int)` | archive chunk bounds |
| `setRestoreBatchMaxBytes(int)`, `setRestoreBatchMaxDocuments(int)` | `insertMany` batch bounds at restore |
| `setRestoreRelaxedWriteConcern(boolean)` | see above |
| `setRequireChecksum(boolean)` | refuse an archive without `.sha256` sidecar (default `false`: warning) |
| `setAgeRecipients(Collection<String>)` | encrypt the next archives for these `age1...` public keys (empty: clear); an invalid key or a private key throws `IllegalArgumentException` |
| `getAgeRecipients()` / `isEncrypted()` | the recipients, and whether the archives are encrypted |
| `setRestoreIdentities(String)` | content of an age identity file (`key.txt`), in memory only, to restore `.tar.gz.age` archives; `null` forgets it |
| `setRestoreMaxEntryBytes(long)`, `setRestoreMaxTotalBytes(long)`, `setRestoreMaxLineChars(int)` | restore bounds (64 GiB, 1 TiB, 64 Mi characters) |
| `checksumPath(Path)` (static), `SUFFIX_SHA256` | path of the sidecar of an archive |
| `deltaSequence(String, Date)` (static) | sequence of a delta that names its full |
| `deleteDeltasAfter(Date)` | delete the deltas dated after a full just written |
| `deleteDeltasExceptLatest()` | delete the deltas of the full of the restore chain, except its delta |
| `store(String)`, `storeDelta(String, Date)` | back up the registered collections (full, delta) |
| `storeDeltaIfChanged(String, Date)` | same as `storeDelta`, returns `null` and keeps nothing when the content is the one of the latest delta |
| `storeAll(String)`, `storeAllDelta(String, Date)` | same on every collection but `system.*`, no registration needed |
| `restoreFile(Path, String)`, `restoreDeltaFile(Path)`, `restore(String sequence)`, `restoreLatest()` | restore from archives |
| `getLastFullBackupDate()`, `getLatestRestoreChain()` | inspect the archive directory |
| `snapshot()`, `snapshotAll()`, `restore(BackupSnapshot)` | in-memory snapshots |
| `parseDateFromSequence(String)`, `parseDateTimeFromSequence(String)` | static sequence parsing |
| `clean(...)`, `cleanDryRun(...)` | retention |
| constants `DEFAULT_CHUNK_MAX_BYTES`, `DEFAULT_CHUNK_MAX_DOCUMENTS`, `DEFAULT_RESTORE_BATCH_MAX_BYTES`, `DEFAULT_RESTORE_BATCH_MAX_DOCUMENTS` | defaults (32 MiB, 100 000, 32 MiB, 10 000) |

All the `store*` methods return the `Date` at which the backup started (`null` for
`storeDeltaIfChanged` when nothing was kept): pass it as `since` of the next delta. `BackupFileInfo` is package-private.


Pitfalls
--------

- The date in the sequence drives everything: an archive whose sequence does
  not start with one of the formats above is invisible to the retention and to
  `restoreLatest()`.
- `getLastFullBackupDate()` reads the sequence as **UTC**. Format your sequences
  in UTC, otherwise `since` is shifted by your offset and a delta can miss
  documents.
- Two backups with the same sequence overwrite each other (`REPLACE_EXISTING`).
- Registration is not automatic for `store` / `storeDelta`: forgetting a
  collection (or `counters` and the migration collection, as karideo's job
  does explicitly) silently leaves it out of the archive. `storeAll` avoids
  the problem.
- `baseName` is the archive prefix only: it does not select a database. The
  "already exists" check of `restoreFile` lists the collections of the database
  of the connection, whatever `baseName` is. Pass the real database name
  (`ConfigBaseVariable.getDBName()`) as prefix, by convention.
- `restoreFile` on a non-empty database does nothing and returns `false`; callers
  that ignore the return value believe the restore happened. `restore(String
  sequence)` throws an `IOException` in that case instead.
- `restoreDeltaFile` performs no consistency check: applying a delta on a
  database that is not the restored base full silently replaces newer documents
  with the archived ones.
- Media are included by default. On a server whose media folder is large or
  managed elsewhere, call `setEnableStoreOrRestoreData(false)`.
- `store()` runs in the calling thread and can take minutes: neither a request
  thread nor the cron task should wait for it, the scheduler has a single
  consumer thread (see [cron.md](cron.md)). `BackupService.startAsync()` and
  `startDeltaAsync()` give it a thread of its own.
