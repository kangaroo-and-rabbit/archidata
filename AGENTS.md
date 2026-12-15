# AGENTS.md — working on archidata

Guide for AI agents (and humans) who modify the archidata library itself. If you only *use*
archidata in an application, read the [Pitfalls](#pitfalls-when-using-archidata) section, then
`llms.txt` (index) or `META-INF/archidata/llms-full.txt` inside the jar (the full documentation
of that exact version).

archidata (`org.atria-soft:archidata`, MPL 2.0) is a Java framework for REST servers on
Jakarta JAX-RS (Jersey + Grizzly) backed by MongoDB: entity introspection and CRUD, JWT
security, validation, migrations, indexes, backups, change streams, cron, and generation of
OpenAPI / TypeScript / Python clients. Public mirror: <https://github.com/kangaroo-and-rabbit/archidata>
(branch `develop`). Documentation: `doc/` (start at `doc/index.md`). Reference project that
compiles against the current version: `sample/archidata/basic`.

## Package map

All packages live under `org.atriasoft.archidata` in `src/main/`.

| Package | Content |
| --- | --- |
| `annotation` | Model annotations: `@Collection`, `@Field`, `@Id`, `@InitValue`, `@DataNotRead`, `@DataDeleted`, `@CreationTimestamp`, `@UpdateTimestamp`, `@Index`/`@Indexed`, `@ManyToOneDoc`/`@OneToManyDoc`/`@ManyToManyDoc`, `@DataEncrypt`; `AnnotationTools` (reflection helpers) |
| `annotation.apiGenerator` | `@ApiDoc`, `@ApiReadOnly`, `@ApiGenerationMode` (deprecated), `@ApiOptionalIsNullable`… (client generation) |
| `annotation.checker` | Validation groups (`GroupCreate`, `GroupUpdate`, `GroupRead`, `GroupPersistant`), `@CheckForeignKey`, collection validators |
| `annotation.method` / `annotation.security` / `annotation.filter` | `@PaginationContext`, custom HTTP verbs (`@ARCHIVE`, `@RESTORE`, `@CALL`), `@RightAllowed`, `@PermitTokenInURI`, `@DataAccessSingleConnection` |
| `api` | Ready-made JAX-RS resources: `DataResource` (media upload/streaming), `BackupResource` (list and start backups, ADMIN), `openApiResource`, `FrontGeneric`, `ProxyResource`, `MediaStreamer` |
| `backup` | `BackupEngine` (tar.gz full/delta archives, restore), `BackupService` (nightly, manual and 15 minute delta backups of an application, one at a time), `RetentionPolicy`, `BackupSnapshot` |
| `bean` | Bean introspection used by the data layer (internal) |
| `catcher` | JAX-RS exception mappers (`GenericCatcher.addAll(rc)`), `RestErrorResponse` |
| `checker` | `ValidationContext`, `DataAccessConnectionContext` (per-request validation and connection context) |
| `converter` | Jackson / Jakarta param / Mongo codecs for custom types |
| `cron` | `CronScheduler`, `CronTask` (Unix/Vixie cron syntax, numeric fields only) |
| `crypto` | Field encryption back-end of `@DataEncrypt` |
| `dataAccess` | `DataAccess` (static facade), `DBAccessMongo`, `Filters`, `QueryOptions`, `TransactionContext` |
| `dataAccess.options` | Query options: `Condition`, `FilterValue`, `FilterOmit`, `OrderBy`, `Limit`, `Skip`, `AccessDeletedItems`, `ReadAllColumn`, `DirectData`… |
| `dataAccess.model` / `dataAccess.model.codec` / `dataAccess.mongo` / `dataAccess.addOn` | Entity model descriptors, Mongo codecs, relation add-ons, `Pagination<T>` / `PaginationContext` |
| `dataAccess.statistic` | `QueryStatistics` (per-query counters) |
| `dataStreamEvent` | `ChangeNotificationManager` (MongoDB change streams → Java listeners) |
| `db` | `DbConfig`, `DbIo`, `DbIoFactory` (connection pool) |
| `exception` | `FailException`, `InputException`, `DataAccessException`, `SystemException`, `UnAuthorizedException` |
| `externalRestApi` | `AnalyzeApi`, `OpenApiGenerateApi`, `TsGenerateApi`, `PythonGenerateApi`, `DotGenerateApi`, `DrawioGenerateApi` |
| `filter` | `AuthenticationFilter`, `CORSFilter`, `SecurityHeadersFilter`, `OptionFilter`, `PartRight`, `MySecurityContext`, `DataAccessRetentionConnectionFilter` |
| `index` | `IndexEngine` (declare + synchronize MongoDB indexes, `KAR_index` cache) |
| `interceptor` | `ValidGroupInterceptor` (`@ValidGroup`) |
| `journal` | `ChangeJournalEngine` (incremental capture of modified documents) |
| `migration` | `MigrationEngine`, `MigrationStep`, `MigrationInterface` (`KAR_migration` collection) |
| `model` | Base entities (`OIDGenericDataSoftDelete`, `GenericTiming`, `Data`, `User`…), `model.token` (JWT payload records) |
| `pagination` | `PaginationFeature` (offset pagination via HTTP headers + RFC 5988 `Link`) |
| `tools` | `ConfigBaseVariable`, `ContextGenericTools`, `JWTWrapper`, `RESTApi`, `DataTools`, `UuidUtils`, `SsrfGuard`… |

Tests live in `src/test/test/atriasoft/archidata/` (same package layout).

## Build and test

- **Java 25** is the target (`maven.compiler.source/target` = 25). Any newer JDK can build it;
  the default `java` of the machine may be too old, so set `JAVA_HOME` explicitly.
- **Non-standard source paths**: sources in `src/main`, tests in `src/test`, resources in
  `src/resources` and `src/testResources` (not `src/main/java`).
- The `formatter-maven-plugin` runs `validate` (fails on unformatted code). Format with
  `mvn formatter:format`, or skip with `-Dformatter.skip=true`. CheckStyle: `-Dcheckstyle.skip=true`.
- Release signing: skip with `-Dgpg.skip=true` for local builds.
- Applications built on archidata (karso, karideo, karusic…) bind `exec-maven-plugin` to
  `package`, which starts the server: always pass `-Dexec.skip=true` there. archidata itself has
  no exec plugin, so the flag is harmless here and keeps one command for every project.
- `mvn verify` runs SpotBugs (`check`, before the signature): a new finding fails the build and the CI. Fix it; an
  exclusion goes in `spotbugs-exclude.xml` (class + pattern, plus the field or the method unless the pattern is about
  the class itself) with a reason, never a whole category.
  `-Dspotbugs.skip=true` skips it locally.
- Only one `target/` directory is shared: never run two Maven builds of this repository at the
  same time (serialize them, e.g. with `flock`).

```bash
# compile
mvn compile -Dformatter.skip=true -Dcheckstyle.skip=true
# jar without tests (also generates META-INF/archidata/llms-full.txt)
mvn package -DskipTests -Dexec.skip=true -Dformatter.skip=true -Dcheckstyle.skip=true -Dgpg.skip=true
# one test class
mvn test -Dtest=TestTypeScriptApiGeneration -Dformatter.skip=true -Dcheckstyle.skip=true
# install in ~/.m2 for the sample and the applications
mvn install -DskipTests -Dgpg.skip=true
```

Tests need a **local MongoDB replica set** on `localhost:27017` (user `root`, password
`base_db_password`, database `test_db`, dropped at each run): start it with
`env_dev/docker-compose.yml`. The change stream tests require the replica set. The REST tests
start a Grizzly server on `127.0.0.1:12345`. Surefire runs the classes sequentially in one fork:
do not run two test sessions against the same MongoDB at once. Downstream applications
(karso, karideo, karusic, karentory) start their test server on `127.0.0.1:12342`: never run
their back-end tests in parallel either.

## Code conventions

Enforced by `CheckStyle.xml` and `Formatter.xml` at the root:

- No `var`: always write the explicit type.
- `final` on every parameter and local variable.
- `this.` prefix on every instance field access.
- TAB indentation, LF line endings, UTF-8.
- No wildcard imports (`import java.util.*` is rejected).
- Modifier order `public static final` (never `static public` / `final static`).
- Logging through SLF4J: `private static final Logger LOGGER = LoggerFactory.getLogger(X.class);`.
  Never `printStackTrace()` nor `System.out`.
- Utility classes (only static members) have a private constructor (CheckStyle
  `HideUtilityClassConstructor`).
- Javadoc on public classes and methods (`doclint=all` in `maven-javadoc-plugin`).

## Commit format

`[TYPE] (scope) message`, scope optional, message in English, imperative or descriptive:

```
[FEAT] A stream says the size its picture is meant to be shown at
[FIX] (externalRestApi) describe Pagination<T> in the OpenAPI specification
[DOC] (dataStreamEvent) Merge the three change stream pages into one, checked against the code
[DEV-OPS] (dependabot) Bump org.slf4j:jul-to-slf4j
[STYLE] Add a CheckStyle rule on the order of the modifiers
[API,FEAT] Replace the two read-only annotations by a single one
[RELEASE] Release v0.50.2
[VERSION] update dev tag version
```

Types accepted by the CI (`.github/workflows/check-title.yml`, the reference): `API`, `DEV-OPS`, `DOC`,
`FEAT`, `FIX`, `FIX-CI` (a correction that makes a failing CI build again) and `STYLE` (the style tools,
the checker and their rules). `API` marks an incompatible change of the public API: alone, or in front
of another type as `[API,FEAT]` / `[API,FIX]` (`API` always first). `RELEASE` and `VERSION` are the
commits of the release process. The message only uses the characters `A-Z a-z 0-9 : , . ' - ! / _` and
spaces. One subject per commit; no AI attribution line.

## Documentation rules

Every new feature, or change of behaviour, updates the documentation in the same commit:

1. The relevant page in `doc/` (or a new page, linked from `doc/index.md`). Code examples must
   compile; prefer pointing to `sample/archidata/basic` over copying code.
2. `doc/annotations.md` when an annotation is added or changed.
3. `llms.txt` at the root: one link per doc page (absolute GitHub URL on `develop`).
4. A new page in `doc/` must also be added to the ordered list of the
   `embed-llm-documentation` execution in `pom.xml` (one `<llm-page file="doc/xxx.md"/>` line, the
   only place where the order is defined): a page of `doc/` that is not listed FAILS the build.
5. The javadoc of the public classes touched.

The jar ships `META-INF/archidata/llms.txt`, `META-INF/archidata/AGENTS.md` and
`META-INF/archidata/llms-full.txt` (README + `doc/index.md` + every page), generated at
`generate-resources` by `maven-antrun-plugin`.

## Pitfalls when using archidata

Each point was checked against the code; the doc page gives the details.

- **Launcher**: call `GenericCatcher.addAll(rc)` (JSON errors with the right HTTP status) and
  `ContextGenericTools.registerArchidataJson(rc)`. The second one registers the Jackson mapper (ISO dates
  instead of timestamps, archidata modules, and the drop of `@ApiReadOnly` properties of request
  bodies) and the `ValidGroupInterceptor`: without it, `@ValidGroup` is silently ignored and the
  date format changes. Also register `rc.register(SecurityHeadersFilter.class)` (`nosniff`,
  `Referrer-Policy`, `X-Frame-Options`, HSTS over https only; a header already set by a resource is
  kept). See `sample/.../WebLauncher.java`.
- **`@ValidGroup` does not check the `Default` group** (the archidata groups do not extend it):
  also put `@Valid` on the parameter and register Jersey's `ValidationFeature`
  (`@Valid @ValidGroup(GroupCreate.class) final Task task`). See `doc/converters_and_beans.md`.
- **`AuthenticationFilter` answers 403 to any endpoint without `@PermitAll`, `@RolesAllowed` or
  `@RightAllowed`** (and to `@DenyAll`). Conversely, with no authentication filter registered,
  `@RolesAllowed` is ignored: archidata does not register Jersey's `RolesAllowedDynamicFeature`.
  See `doc/security.md`.
- **JWT**: the subject (`sub`) must be an `ObjectId` hex string; the default issuer is `"Karso"`
  (`new AuthenticationFilter(app)`, otherwise pass it); the `roles` / `right` claims are maps
  `{application: {name: code}}` whose values are `PartRight` codes (int `0..3` or the name
  `NONE`/`READ`/`WRITE`/`READ_WRITE`), never `Boolean`. Roles are checked as
  `applicationName/ROLE`.
- **`UserByToken`**: `getRoles()` is the live, writable map (`getRoles().put(...)` adds the role of an application key);
  `getRight()` is read-only; `setRoles` and `setRight` copy the map. `hasRight(group, key, value)` checks a role with
  the same bitmask as `hasResourceRight`. See `doc/security.md`.
- **`createdAt` and `updatedAt` carry `@DataNotRead`**: they are not returned by default reads.
  Use the `ReadAllColumn` option to get them. See `doc/data_model.md`.
- **Mapping annotations are archidata's own** (`org.atriasoft.archidata.annotation`):
  `@Collection("name")` (collection, default: class simple name), `@Field("name")` (field name in
  the document, nothing else), `@Id` (primary key), `@InitValue("...")` (value written on insert
  when `null`). The JPA annotations (`jakarta.persistence`: `@Table`, `@Column`, `@GeneratedValue`,
  `@ManyToOne`...) and a JAX-RS `@DefaultValue` on an entity field are not read: analysing the model
  of an entity that still carries one throws a `DataAccessException` naming the class, the element
  and the replacement. See `doc/annotations.md` and `MIGRATION.md`.
- **Unicity only exists through a unique index**: declare `@Index` / `@Indexed(unique = true)` and
  run `IndexEngine.addClass(...)` + `synchronize()` at startup. See `doc/indexes.md`.
- **`updateById` without `FilterValue` writes every editable field, `null` included** (a null
  field is `$unset`, unless it has an `@InitValue`), **except** the `@DataNotRead` and
  `@DataEncrypt` fields: those are written only when a `FilterValue` names them, and a relation field
  declared with the target entity (expanded on read): skipped when `null` (the stored key stays), refused when it holds
  a value; clear a relation through the key-typed model. The same holds
  inside embedded objects: an embedded object holding such fields is written sub-field by sub-field
  in dot notation (`credentials.user`; the object set to `null` is `$unset`), and a `List`/`Set`/`Map`
  of such objects is **not written** by a full update (name it in a `FilterValue`). Pass
  `new FilterValue(List.of("field1", "field2"))` for a partial update. `update(...)` with a
  `Condition` refuses to run without exactly one `FilterValue`. See `doc/database_access.md`.
- **`@ApiReadOnly`**: a property sent by a client in a request body is ignored (dropped by the
  server JSON provider registered by `registerArchidataJson`; records and `@JsonCreator` constructors are not
  filtered). Server code can still write it with `insert`; `update` needs `ForceReadOnlyField`. In the generated
  clients (TypeScript, Python, OpenAPI) it is left out of the variants for `GroupCreate` and `GroupUpdate` (as if it
  carried `@Null(groups = { GroupCreate.class, GroupUpdate.class })`, base classes included) and kept, flagged
  (`.readonly()`, `frozen=True`, `readOnly: true`), in the read type. A class taken as a body without `@ValidGroup`
  (a DTO, an entity with a plain `@Valid`) is generated as its read type: the property stays there, as in the OpenAPI
  body of a `@ValidGroup` without `@Valid`; the TypeScript and Python `NV` variants leave it out. A record component or
  a `@JsonCreator` parameter is not dropped by the server, so the generators keep it in the variants.
- **`@ApiGenerationMode`** (class, `@Deprecated(since = "0.55.0", forRemoval = true)`): no generator and no server code
  reads its flags: remove it. The `XCreate` / `XUpdate`
  types come from `@Valid @ValidGroup(GroupCreate/GroupUpdate.class)` on the endpoints.
- **`MigrationEngine`**: the history is the `KAR_migration` collection. On an empty database
  only the initialization (`setInit`) runs, and the last migration is recorded as done (the
  migrations `add`ed are never played on a fresh install, so the init must create the final
  state). If the last recorded name is not found (migration renamed), the engine throws a
  `MigrationException` and the startup is blocked. Reverting is not supported: `revertSingle` /
  `revertTo` (both deprecated for removal) throw `UnsupportedOperationException` (write a new forward migration). See
  `doc/migration.md`.
- **SLF4J backend**: archidata's logback is test-scoped on purpose, so no backend comes
  transitively: the application must declare `ch.qos.logback:logback-classic` (or another
  backend), otherwise no log at all.
- **Change streams** (`ChangeNotificationManager`): they require MongoDB running as a replica
  set (a single-node one is fine); only the `FullDocument` mode passed to `start()` counts (the
  per-listener / per-watch mode is always ignored: those overloads are `@Deprecated` and log a
  warning); the retry delay after a failure is fixed (1 s / 5 s, no exponential backoff);
  listeners run synchronously on the collection's worker thread, so a slow listener blocks that
  collection (hand heavy work to an executor); a listener or a client filter that calls a method
  changing the manager (`registerListener`, `unwatchCollection`, `stop()`, `clearAllListeners`...)
  gets an `IllegalStateException` (hand the call to another thread, and do not wait for it in the
  listener); an `Error` thrown by a listener ends the worker of
  that collection (status `STOPPED`, until `unwatchCollection` then `watchCollection`), an
  `Exception` does not; `start()` and `registerListener()` return once the
  change streams are open (a write made after them is notified), `stop()` once its workers have
  ended, the run always stopped: it waits 10 s at most for the listeners (interrupting one still
  running 5 s after its call, leaving behind one that ignores the interrupt), then at least 1 s for
  the workers, then closes an owned client, so 10 s is not a bound on the whole call; while a listener does not return,
  every other call that changes the manager gives up after 10 s with an `IllegalStateException` and
  changes nothing, except `start(otherMode)`, which stops the manager first like `stop()` and, when
  that stop leaves a listener behind, throws saying the manager is now stopped;
  `stop()` clears the listeners and the resume tokens (register them again after a restart).
  See `doc/change_stream.md`.
- **Cron** (`CronScheduler`): the syntax is Unix (Vixie) cron: `*/n` starts at the minimum of
  the field, Sunday is 0 or 7, day-of-month and day-of-week combine with OR. Names (`MON`,
  `JAN`), macros (`@daily`), `L`, `W` and `#` are not supported. A single consumer thread runs
  every task one after the other (a blocking task delays all the others); a run missed while
  the server was down is not caught up; the scheduler is per process (two instances run every
  task twice). See `doc/cron.md`.
- **Tasks of the same minute** run in no defined order (`CronScheduler` keeps them in a hash map). See `doc/cron.md`.
- **Date types**: `OffsetDateTime` fields are persisted as a BSON date and read back in UTC
  (the offset is lost). `LocalDateTime` is not supported by the data layer.
- **`@ApiDoc(hidden = true)`** is honoured by every client generator.
- **REST client** (`tools.RESTApiRequest`): `fetch(Class)` / `fetchList` throw
  `RESTErrorResponseException` on an error status, whereas `fetchString()` / `fetchByte()` are
  raw accessors that do not throw on 4xx/5xx (check the status yourself). `header(key, value)`
  adds a request header.
- **Deprecated**: `tools.PublicKey` (`forRemoval`): use `JWTWrapper.PublicKey`. Every member marked for removal by 0.55.0
  (old names of `ConfigBaseVariable`, `ContextGenericTools.addJsr310`, members unused by archidata...) is listed with its
  replacement in `MIGRATION.md`; they go at the next minor version.
- **`ConfigBaseVariable` reads the environment once, when the class is loaded** (static
  initializer): `System.setenv`-style tricks afterwards have no effect, use the setters before
  the first use (they are locked by `lock()`). `getDBPassword()` throws `IllegalStateException`
  when `DB_PASSWORD` is not set. `DB_ABLE_TO_CREATE` is read with `Boolean.parseBoolean`;
  `getDBPort()` returns an `int` validated in 1..65535 (`DbConfig` takes an `Integer` port). See `doc/tools.md`.
- **Errors with a precise HTTP status**: throw `new FailException(Response.Status.XXX, "message")`
  (the single-argument constructor answers 400), or a JAX-RS `WebApplicationException`
  (`NotFoundException`…). `GenericCatcher.addAll` registers `RequestBodyReaderInterceptor`
  and `RequestBodyExceptionCatcher`: malformed or mistyped JSON in a request body answers 400. Any
  other raw `JacksonException` (server-side parsing, serialization) answers 500
  (`JacksonExceptionCatcher`). `InputExceptionCatcher` reports the real status. See `doc/error_handling.md`.
- **Compile the application with `-parameters`** (`<maven.compiler.parameters>true</maven.compiler.parameters>`),
  otherwise the validation errors name the method arguments `arg0`, `arg1`….
- **A single jar (`jar-with-dependencies`, shade) needs `Multi-Release: true` in its manifest**
  (`<archive><manifestEntries>`): otherwise `hibernate-accessor` (Hibernate Validator 9.2) loads its base classes and
  the server stops at startup on `NoClassDefFoundError: io/smallrye/classfile/ClassFileElement`, which the tests do
  not show. See `doc/TUTORIAL_01_first_install.md`.
- **Relation keys**: the key of a `@ManyToOneDoc`, `@OneToManyDoc` or `@ManyToManyDoc` field is an
  `ObjectId`, a `Long` or a `UUID` (a `List` of them on the collection side), or the target
  entity itself to expand it. Any other type (`String`...) is rejected with an error naming the
  class and the field when the model is analysed. An entity-typed field is read-only: an insert or an update that
  writes a value in it (an empty list included) throws a `DataAccessException` before anything is written, `null`
  is skipped (the stored key stays); write the relation through a key-typed model. See `doc/data_model.md`.
- **An embedded object is written by its declared type**, at any depth (insert, full and partial
  update): a subclass instance stores only the fields of the declared class (one WARN per field and
  class names the dropped fields, never their values). A persisted field declared `Object`, as an
  interface or an abstract class (`Serializable`, `Number`, `JsonNode` included), as a raw
  `List`/`Set`/`Map`, as another `Collection`/`Iterable`, as an array of an application class, or
  as a collection whose element type is one of these or a wildcard (`List<Object>`,
  `Map<String, Object>` included) is refused when the model is
  analysed (`DataAccessException` "Unsupported field type on ..."), library classes walked as
  embedded objects included (one `Object`/interface property of a GeoJSON, `jakarta.*` or JTS class
  blocks the startup, even when always `null`). Use a concrete class (a DTO), or `org.bson.Document`
  for free-form content. `OptionSpecifyType` does not lift the refusal; its one use left is a
  primary key declared `Object`, exempt, whose value must be an `ObjectId`, `UUID`, `String`, `Long`,
  `Integer` or `Short`. The content of a `Document` is checked at write, at any depth, by an
  allowlist: BSON and JDK values (exact class), enums, `Map`s with `String` keys, `Collection`s and
  arrays of them; anything else is refused, an application class (the driver would store its
  `@DataNotRead`/`@DataEncrypt` fields in clear) as well as a JDK wrapper (`Optional`,
  `AtomicReference`, `Map.Entry`) or a Jackson node. A value of an application class written under a
  JDK type archidata does not model (a subclass of `BigDecimal`) is refused. Data stored before stays in the database. See
  `doc/data_model.md` and `MIGRATION.md`.
- **Raw driver writes refuse protected fields**: the MongoDB client of `DbIoMongo` refuses to
  encode an object of the application holding a `@DataNotRead` or `@DataEncrypt` field at any depth
  reachable through the declared types of the properties the driver writes (a `null` value on the path
  included; a `transient` field, a field marked `@BsonIgnore` or a private field without getter is not
  written, so not checked), wherever the driver meets it: a typed collection, a value of a `Document`, `Updates.set`, `Filters.eq`, `insertBsonDocument`,
  `updateBsonDocuments`. It throws `ProtectedFieldEncodingException` (a `DataAccessException` from
  `insertBsonDocument` / `updateBsonDocuments`) and writes nothing. Every entity on an archidata base
  model is concerned (`GenericTiming` carries `@DataNotRead createdAt` / `updatedAt`): write it through
  `DataAccess`, or pass a `Document` of plain values. Decoding through the driver is unchanged (it reads
  the protected fields). The client `ChangeNotificationManager` opens for its change streams has no such
  guard: it only reads. See `doc/database_access.md` ("Raw access to the driver").
- **UUID primary keys** (`UUIDGenericData`, `UUIDGenericDataSoftDelete`) work for reads, filters
  and relations; the key is generated at insertion by `UuidUtils.nextUUID()`.

## Security behaviour of archidata (checked in the code; details in `doc/security.md`, changes in `MIGRATION.md`)

- **CORS**: `CORSFilter` reflects only the origins listed in `CORS_ALLOWED_ORIGINS` (comma
  separated), with `Allow-Credentials: true`. Without the list it sends `*` and no credentials.
  CORS only concerns browsers, not server-to-server calls.
- **Secrets**: `DB_PASSWORD`, `SSO_TOKEN`, `EMAIL_PASSWORD` and `DATA_ENCRYPT_KEY` go through
  `SecretReader`: `<NAME>_FILE` wins over `<NAME>`, an unreadable or empty file fails at startup
  without falling back, a value in the environment raises a WARN and is refused with
  `SECRETS_FILE_ONLY=true`. Applications use `ConfigBaseVariable.readSecret` for their own secrets,
  never `System.getenv`. Never log a secret, only the name of its variable.
- **Swagger and OpenAPI are off by default**: `openApiResource` and `SwaggerUiExternal` answer
  404 unless `API_DOC_ENABLED=true`. The Swagger UI files carry SRI hashes.
- **JWT**: tokens are signed in `RS256` (RSA 2048, the default) or `ES256` (EC P-256,
  `initLocalToken(kid, JWSAlgorithm.ES256)`; archidata 0.54.4 and older cannot read its key); the key is in memory
  only. The algorithm of a token must be the one of the known key (RSA ≥ 2048 bits ↔ `RS256`, EC P-256 ↔ `ES256`),
  any other key or algorithm is refused. The audience is checked. The `aud` claim must list the application name given to
  `AuthenticationFilter`; a token without `aud` is accepted only if its `application` claim equals
  it. `exp` is mandatory and `nbf` is checked. `SSO_ADDRESS` (public key) must be `https://`
  (`http://` only for `localhost` or a literal loopback IP, or for any host with
  `SSO_ALLOW_INSECURE=true`, e.g. `http://karso_back_service:80/karso/api/` on an internal Docker
  network; a single WARN at startup). Without it, such an address makes `new UpdateJwtPublicKey()`
  throw at startup (message naming the variable). The key refresh is rate-limited. Extra claims of
  `generateJWToken(..., extraClaims)` may not use a reserved name (`JWTWrapper.RESERVED_CLAIMS`, any case). A token
  with `kind=device` becomes a `UserByToken.TYPE_DEVICE` without any role (never `USER`); any other `kind` is 401.
- **Limits**: `Limit` goes from 1 to 10 000 (`Limit.setMaxValue`, at most `Integer.MAX_VALUE`),
  `Skip` from 0 to `Integer.MAX_VALUE`. The expansion of relations stops at depth 5
  (`RelationExpansion.setMaxDepth`) and on cycles.
- **Writes without a condition**: `update`, `delete`, `deleteSoft`, `deleteHard`, `restore` and
  `updateBsonDocuments` with a missing or empty `Condition` throw, unless the call carries
  `new AllowMassOperation()`.
- **Relation side effects of an update follow its `Condition`**: `updateById(body, id, new Condition(owner))`
  that matches nothing (or a soft-deleted target, without `AccessDeletedItems`) returns 0 and changes no
  remote document (no cascade, no link added or removed). The ids listed in a relation field of a client body
  are not checked against the caller's rights: validate them. See `doc/database_access.md`.
- **Client-supplied names and values in queries**: validate a field name with
  `Filters.checkFieldName(...)` or build the sort with `OrderItem.ofClientField(...)` (every segment
  of a dotted path is resolved: a protected field of an embedded object is refused); use
  `Filters.regexLiteral(...)` for a client value matched as text (`Filters.regex` keeps the
  pattern as is). `Filters.eq` writes an explicit `$eq`.
- **Upload and download limits** live in `DataTools`: `setMaxUploadSize` (1 GiB by default) and
  `setMaxRemoteDataSize` (50 MiB); beyond them the answer is 413 and the temporary file is
  removed. Remote URLs are fetched by `SafeHttpFetcher` (pinned IP, redirects revalidated).
  `RESTApiRequest` has a connection timeout of 10 s and a request timeout of 120 s by default.
- **Error answers**: a 500 and a 401 carry a generic message and an `oid`; the real cause is in
  the log under that `oid`. Throw a `FailException` for a message meant for the client.
- **Backups**: archives are created `rw-------` with a `<archive>.sha256` file checked at restore;
  they are encrypted with age (`.tar.gz.age`) for the public keys of `BACKUP_AGE_RECIPIENTS` /
  `BACKUP_AGE_RECIPIENTS_FILE`, and stay in clear (all fields, `@DataNotRead` included, WARN at startup) without them.
  The private key never goes on the server: restore offline (`age -d -i key.txt`) or give it in memory at restore
  time (`setRestoreIdentities`). Names, sizes and dates of the archives stay readable: protect the storage folder.
  `BackupResource` lists and starts backups (`ADMIN`) and has no route to download, restore or delete an archive:
  keep it so. `BackupService` applies a `RetentionPolicy` after each full backup that succeeds and at a start refused
  for lack of space (`null` as policy turns it off), which is no route: no client chooses what goes, and `clean` never
  deletes the latest full. See `doc/backup.md`.
- **Database connection**: `DB_TLS` (true to use TLS) and `DB_AUTH_SOURCE` (authentication
  database) exist; a WARN is written once when the DB user is `root`.
- **Reads project embedded objects down to their leaf fields** (by the declared type): a
  `@DataNotRead` sub-field (without `ReadAllColumn`), a `@DataEncrypt` one (decryption disabled), a
  relation of an embedded object and a key unknown to the model are not transferred. A `Map` is read
  whole (the protected sub-fields of its values are transferred without a log, then dropped in Java);
  a `List`/`Set` of embedded objects is developed only when the read hides a sub-field of its
  elements, and then loses its `null` and non-document elements: the indexes of the list read back
  shift, never use them for a positional update (`list.N`). Cut at 8 levels / 256 paths per field
  (read whole): when the part cut holds a protected sub-field, it is transferred and a WARN
  `... is projected whole at '...'` names the entity field (once per field); otherwise DEBUG only.
  `OptionSpecifyType(field, Y, true)` on a `List<X>` projects the leaves of `Y` less what `X` or `Y`
  protects (developed as soon as `X` protects a sub-field of the elements, declared by `Y` or not), and
  filters by `X` in Java what is transferred whole: `Y` never gets a sub-field `X` protects that the
  read does not return. With the decryption enabled, a `@DataEncrypt` sub-field of `X` reaches `Y` as
  stored: the clear value only if `Y` marks it `@DataEncrypt` too, the ciphertext for a plain `String`,
  a failed read for another type. See `doc/database_access.md`.
- **Change streams and the journal**: a change event carries the raw document (`@DataNotRead`
  fields included): never relay it to a client. The change journal leaves `@DataNotRead` fields out.
