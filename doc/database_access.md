Database Access
===============

Archidata provides a high-level API for MongoDB operations through `DBAccessMongo`. All CRUD operations use object introspection — you work with Java objects, not raw MongoDB documents.


Getting a Database Connection
-----------------------------

```java
// Default connection (uses ConfigBaseVariable settings)
final DBAccessMongo da = DBAccessMongo.createInterface();

// With explicit configuration
final DbConfig config = new DbConfig();
final DBAccessMongo da = DBAccessMongo.createInterface(config);

// Don't forget to close when done
da.close();
```

For connection reuse within a request, see [Connection Management](connectionManagement.md).


CRUD Operations
---------------

### Insert

```java
final Article article = new Article();
article.title = "Hello World";
article.content = "My first article";
final Article created = da.insert(article);
// created.oid is now set to the auto-generated ObjectId
```

Insert with a user-provided primary key:

```java
article.oid = new ObjectId("507f1f77bcf86cd799439011");
final Article created = da.insert(article, new DirectPrimaryKey());
```

Insert multiple documents:

```java
final List<Article> articles = List.of(article1, article2, article3);
final List<Article> created = da.insertMultiple(articles);
```

### Read

Get a single document by its primary key:

```java
final Article article = da.getById(Article.class, someObjectId);
```

Get the first document matching conditions:

```java
final Article article = da.get(Article.class,
	new Condition(Filters.eq(Article::getTitle, "Hello World"))
);
```

Get all documents matching conditions:

```java
final List<Article> articles = da.gets(Article.class,
	new Condition(Filters.eq(Article::getStatus, "published")),
	OrderBy.desc(Article::getCreatedAt),
	new Limit(10)
);
```

Get all documents (use with caution on large collections):

```java
final List<Article> all = da.getAll(Article.class);
```

### Update

Update specific fields by ID:

```java
final Article updateData = new Article();
updateData.title = "Updated Title";
da.updateById(updateData, articleId, new FilterValue(Article::getTitle));
```

Update all editable fields by ID:

```java
da.updateById(updatedArticle, articleId);
```

Without `FilterValue`, `updateById` writes every editable field (`FilterValue.getEditableFieldsNames`),
and a `null` value removes the field (`$unset`, unless it has an `@InitValue`), except for a relation field declared with the
target entity (to expand it on read): it is skipped when `null` (the stored key and the links stay; clear a relation through a
model typed by the key) and refused when it holds a value (see [Relationship Annotations](data_model.md#relationship-annotations)). The editable fields
exclude the system-managed ones (primary key, timestamps, deleted marker), the `@ApiReadOnly` ones
(see [ForceReadOnlyField](#forcereadonlyfield)) and the **protected** ones: `@DataNotRead` and
`@DataEncrypt`. A standard read leaves a protected field `null` (not projected, or not decrypted), so a
read-then-update would erase it; a full update therefore never touches it. To write a protected field,
name it in a `FilterValue`:

```java
da.updateById(user, userId, new FilterValue("passwordHash"));
```

The same rule protects the hidden fields of **embedded objects** (a standard read leaves their
`@DataNotRead` / `@DataEncrypt` fields `null` too). In a full update (no `FilterValue`, or
`FilterValue.getEditableFieldsNames`), a field whose type holds such fields at any depth is written as
follows:

| Field type | Full update |
|---|---|
| embedded object (POJO, record) | each visible sub-field in dot notation (`credentials.user`, `null` = `$unset`), the protected ones left as stored; recursively for a nested embedded object |
| embedded object set to `null` | `$unset` of the whole object (an explicit `null` deletes it, hidden fields included) |
| `List`, `Set` or `Map` of such objects | **not written** (kept as stored) |

To rewrite such a field as a whole (new list, hidden values included), name it in a `FilterValue`:
`da.updateById(account, id, new FilterValue("history"))`. An embedded object that is not stored yet is
created by its first non-null visible field; an object stored as a BSON `null` (written outside
archidata) makes the dot-notation update fail.

Update documents matching a condition:

```java
final Article updateData = new Article();
updateData.status = "archived";
da.update(updateData,
	new Condition(Filters.eq(Article::getStatus, "draft")),
	new FilterValue(Article::getStatus)
);
```

#### Scoped update and relation side effects

A `Condition` passed to `updateById` is ANDed with the id, which scopes the write (an owner filter, for
example):

```java
da.updateById(body, parentId, new Condition(Filters.eq("ownerId", currentUserId)));
```

Writing a relation field also changes other documents: `@OneToManyDoc` children removed from the list are
deleted or unlinked (`cascadeUpdate`), the ids added are re-parented, and `@ManyToManyDoc` /
`@ManyToOneDoc` links are added to or removed from the remote documents. These **side effects follow the
filter of the update**: the stored document they are computed from is read with the caller's `Condition`,
the id and the soft-delete exclusion, and they run only when the update matched a document. When the
condition matches nothing, or the document is soft-deleted (without `AccessDeletedItems`), the update returns
`0` and no remote document changes.

The side effects are separate writes made after the main update. Inside a `TransactionContext` (see
[Connection Management](connectionManagement.md)) they belong to its transaction; without one, a concurrent
write between the read of the stored document and the update can leave the remote links out of date (a WARN
is logged when that is detected). archidata does not check that the caller may modify the documents a
relation field lists: validate the ids of a client body before the update.

### Delete

Delete by ID (auto-detects soft delete vs hard delete based on the model):

```java
da.deleteById(Article.class, articleId);
```

Delete by condition:

```java
da.delete(Article.class,
	new Condition(Filters.eq(Article::getStatus, "expired"))
);
```

Explicit soft or hard delete:

```java
da.deleteSoftById(Article.class, articleId);  // sets deleted = true
da.deleteHardById(Article.class, articleId);  // removes from MongoDB
```

`deleteSoft` and `deleteSoftById` need a `@DataDeleted` field on the class. On a class without one they throw a
`DataAccessException` (the class has no field marked `@DataDeleted`, `deleteHard` is the call for it) **before
anything is written**: the cascades and the link removals of the relations have not run. `delete` and `deleteById`
are not concerned: they already choose the hard delete for such a class.

### Restore

Undo a soft delete (the model needs a `@DataDeleted` field):

```java
da.restoreById(Article.class, articleId);
da.restore(Article.class, new Condition(Filters.eq(Article::getStatus, "expired")));
```

A restore acts on soft-deleted documents, so it reaches them without `AccessDeletedItems` (the option is accepted
and changes nothing). A document that is not deleted is not matched: it is left as it is, `updatedAt` included, and
the returned count only counts the documents restored. Like any write, `restore` refuses a missing or empty
`Condition` (see below).

### Count and Exists

```java
final long count = da.count(Article.class,
	new Condition(Filters.eq(Article::getStatus, "published"))
);

final boolean exists = da.existsById(Article.class, someId);
```


Query Options
=============

All read, update, and delete methods accept `QueryOption...` as the last parameter. Options can be combined freely.

An option is recognised by its class **or by a subclass of it**: `class OwnerCondition extends Condition` filters a read
and scopes an `updateById` exactly like a `Condition` (the same holds for `FilterValue`, `OrderBy`, `AccessDeletedItems`
and every other option that is not `final`). The "only one" limits below count the subclasses too: an `OwnerCondition`
counts as a `Condition`, a `FilterValue` subclass as a `FilterValue`. `QueryOptions.get(type)` and `exist(type)` follow
the same rule.

### Condition

Adds a WHERE clause to the query. Takes a `Bson` filter built with `Filters` (see [Filters Reference](#filters-reference)).

```java
new Condition(Filters.eq(Article::getStatus, "active"))
new Condition(Filters.gt(User::getAge, 18))
new Condition(Filters.and(
	Filters.eq(User::isActive, true),
	Filters.gt(User::getAge, 18)
))
```

### FilterValue

Whitelist of top-level fields. On a read it becomes the **MongoDB projection**; on an update it selects the fields to write. By default, all non-`@DataNotRead` fields are read. Supports both string-based and type-safe method reference constructors.

```java
// String-based
da.gets(Article.class, new FilterValue("title", "status"));
da.updateById(data, id, new FilterValue("title", "content"));

// Type-safe with method references (recommended — resolves @Field annotations)
da.gets(Article.class, new FilterValue(Article::getTitle, Article::getStatus));
da.updateById(data, id, new FilterValue(Article::getTitle, Article::getContent));
```

### FilterOmit

The opposite of `FilterValue` — blacklist of top-level fields, on reads as well as on updates. Supports method references.

```java
// String-based
da.gets(Article.class, new FilterOmit("content"));

// Type-safe with method references (recommended)
da.gets(Article.class, new FilterOmit(Article::getContent));
```

### Restricting what a read transfers

`FilterValue` / `FilterOmit` are pushed down to MongoDB as a projection: an unselected field is
**never transferred** and never mapped. Use it to leave a heavy field (a long text, a blob, a large
list) in the database when the query does not need it.

```java
// Only title and status travel over the wire:
da.gets(Article.class, new FilterValue(Article::getTitle, Article::getStatus));

// Everything but the heavy body:
da.gets(Article.class, new FilterOmit(Article::getContent));
```

Rules:

- **The primary key is always read**, even under a `FilterOmit` — an entity without its identifier
  could not be updated, deleted, nor linked afterwards.
- **An unknown field name raises a `DataAccessException`.** A typo in a whitelist would otherwise
  read nothing at all, which is much harder to diagnose than an exception.
- **Excluding a relation field also drops its queries.** A `@ManyToOneDoc` / `@OneToManyDoc` field
  that is expanded into its target entity costs an extra query per read; omitting it skips the
  resolution entirely.
- **Field names are the structural ones** — the name used by `@Field("...")` when present,
  which is exactly what the method references resolve to, and the same names updates already use.
- `@DataNotRead` fields (typically `createdAt` / `updatedAt`) stay excluded; `ReadAllColumn` lifts
  that exclusion but does **not** defeat an explicit `FilterValue` whitelist.
- Only one `FilterValue` and one `FilterOmit` per query — a second one raises a `DataAccessException`
  rather than silently picking a winner. When both are given, the omit applies on top of the include.
- The restriction applies to the **top level only**: the entities loaded behind a relation are read
  in full, with their own options.

#### Embedded objects are projected down to their leaf fields

Every read (with or without `FilterValue`) projects an embedded object field by field, by its
declared type, so that what the read does not return does not leave the database, except in a part
transferred whole: a `Map`, and a part cut by the bounds below.

| Declared type of the field | Projection |
| --- | --- |
| a value, `org.bson.Document`, a JDK class, a relation | the field itself, as before |
| an embedded object | the paths of the sub-fields the read returns (`credentials.user`), at any depth |
| an embedded object whose sub-fields are all left out | `credentials._archidata_presence_`: MongoDB answers `{}`, the object is read back empty (and `null` stays `null`) |
| a `List` / `Set` of embedded objects (nested lists included) | its leaf paths (`history.user`) **only when the read leaves a sub-field of the elements out**; whole otherwise |
| a `Map` | whole (its keys are dynamic): the protected sub-fields of its values are transferred, without a log, and the Java read drops them |

Left out of an embedded object: a `@DataNotRead` sub-field without `ReadAllColumn`, a `@DataEncrypt`
sub-field when the decryption is disabled (`DATA_DECRYPT_ENABLE`), a relation of the embedded object
(never read back), and any key the model does not know (written by an older version, see
[Field Types](data_model.md#field-types)). The Java object is the same as before, with two
exceptions: a list projected down to its leaves loses its `null` elements and its elements that are not
sub-documents (MongoDB drops them, so the indexes of the list read back shift), and a value stored with a
type that does not match the model (a string where an object is declared) is read `null` instead of
failing. A full update does not write such a list (the stored one, `null` elements included, stays), but
`FilterValue("history")` rewrites it as read; an index computed on the list read back must not be used for
a positional update (`history.2.user` through `updateBsonDocuments`): compute it on the raw document
(`getBsonDocument`), or match the element by one of its fields.

A `FilterValue` does not make a protected sub-field readable (it restricts the read, it does not open a
protected field): only `ReadAllColumn` and the decryption return it.

Bounds: below 8 levels under the top-level field (a recursive type), or beyond 256 paths for one
field, the position is projected whole; the Java read still drops what it does not return. When the part
projected whole holds a sub-field the read does not return, that sub-field **is transferred** from the
database, and a WARN of `org.atriasoft.archidata.dataAccess.model.LeafProjection` says so, once per entity
field:

```
Field com.app.Account.node (declared com.app.Node) is projected whole at 'node.child.child.child.child.child.child.child.child' because it is deeper than 8 levels, and it holds sub-fields this read does not return (@DataNotRead, @DataEncrypt): they are transferred from the database, then dropped by the Java read
```

(`because it develops into more than 256 projection paths` for the path bound, the position then being the
field itself.) When the part cut holds no protected sub-field, only a DEBUG log is written (`... projected
whole`). The WARN covers these cuts only: a `Map` is transferred whole without one. To transfer nothing protected, make the type shallower or narrower, or move the protected fields out
of the part cut. A field the read decodes with another class because of an `OptionSpecifyType` is projected
by the rule of [OptionSpecifyType](#optionspecifytype); anywhere else the read ignores the option, and so does
the projection.
`DBAccessMongo.generateSelectField(...)` returns these paths, never a path and one of its sub-paths.

The paths of a field read whole depend only on its declared type, `ReadAllColumn` and the decryption flag:
they are computed once per (type, flags) and kept in a bounded cache (4096 entries, emptied by
`DbClassModel.clearCache()` and `setAddOns`); only the dotted paths of a `FilterValue` are resolved on each
read. The DEBUG logs of a field read whole are therefore written once per (type, flags).

```java
// Left at their default value (null / 0), not fetched:
final Article light = da.getById(Article.class, id, new FilterValue(Article::getTitle));
light.getTitle();    // "Hello"
light.getContent();  // null — never transferred
light.getOid();      // present anyway
```

#### Reaching inside an embedded sub-document

A `FilterValue` entry may be a dotted path. Only that part of the sub-document is transferred and the
top-level field is rebuilt partially:

```java
final Article light = da.getById(Article.class, id,
		new FilterValue("author.name", "author.avatar.small"));

light.getAuthor().getName();          // "Alice"
light.getAuthor().getEmail();         // null — never transferred
light.getAuthor().getAvatar().getSmall();  // present
```

- Naming both a field and one of its sub-paths reads the **whole** field — the widest wins
  (`new FilterValue("author", "author.name")` reads all of `author`, down to its leaf fields).
- Paths can go as deep as the document does (`a.b.c`). The path is resolved in the model: through an
  embedded object, the elements of a list (a list does not consume a segment) and a map key; a path
  that ends on an embedded object is projected down to its leaf fields. Below a value,
  `org.bson.Document` or a JDK class, the rest of the path is pushed as it is.
- A segment naming a sub-field the read does not return (`"author.password"` without `ReadAllColumn`)
  or no sub-field of the model is not transferred: the embedded object comes back empty, as before.
- The prefix must be a real field of the entity: `new FilterValue("authr.name")` raises a
  `DataAccessException`.
- **Dotted paths are rejected in a `FilterOmit`**: the projection archidata builds is an inclusion,
  and MongoDB does not allow mixing inclusions and exclusions in a single projection. List what to
  keep with a `FilterValue` instead.
- This works on **embedded** sub-documents (an object, a list or a map of objects stored inside the
  document). A `@ManyToOneDoc` relation is *not* embedded — its target lives in another collection,
  so `"parent.name"` does not restrict the resolution query; the useful lever there is to omit the
  relation entirely, which drops that query.

### OrderBy

Sort results by one or more fields. Supports fluent factory methods with method references.

```java
// String-based
new OrderBy(new OrderItem("createdAt", Order.DESC))
new OrderBy(new OrderItem("status", Order.ASC), new OrderItem("title", Order.ASC))

// Type-safe fluent factory methods (recommended)
OrderBy.desc(Article::getCreatedAt)
OrderBy.asc(Article::getStatus)

// Type-safe OrderItem constructor
new OrderBy(new OrderItem(Article::getStatus, Order.ASC), new OrderItem(Article::getTitle, Order.ASC))
```

### Limit

Limit the number of results:

```java
new Limit(50)
```

The value must be in `1..Limit.getMaxValue()` (10 000 by default, `Limit.setMaxValue(long)` to change
it, up to `Integer.MAX_VALUE`), otherwise the constructor throws `IllegalArgumentException`: MongoDB
reads `0` as "no limit" and a negative value as "one batch". `Skip` accepts `0..Integer.MAX_VALUE`
(`Skip.MAX_VALUE`); neither value is truncated to an `int` any more. Clamp a value that comes from a
client before building the option (`Math.clamp(value, 1, max)`).

### ReadAllColumn

Include fields marked as `@DataNotRead` (such as `createdAt`, `updatedAt`, `deleted`):

```java
da.gets(Article.class, new ReadAllColumn())
```

### AccessDeletedItems

Include soft-deleted documents in query results:

```java
da.gets(Article.class, new AccessDeletedItems())
```

### DirectPrimaryKey

Allow inserting a document with a user-provided primary key (by default, inserting with a non-null primary key throws an exception):

```java
da.insert(article, new DirectPrimaryKey())
```

### DirectData

Insert or update data without auto-managing `_id`, `createdAt`, or `updatedAt`:

```java
da.insert(rawData, new DirectData())
```

### ForceReadOnlyField

Allow updating fields marked as `@ApiReadOnly`:

```java
da.updateById(data, id, new ForceReadOnlyField(), new FilterValue("oid"))
```

### AllowMassOperation

A write (`update`, `delete`, `deleteHard`, `deleteSoft`, `restore`, `updateBsonDocuments`) whose condition
is missing or empty (`new Condition()`, `new Condition(Filters.empty())`, a filter built conditionally that
stayed empty) is refused with a `DataAccessException`. Pass `AllowMassOperation` to target the whole
collection on purpose:

```java
da.updateBsonDocuments("article", new Document("$unset", new Document("legacy", "")), new AllowMassOperation());
```

An empty `Condition` combined with a real one is ignored (the real one applies). Reads are not concerned.

### OverrideTableName

Access a different MongoDB collection than the one defined by the model class:

```java
da.gets(Article.class, new OverrideTableName("articles_archive"))
```

### OptionRenameColumn

Rename a field in the query:

```java
new OptionRenameColumn("fieldName", "newFieldName")
```

### OptionSpecifyType

Gives the class to read for a **primary key declared `Object`** (`@Id public Object _id`), the one
field declared `Object` that the model accepts:

```java
final OptionSpecifyType keyType = new OptionSpecifyType("_id", ObjectId.class);
final Keyed inserted = DataAccess.insert(value, new DirectPrimaryKey(), keyType);
final Keyed read = DataAccess.getById(Keyed.class, id, keyType);
```

Such a key is written as it is once its value is checked to be an `ObjectId`, a `UUID`, a `String`, a
`Long`, an `Integer` or a `Short`. Any other field declared `Object`, as an interface, as an abstract
class or as an unbound type variable (alone or in a `List`, `Set` or `Map`) is refused when the model is
analysed, **with or without** this option (see [Field Types](data_model.md#field-types)).

With `isList`, the option also reads the elements of a `List<X>` field as another class `Y`
(`new OptionSpecifyType("history", Y.class, true)`); without `isList`, on any field not declared `Object`,
the read ignores it. The elements were written by `X`, and the protection of `X` holds: the field is
projected down to the leaf fields of `Y`, less every sub-field that `Y` **or `X`** protects (unless the read
returns it: `ReadAllColumn`, decryption enabled). The two classes are walked side by side on the document
keys: a sub-field only `Y` knows is projected by `Y`; a position `Y` takes whole (a value, a `Map`, a
`Document`) while `X` protects a sub-field below it is projected by `X`; the list is developed as soon as `X`
protects a sub-field of its elements, whether `Y` declares that sub-field or not. What the projection has to
transfer whole (a `Map`, a part cut by the bounds above) is filtered in Java by `X` before `Y` decodes it: a
sub-field `X` protects and the read does not return never reaches `Y`, even when `Y` declares it without
protection.

When the read returns such a sub-field, `Y` decodes the stored value with its own type. A `@DataEncrypt`
sub-field of `X` is stored encrypted: with the decryption enabled, `Y` gets the clear value only when it marks
that sub-field `@DataEncrypt` too; declared as a plain `String`, it gets the stored envelope (the Base64
ciphertext); declared with another type, the read fails (`DataAccessException`).


Type-Safe Utilities
===================

Archidata provides type-safe utilities that resolve method references to database field names, respecting `@Field("...")` annotations. This avoids string typos and provides compile-time safety.

### Fields — Field Name Resolution

`Fields` resolves getter or setter method references to their database field names:

```java
// Single field name
final String fieldName = Fields.of(User::getName);       // -> "name"
final String fieldName = Fields.of(User::getFullName);   // -> "full_name" (if @Field("full_name"))

// List of field names
final List<String> names = Fields.list(User::getName, User::getAge);  // -> ["name", "age"]
```

`Fields` can be used anywhere a field name string is needed.

### Type-Safe Filters with Filters

`Filters` mirrors the common helpers of `com.mongodb.client.model.Filters` (not the geospatial and bitwise ones, nor `text` with options) and adds method reference support. Its `eq` writes an explicit `$eq`, and a field name starting with `$` is refused:

```java
// String-based (same as MongoDB Filters)
Filters.eq("name", "John")
Filters.gt("age", 18)

// Type-safe with method references (recommended)
Filters.eq(User::getName, "John")
Filters.gt(User::getAge, 18)
Filters.eq(User::isActive, true)

// Combine with logical operators
Filters.and(
	Filters.gt(User::getAge, 18),
	Filters.eq(User::isActive, true)
)
```

### Full Type-Safe Example

```java
final List<User> result = da.gets(User.class,
	new Limit(50),
	OrderBy.desc(User::getName),
	new Condition(Filters.and(
		Filters.exists(User::getEmail),
		Filters.or(
			Filters.in(User::getRole, "admin", "moderator", "editor"),
			Filters.gt(User::getScore, 100)
		)
	))
);

// Type-safe partial update
final User updateData = new User();
updateData.status = "archived";
da.update(updateData,
	new Condition(Filters.eq(User::getStatus, "draft")),
	new FilterValue(User::getStatus)
);
```


Filters Reference
=================

Conditions are built using `Filters` methods. All methods support both string-based and type-safe method reference variants.

### Comparison operators

```java
Filters.eq(User::getName, "John")          // name == "John"
Filters.ne(User::getStatus, "deleted")     // status != "deleted"
Filters.gt(User::getAge, 18)              // age > 18
Filters.gte(User::getAge, 18)             // age >= 18
Filters.lt(User::getAge, 65)              // age < 65
Filters.lte(User::getAge, 65)             // age <= 65
```

### Set membership

```java
Filters.in(User::getStatus, "draft", "review", "published")
Filters.nin(User::getCategory, "spam", "trash")
```

### Null / existence checks

```java
Filters.exists(User::getEmail)             // field exists
Filters.exists(User::getDeletedAt, false)  // field does not exist
```

### Logical operators

```java
Filters.and(
	Filters.eq(User::getStatus, "active"),
	Filters.gte(User::getAge, 18)
)

Filters.or(
	Filters.eq(User::getRole, "admin"),
	Filters.eq(User::getRole, "moderator")
)

Filters.not(Filters.eq(User::isActive, false))
```

### Regex

```java
Filters.regex(User::getEmail, ".*@example\\.com")
Filters.regex(User::getEmail, ".*@example\\.com", "i")  // case insensitive
```

Never pass a client value as a regex pattern (ReDoS, unexpected matches), nor build a
`Filters.where` expression from one (it is JavaScript run by MongoDB). To search a client text, use
`Filters.regexLiteral`, which quotes it with `Pattern.quote`:

```java
Filters.regexLiteral("title", userText)        // "a.b" only matches "a.b"
Filters.regexLiteral("title", userText, "i")   // case insensitive
```

### Values and field names from a client

- `Filters.eq` always produces an explicit `{field: {$eq: value}}`: a `Map` or a `Document` parsed from
  an untyped client JSON is compared as a literal, never read as operators (`{"$ne": null}`...).
- Every string field name given to `Filters` or to `new OrderItem(String, Order)` is checked: no leading
  `$` (`$where`, `$expr`), no NUL character (`IllegalArgumentException`).
- A field name chosen by a client (dynamic filter, sort column) must be checked against the model:
  `Filters.checkFieldName(Article.class, name)` or `OrderItem.ofClientField(Article.class, name, order)`.
  Every segment of a dotted name is resolved: each one must be a field of the entity, or of the embedded
  class reached so far, and none may be `@DataNotRead` / `@DataEncrypt` (filtering or sorting on a hidden
  field reveals its value by dichotomy). That covers the fields of embedded objects
  (`credentials.passwordHash`), of list and set elements (`history.passwordHash`, `history.0.passwordHash`:
  after a list an optional numeric segment is an array index) and of map values (`map.someKey.secret`:
  after a map the next segment is a key, any string). A name that ends on an embedded object, a list, a
  set or a map of objects whose class holds protected fields (`credentials`, `history`) is refused too:
  comparing or sorting the whole sub-document would reach them. The rest of the path is accepted without
  check below an explicit free-form position (`org.bson.Document`, a plain value), below a relation
  field and below a primary key declared `Object`. Refused: a path too deep (more than 64 segments), an ambiguous one (a numeric segment after a
  list of maps whose values hold protected fields), and a path below a class archidata does not model
  (`price.scale` under a `BigDecimal`, `Locale`, `URI`, `LocalDateTime`..., below an array): what it
  holds is not known. Protection follows the
  declared type, as the writer does ([Field Types](data_model.md#field-types)): a field added by a
  subclass of the declared class is never stored, and refused as unknown. An entity with a field declared
  `Object`, as an interface, as an abstract class or as a raw collection cannot be modeled at all:
  `checkFieldName` then throws `IllegalArgumentException("Cannot analyse the model of ...")`.

### Array operators

```java
Filters.all(User::getTags, "java", "mongodb")
Filters.size(User::getTags, 3)
Filters.elemMatch(User::getTags, Filters.gt("value", 10))
```

### Full Example

```java
final List<User> result = da.gets(User.class,
	new Limit(50),
	OrderBy.desc(User::getName),
	new Condition(Filters.and(
		Filters.exists(User::getEmail),
		Filters.or(
			Filters.in(User::getRole, "admin", "moderator", "editor"),
			Filters.gt(User::getScore, 100)
		)
	))
);
```


Collection Management
=====================

```java
// List all collections
final List<String> collections = da.listCollections("prefix");

// Rename a collection
da.renameCollection("old_name", "new_name");

// Drop a database (destructive!)
da.deleteDatabase("database_name");
```


Transactions
============

Archidata supports MongoDB multi-document transactions. See [Connection Management — Transactions](connectionManagement.md#transactions).

## Raw access to the driver

`insertBsonDocument`, `getBsonDocument(s)`, `updateBsonDocuments` and the driver objects reached through
`da.getInterface().getDatabase()` bypass the model: archidata neither checks nor converts what they write
(the allowlist of a `Document` field, see [Data model](data_model.md), does not apply). One rule still holds:
the codecs of the client of `DbIoMongo` refuse to encode an object of the application that holds a field marked
`@DataNotRead` or `@DataEncrypt`. The codecs of the driver (automatic POJO codec, record codec) ignore these
annotations: they would write such a field like any other, a `@DataEncrypt` one in clear.

The refusal applies wherever the driver meets the object: a typed collection
(`getCollection("account", Account.class).insertOne(account)`), a value put in a `Document`, in
`Updates.set(...)` or in `Filters.eq(...)`, the document of `insertBsonDocument` and the update of
`updateBsonDocuments`. It follows the declared types: a class is refused as soon as it holds such a field at
any depth reachable through the declared types of the properties the driver writes (through `List`, `Map`,
arrays and type arguments), even when the value on that path is `null` or the list empty. These properties are
those of the class model of the driver: a public field, a field or a property with a public getter (checked
through the field and the return type of the getter), of the class or of a superclass, and every component of a
record. A field the driver does not write (`transient`, marked `@BsonIgnore`, private without getter) is not
checked. A value whose
runtime class holds one (a subclass under a field of its base class) is refused too, and so is the value of a
field typed by a type variable (`T value` in a `Wrapper<T>`) whose class holds one. Every entity on an
archidata base model is concerned: `GenericTiming` (so `GenericData`, `OIDGenericData`, `UUIDGenericData` and
their subclasses) carries `@DataNotRead createdAt` and `updatedAt`, the soft-delete bases `@DataNotRead
deleted`.

Nothing is written. The driver API throws a `ProtectedFieldEncodingException`
(`org.atriasoft.archidata.exception`, a `RuntimeException`); `insertBsonDocument` and `updateBsonDocuments`
throw a `DataAccessException` with the same message:

```
The MongoDB driver refuses to encode com.app.Holder: its field 'inner.secret' (com.app.Secretive.secret) is marked @DataNotRead, which the codecs of the driver ignore (the value would be written like any other field). Write the object through DataAccess (insert, updateById...), which applies these annotations, or pass a Document of plain values.
```

Write the entity through `DataAccess`, or build a `Document` of values. An object without such a field is
still encoded by the driver, with all its fields. Decoding is unchanged: a typed collection decodes every field
it finds, protected ones included, since the driver does not know these annotations; read through `DataAccess`
to apply them. `ChangeNotificationManager` opens its own client for its change streams (`createMongoClient`),
with the default codecs of the driver and without this guard: it only reads.

## Logs of the data layer

At TRACE level, `org.atriasoft.archidata.dataAccess.DBAccessMongo` logs the filter of each read and
every document received. The values of the protected fields (`@DataNotRead`, `@DataEncrypt`) are
replaced by `***` where they stand, by position and not by name: the document is walked with the model, so
the protected fields of embedded objects, of list and set elements and of map values are masked, and so is
a dotted filter key designating one (`credentials.passwordHash`, `history.0.passwordHash`,
`map.someKey.secret`), inside `$and`, `$or`, `$elemMatch` and operator documents. A column renamed by
`OptionRenameColumn` is masked under its new name. Below the root, a key the model does not know (a
field added by a subclass of the declared type, for example) is masked too. The JSON rendering only runs when TRACE is enabled. The other values (e-mails, tokens compared by a filter...) are logged as they are:
never enable TRACE on this logger in production.
