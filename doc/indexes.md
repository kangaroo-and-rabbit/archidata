# Indexes

Indexes are declared next to the entities and synchronized with the database at startup: what the
code declares is what the database holds — no more accumulating the leftovers of every past
version, and no more index that only exists on the machine where someone created it by hand.

## Declaring

Three equivalent ways, mixable, so a project can keep its declarations where it prefers. All annotations are listed in the [annotations reference](annotations.md).

### On the class — compound indexes

```java
@Index({"companyId", "-createdAt"})          // '-' makes the key descending
@Index(value = "email", unique = true)
public class User extends OIDGenericData {
    public ObjectId companyId;
    public Date createdAt;
    public String email;
}
```

### On a property — the single-key short form

```java
public class User extends OIDGenericData {
    @Indexed(unique = true)
    public String login;

    @Indexed(expireAfterSeconds = 3600)      // TTL: MongoDB removes the document 1h after the date
    public Date sessionExpireAt;
}
```

### Programmatically — type-safe

```java
IndexRegistry.declare(User.class,
        IndexSpec.asc(User::getCompanyId).thenDesc(User::getCreatedAt),
        IndexSpec.asc(User::getEmail).unique());
```

`asc`/`desc` open the specification, `thenAsc`/`thenDesc` append the following keys. Java forbids a
static and an instance method with the same signature, and the distinct names also make the key
order — which matters for a compound index — obvious at the call site.

### Options

| Option | Meaning |
|--------|---------|
| `unique` | rejects duplicated values on the keys |
| `sparse` | skips the documents that do not carry the fields |
| `expireAfterSeconds` | TTL index: requires a single date key |
| `partialFilter` | restricts the index to the documents matching a JSON filter |
| `name` | explicit name, always prefixed by `kar_` |

Field names are the **structural** ones — the name of `@Field("...")` when present, the
same ones `FilterValue` uses. A dotted path indexes inside an embedded sub-document
(`"address.city"`).

> Unicity only exists through a unique index declared here (`@Indexed(unique = true)` or
> `@Index(value = ..., unique = true)`): no other annotation creates an index. The JPA
> `@Column(unique = true)` is not read at all.

## Synchronizing

```java
final IndexEngine indexes = new IndexEngine();
indexes.addClass(User.class, Media.class);
indexes.synchronize();
```

For every registered collection, the engine compares the declarations with what
`listIndexes()` returns and applies the difference:

| Situation | Action |
|---|---|
| declared, missing in the database | **create** |
| declared, present, same definition | nothing |
| declared, present, different definition | **replace** (MongoDB cannot alter an index in place) |
| present, not declared any more | **drop** |
| `_id_` | **never touched** |
| collection not registered | **never touched** |

Creations are applied before drops: a crash in the middle leaves the collection over-indexed —
slow — rather than under-indexed, where queries run without an index at all.

### Same keys, another name or other options

MongoDB refuses to hold two equivalent indexes: the same keys under another name (`@Index(name = ...)`
renamed, a hand-made index on a declared key), or a TTL index whose delay changes (error 85,
`IndexOptionsConflict`). Whether a change of `unique` or `sparse` is accepted next to the old index
depends on the server version (a recent MongoDB accepts both), and an index on the same keys with
another collation is another index. The engine does not guess: it creates the declared index first,
and **only if MongoDB refuses it** (error 85) drops obsolete indexes, right before trying again. It
drops only when it is sure that this removes the conflict; in doubt it drops nothing and MongoDB's
error stands, as it did before. The rule, as coded:

- it looks at **every** existing index with the same keys (order and directions) and the same
  collation as the declared index, whatever its partial filter: MongoDB reads partial filters as
  expressions (`{a: 1}` and `{a: {$eq: 1}}` are one index to it), the engine compares them as
  written, so it cannot tell from a different filter that an index is not the one refused;
- if **any** of them is not an index this run was going to drop anyway (a foreign index kept by
  `setDropUnmanaged(false)`, an index that is declared and kept, `_id_`), or has another partial filter
  than the declared one, **nothing is dropped**: the creation fails with MongoDB's error, and the
  index has to be dropped by hand or the declaration changed;
- otherwise all of them are obsolete indexes with the declared filter (obsolete `kar_*` index, or
  foreign index when `setDropUnmanaged(true)`), and they are dropped one at a time, each followed by a
  new attempt, never all the drops first. Nothing else is dropped.

While the new index is being built, the collection does not hold the old one: the window is the build
of that one index, which can take minutes on a large collection. A unique index does not enforce
unicity during that time, and duplicates written meanwhile can make the build fail. Once an index has
been dropped this way, **anything** that then fails (the build of the new index, a second drop, a
lost connection, any exception) makes the engine rebuild what it dropped, from the definition
`listIndexes` gave, and rethrow the original error (or record it with `setFailFast(false)`); the
message says what was rebuilt and what could not be, and the exception of a rebuild that failed is
added to the original one as suppressed. What really happens then:

- the new index fails on duplicated data: the old index is rebuilt over the data as it is now. A
  non-unique old index is back; an old **unique** index is back only if the data is still unique, and
  if duplicates arrived in the window it is lost, and the message says "COULD NOT be rebuilt" and
  that the collection no longer holds it;
- the connection is lost, the thread is interrupted, or the answer is a write concern error, a timeout
  of the server, a step-down or any other state change (not primary, node recovering, shutdown, or an
  error the driver labels retryable): the engine cannot tell what the collection holds (the build may
  have completed or go on), and the message says the state is unknown. The old index is rebuilt when
  it can be, but after an interruption or a lost connection it may stay gone until the next start,
  which plans from what it finds. Only a plain refusal by the server (duplicate key, bad options...)
  is taken as "the new index does not exist". The interrupt flag of the thread is kept for the caller;
  an `Error` (out of memory...) gets the same rebuild, best effort, before it propagates, and it is not
  recorded in the report;
- the process dies between the drop and the end of the build: nothing can be rebuilt, the next start
  creates the missing index.

A `REPLACE` (the same name with another definition) has always dropped the index before creating it;
when that creation fails, nothing is rebuilt and the message says the old index is gone. To avoid the
window altogether, create the new index by hand before the deployment.

The lock of the `KAR_index` collection has a lease of 120 s that is not renewed: a build longer than
that lets a second instance that starts meanwhile run a synchronization at the same time. That
predates this behaviour, but the early drop makes it matter.

When a declared index cannot be built and nothing was dropped for it (it sits next to the old one),
the obsolete index it was to replace is left in place instead of being dropped at the end of the run,
so that the collection keeps an index on those keys; this only shows with `setFailFast(false)`, since
a failing run stops at once otherwise. The `IndexReport.failures()` entry names the obsolete index that
was kept. The next run plans the replacement again.

Two versions of an application that declare different indexes on the same keys (a rolling deployment
where the old and the new instances start in turn) each drop and rebuild the other's index at every
start, instead of stopping as they used to. The warning about a collection synchronized shortly
before with another fingerprint tells it is happening.

### Reviewing before applying

On a large collection, creating an index is not free. `plan()` computes the whole difference
without touching anything:

```java
final IndexPlan plan = indexes.plan();
if (!plan.isUpToDate()) {
    LOGGER.info("indexes to update:\n{}", plan.describe());
}
```

```
user:
    CREATE kar_companyId_1_createdAt_-1 {"companyId": 1, "createdAt": -1}  <- missing
    REPLACE kar_email_1_3f2a91bc {"email": 1}                              <- definition changed
    DROP kar_oldField_1                                                    <- not declared any more
    DROP kar_label_1                                                       <- not declared any more, replaced by kar_label_1_5e0f38db on the same keys
```

`plan()` always reads the real state of the database, cache or not.

### Where it runs

```java
public void migrateDB() throws Exception {
    migrationEngine.migrateWaitAdmin(new DbConfig());

    final IndexEngine indexes = new IndexEngine();
    indexes.addClass(User.class, Media.class);
    indexes.synchronize();   // after the migrations: they may create or rename collections
}
```

The engine **never reads the migration state**. A server that receives a duplicated database and
never runs the migrations can still bring its indexes up to date — the only thing it needs is the
list of entities, which comes from the code.

## Options of the engine

| Setter | Default | Effect |
|--------|---------|--------|
| `setDropUnmanaged(boolean)` | `true` | drop the indexes the code does not declare |
| `setFailFast(boolean)` | `true` | stop and propagate at the first index that cannot be applied |
| `setUseCache(boolean)` | `true` | skip the collections the cache proves are in sync |
| `setForceCheck(boolean)` | `false` | ignore the cache for this run |

### Foreign indexes

By default the database ends up strictly conform to the code, which means **an index created by
hand is dropped** — including a text or geospatial index, which this engine cannot declare. Two
ways out: `setDropUnmanaged(false)`, which restricts the engine to the `kar_*` indexes and
preserves everything else, or declaring the index in the code.

Managed indexes carry a canonical name prefixed by `kar_`. The name embeds a short hash of the
definition as soon as it cannot be represented literally (options set, dotted path, name too long),
so two different definitions never share a name, and a modified declaration produces a new name —
which is what makes the change be applied instead of leaving a stale index behind.

### Failure

By default, the first index that cannot be created stops the synchronization and propagates a
`DataAccessException` — a unique index rejected by duplicated data is a problem to fix, not to log
while the server starts anyway. `setFailFast(false)` collects the failures in the `IndexReport`
instead, and keeps going. `IndexReport.failures()` has one entry per collection: when several indexes of
a collection fail, their messages are joined with ` | `. When the index had been dropped to make room for the one that fails (see
"Same keys, another name or other options"), the message says so.

## The `KAR_index` collection

The engine caches, per collection, a fingerprint of what it synchronized:

```javascript
{ _id: "user", fingerprint: "a3f1…", indexes: ["kar_email_1"], syncedAt: ISODate(…), owner: "…" }
```

A run whose fingerprint matches skips the collection entirely — no `listIndexes`, no diff. The
fingerprint covers the declarations **and** `dropUnmanaged`, so turning the strict mode on
invalidates a cache written while foreign indexes were tolerated.

Be aware of what this cache is: it records what archidata *believes* it did, not what the database
holds. An index dropped by hand stays invisible until the declarations change. `setForceCheck(true)`
(or dropping the collection) forces a full verification.

The same collection holds a **lock**: two instances starting together do not drop and recreate the
same indexes concurrently — the second one skips its run and logs it. The lease expires after two
minutes, so an instance killed mid-synchronization does not block the next one.

When a collection is synchronized with a fingerprint different from the one written minutes before,
the engine logs a warning: two versions of the code are undoing each other's indexes at every
restart. It does not block — that would prevent a legitimate deployment — but the symptom becomes
visible instead of looking like an unexplained slowness.

## Soft-deleted entities: index only the living documents

An entity with a soft-delete field is read with `{deleted: false}`, so an index covering the whole
collection also indexes documents no query will ever return. A **partial index** holds only the
living ones — smaller, and cheaper to maintain:

```java
@Index(value = {"companyId", "-createdAt"}, partialFilter = "{\"deleted\": false}")
public class Article extends OIDGenericDataSoftDelete { … }
```

Do **not** index the `deleted` field alone. With two possible values it filters almost nothing: on
a collection where most documents are alive, walking the index then fetching 95 % of the documents
in random order costs more than a sequential scan. The soft-delete predicate rides for free on the
indexes of the fields you really query.

> This only works because the predicate is a plain equality. MongoDB uses a partial index only when
> the query implies its filter — an `$or` also accepting the documents without the field implies
> nothing, and such a query falls back to a collection scan. That is why archidata always writes
> the field on insert, and why a document written outside of archidata without it is invisible.

## Limitations

- Only ascending/descending keys are declarable: no text, geospatial, hashed or wildcard index.
  Create those by hand and use `setDropUnmanaged(false)`, otherwise the strict mode removes them.
- The change journal (`ChangeJournalEngine`) creates its own indexes at first use, deliberately:
  it must work without anyone registering its collections here. Do not declare them again through
  `IndexEngine` — the two would fight over the same data with different names.
- An index is created on a collection that does not exist yet, which creates it empty. That is the
  intended behaviour: the collection is born with its indexes.
