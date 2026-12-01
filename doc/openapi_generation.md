OpenAPI Generation
==================

Archidata can generate an [OpenAPI 3.0.3](https://spec.openapis.org/oas/v3.0.3) specification directly from your annotated REST resources and data models, without depending on the Swagger library. The generated spec is suitable for API documentation tools (Swagger UI, Redoc) and client code generators.


Quick Start
-----------

### 1. Expose the `/openapi/swagger.json` endpoint

Register the `openApiResource` REST resource in your application and configure it at startup:

```java
AnalyzeApi api = new AnalyzeApi();
api.addAllApi(List.of(
	UserResource.class,
	ArticleResource.class
));
openApiResource.configure(api, "My Application API", "1.0.0");
```

The `openApiResource` class provides a `GET /openapi/swagger.json` endpoint that serves the generated spec as JSON. The result is cached after the first request.

The endpoint, and the Swagger UI page of `SwaggerUiExternal`, are **disabled by default**: they answer 404
unless `API_DOC_ENABLED=true` (`ConfigBaseVariable.setApiDocEnabled("true")`). The specification maps the
whole API for an anonymous caller: enable it in development, or behind a network restriction. The Swagger UI
page loads its files from cdnjs with Subresource Integrity (`integrity` + `crossorigin`).

### 2. Annotate your models and endpoints

Use `@ApiDoc` on your models, fields, and REST methods:

```java
@ApiDoc(description = "An article in the system")
public class Article extends OIDGenericDataSoftDelete {

	@ApiDoc(description = "Article title", example = "Getting Started with Archidata")
	@Size(min = 1, max = 200)
	public String title;

	@ApiDoc(description = "Article content")
	public String content;

	@CheckForeignKey(User.class)
	public ObjectId authorId;
}

@Path("/articles")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class ArticleResource {

	@GET
	@ApiDoc(description = "List all articles", group = "ARTICLES")
	public List<Article> getAll() { ... }

	@GET
	@Path("/{id}")
	@ApiDoc(description = "Get an article by ID", group = "ARTICLES")
	public Article getById(@PathParam("id") ObjectId id) { ... }

	@POST
	@ApiDoc(description = "Create a new article", group = "ARTICLES")
	public Article create(ArticleInput data) { ... }
}
```


Request bodies with validation groups
-------------------------------------

A body parameter written `@Valid @ValidGroup(GroupCreate.class)` (or `GroupUpdate`) is described by an inline schema
that holds only the properties of that group: a property with `@Null(groups = ...)` for the group is left out, and so
is a property marked `@ApiReadOnly` (the server drops it from a request body), inherited ones included. The schema of
the class under `components/schemas`, used for responses and for a body without `@ValidGroup` (a request DTO, a plain
`@Valid`), keeps it, flagged `readOnly: true`. A body written `@ValidGroup(GroupCreate.class)` with no `@Valid` is a
reference to that schema too, so it keeps the property (TypeScript and Python leave it out of their `NV` variant).
A property that a record component or a `@JsonCreator` parameter takes stays in the inline schema: the server does not
drop it.


@ApiDoc Annotation
------------------

`@ApiDoc` is a unified documentation annotation that replaces Swagger's `@Schema` (on classes/fields) and `@Operation` (on methods).

| Target   | Parameters used                     | Replaces             |
|----------|-------------------------------------|----------------------|
| Class    | `description`, `example`            | `@Schema`            |
| Field    | `description`, `example`, `hidden`  | `@Schema`            |
| Method   | `description`, `group`              | `@Operation`         |

See [Data Model - @ApiDoc](data_model.md#apidoc) for the full reference.

### Backward compatibility

When `@ApiDoc` is absent, the generators fall back to Swagger's `@Schema` and `@Operation` annotations with a deprecation warning in the logs. This allows gradual migration.


Auto-Generated Examples
-----------------------

When a field has no explicit `example` in `@ApiDoc`, archidata generates one automatically. The resolution order is:

1. **Explicit example** from `@ApiDoc(example=...)` (highest priority)
2. **Constraint-based** generation from Jakarta Validation annotations
3. **Field-name heuristics** based on the field name
4. **Type-based defaults** (lowest priority)

### Constraint-based examples

| Annotation              | Generated example                        |
|-------------------------|------------------------------------------|
| `@Email`                | `user@example.com`                       |
| `@Size(min=3, max=128)` | String of `min` length (or field-name based) |
| `@Min(0)`               | `0`                                      |
| `@Max(100)`             | `0` (or `max` if `max < 0`)             |
| `@DecimalMin("0.5")`    | `0.5`                                    |

### Field-name heuristics

The generator recognizes common field name patterns. The ones that give a text (email, URL, token, MIME type, hash,
language) only apply to a `String` field. `uri`, `url`, `link`, `href` and `mail` must be a word of the name or the end
of one (`securityUri`, `callbackurl` and `permalink` match, `security` does not), and `sha` a whole word (`sha256`
matches, `shape` does not). An example is written with the JSON type of its
property: `0` and `false` are a number and a boolean, not strings.

| Pattern                                      | Type           | Example                                            |
|----------------------------------------------|----------------|----------------------------------------------------|
| `*email*`, `*mail` (end of a word)           | String         | `user@example.com`                                 |
| `*url`, `*uri`, `*link`, `*href` (end of a word) | String     | `https://example.com/resource`                     |
| `*token*`, `*password*`, `*secret*`          | String         | `abc123xyz789`                                     |
| `*name*`, `*login*`, `*username*`            | String         | `example-name`                                     |
| `*title*`, `*label*`, `*subject*`            | String         | `Example Title`                                    |
| `*description*`, `*comment*`, `*message*`    | String         | `Example description text`                         |
| `*path*`, `*file*`, `*filename*`             | String         | `/data/example-file.dat`                           |
| `sha` (whole word), `*hash*`, `*md5*`        | String         | `e3b0c44298fc1c14...` (SHA-256 of empty)           |
| `codec`                                      | String         | `h264`                                             |
| `language`, `lang`, `locale`                 | String         | `en`                                               |
| `mime`, `type`, `contentType`                | String         | `application/json`                                 |
| `id`, `*Id`                                  | Long           | `123456`                                           |
| `id`, `*Id`                                  | UUID           | `e6b33c1c-d24d-11ee-b616-02420a030102`             |
| `id`, `*Id`                                  | ObjectId       | `507f1f77bcf86cd799439011`                         |
| `*At`, `created*`, `updated*`, `*Time`       | Date/Instant   | `2000-01-23T01:23:45.678Z`                         |
| `*At`, `*Date`                               | LocalDate      | `2000-01-23`                                       |
| `*deleted*`, `*blocked*`, `*archived*`       | Boolean        | `false`                                            |
| `*enabled*`, `*active*`, `*visible*`         | Boolean        | `true`                                             |
| `width`                                      | Integer        | `1920`                                             |
| `height`                                     | Integer        | `1080`                                             |
| `size`, `length`, `count`                    | Integer        | `1024`                                             |
| `*sampleRate*`                               | Integer        | `48000`                                            |
| `channels`                                   | Integer        | `2`                                                |
| `*duration*`                                 | Double         | `120.5`                                            |
| `*frameRate*`, `*fps*`                       | Double         | `29.97`                                            |

### Type-based defaults

| Type              | Example                                    |
|-------------------|--------------------------------------------|
| `String`          | `string`                                   |
| `Boolean`         | `false`                                    |
| `Long`, `Integer` | `0`                                        |
| `Double`, `Float` | `0.0`                                      |
| `UUID`            | `e6b33c1c-d24d-11ee-b616-02420a030102`     |
| `ObjectId`        | `507f1f77bcf86cd799439011`                 |
| `Date`, `Instant` | `2000-01-23T01:23:45.678Z`                 |
| `LocalDate`       | `2000-01-23`                               |
| `LocalTime`       | `01:23:45`                                 |
| `Enum`            | First enum value, as serialized (the value of the method carrying `@JsonValue` when the enum has one) |
| `List`, `Map`     | *(no auto-generation)*                     |


Generated Spec Structure
------------------------

The generator produces a standard OpenAPI 3.0.3 document with:

- **`info`**: title and version from `configure()` parameters
- **`paths`**: one entry per REST endpoint, grouped by path
  - HTTP methods mapped from JAX-RS annotations (`@GET`, `@POST`, `@PUT`, `@PATCH`, `@DELETE`); the archidata
    verbs (`@ARCHIVE`, `@RESTORE`, `@CALL`) are described in [HTTP verbs of archidata](#http-verbs-of-archidata)
  - `operationId`: always `<Resource>_<method>`, unique in the specification (`_2`, `_3`... for the overloads of one
    resource, ordered by HTTP verb, path and parameter types)
  - Parameters from `@PathParam`, `@QueryParam`, `@HeaderParam`
  - `security` and an `**Access:**` line in the description, from the access annotations
    (see [Security of the operations](#security-of-the-operations))
  - Request body for unnamed parameters (POST/PUT body)
  - Multipart support for file uploads
- **`components/schemas`**: one entry per model class and enum
  - Field properties with type, description, example, and constraints
  - `allOf` for class inheritance
  - `$ref` for cross-references between models
  - Enum values listed as an array of strings, or of integers when the enum has an integer `@JsonValue` method (the schema type follows; without `@JsonValue` Jackson sends the name)


Security of the operations
--------------------------

The generator describes what [`AuthenticationFilter`](security.md) does, and it **assumes the application registers
it** (it cannot know: the specification is built from the annotations alone). The filter reads only the annotations
of the method (or of the method of its interface), never the ones of the class, tests `@DenyAll` first and
`@PermitAll` next, and refuses (403) a method that has none of `@PermitAll`, `@RolesAllowed` and `@RightAllowed`.
The `security` of an operation follows the same rules:

| Annotations of the method | `security` | `**Access:**` line |
|---------------------------|------------|--------------------|
| `@PermitAll` (without `@DenyAll`) | `[]`, explicitly public | `Public (no authentication required)` |
| `@RolesAllowed("A")` | `[{"bearerAuth": ["A"]}]` | `Requires role(s): A` |
| `@RolesAllowed({"A", "B"})` | `[{"bearerAuth": ["A"]}, {"bearerAuth": ["B"]}]` | `Requires any of the role(s): A, B` |
| `@RightAllowed(right = "articles", access = PartRight.READ)` | `[{"bearerAuth": ["right:articles:READ"]}]` | `Requires right: articles (READ)` |
| `@RolesAllowed("A")` and a right | `[{"bearerAuth": ["A", "right:articles:WRITE"]}]` | `Requires role(s): A and right: articles (WRITE)` |
| `@RolesAllowed({"A", "B"})` and a right | `[{"bearerAuth": ["A", "right:articles:WRITE"]}, {"bearerAuth": ["B", "right:articles:WRITE"]}]` | `Requires any of the role(s): A, B and right: articles (WRITE)` |
| `@RolesAllowed({})` (no role) | `[{"bearerAuth": []}]`, `x-access: denied` | `Nobody can call it: ...` (401 without a token, 403 with any token) |
| `@DenyAll` | `[{"bearerAuth": []}]`, `x-access: denied` | `Refused to everyone (@DenyAll)...` (403 whatever the token) |
| none of the four | `[{"bearerAuth": []}]`, `x-access: denied` | `Refused to everyone: the method has none of...` (403 whatever the token) |

- The filter accepts **any one** of the roles, and the right too when there is one. In OpenAPI the objects of a
  `security` list are alternatives, while the scopes of one requirement are all needed: so there is **one requirement
  per role**, the right (`right:<name>:<access>`) after the role in each, and a single requirement holding the right
  alone when there is no role.
- Scopes on an `http` bearer scheme deviate from OpenAPI 3.0.3, where the array should be empty. The generator already
  did it for the roles and now does it for the rights. A client that needs the rule reads the `**Access:**` line of
  the description, which is the human-readable source; the scopes are a convenience.
- A refused operation is not public: it requires the bearer scheme, and carries `x-access: denied`, the
  machine-readable marker of a route nobody can call (`@DenyAll`, no annotation, or `@RolesAllowed` without a role).
  The `bearerAuth` scheme is declared in `components/securitySchemes` as soon as one operation is not public.
- `@PermitTokenInURI` (on the method, and on a route that needs a token) adds `x-token-in-uri: true` to the operation
  and a sentence to its description: the token can also be sent in the query parameters `Authorization` and `ApiKey`.
  The scheme describes the `Authorization: Bearer` header only; API keys (`ApiKey`) are not modelled.
- Annotations of the class (`@PermitAll`, `@RolesAllowed`, `@DenyAll` on the resource class) decide nothing: the
  filter ignores them, so does the specification.
- The responses are not changed: the generator documents only the `200` answer, not the `401` and `403` ones.

HTTP verbs of archidata
-----------------------

`@ARCHIVE`, `@RESTORE` and `@CALL` ([custom HTTP methods](annotations.md#custom-http-methods)) are real HTTP
methods named `ARCHIVE`, `RESTORE` and `CALL`: the server answers to them, and the TypeScript and Python clients
generated by archidata send them as they are. A path item of OpenAPI 3.0 has a closed list of methods (`get`, `put`,
`post`, `delete`, `options`, `head`, `patch`, `trace`) and the generator declares 3.0.3, so they are written as follows:

| archidata verb | slot of the standard verb | real verb |
|----------------|---------------------------|-----------|
| `@ARCHIVE`     | `delete`                  | `x-http-method: "ARCHIVE"` on the operation |
| `@RESTORE`     | `patch`                   | `x-http-method: "RESTORE"` on the operation |
| `@CALL`        | `post`                    | `x-http-method: "CALL"` on the operation |

- **When the slot is free on that path**, the operation sits in it (a path with only an `@ARCHIVE` has a `delete`
  operation) and carries `x-http-method`. A generic client reads it as the standard verb of the slot, which is not
  the route the server answers to: a client that must call the archidata route reads `x-http-method`.
- **When a standard operation of the same path already holds the slot** (`@DELETE` and `@ARCHIVE` on `/docs/{id}`,
  `@PATCH` and `@RESTORE`, `@POST` and `@CALL`), the standard operation keeps it, so a generic client calls the right
  route, and the archidata operation is written in the `x-custom-methods` object of the path item, keyed by the real
  verb, with the same `x-http-method`. Generic clients ignore the extension; no operation is lost.
- Two operations of the same archidata verb on one path (overloads told apart by `@Consumes`, for example) take the
  slot, then `x-custom-methods`. A third one cannot be written anywhere: an `ERROR` is logged naming its `operationId`
  and it is left out (the first two are kept). Two **standard** operations with the same verb and path, told apart only
  by `@Consumes`, still overwrite each other (the last one stays), without a log: that is the behaviour that existed
  before, not addressed here.

```json
"/docs/{id}": {
  "delete": { "operationId": "DocResource_delete", "...": "..." },
  "x-custom-methods": {
    "ARCHIVE": { "operationId": "DocResource_archive", "x-http-method": "ARCHIVE", "...": "..." }
  }
}
```

Newer versions of OpenAPI add other places for non-standard methods (an `additionalOperations` object in 3.2, for
example); the generator does not use them, because the document it writes is 3.0.3.


Programmatic Usage
------------------

You can generate the spec programmatically without the REST resource:

```java
AnalyzeApi api = new AnalyzeApi();
api.addAllApi(List.of(UserResource.class, ArticleResource.class));
api.addModel(User.class);
api.addModel(Article.class);

// As a Map tree
Map<String, Object> spec = OpenApiGenerateApi.generate(api, "My API", "1.0.0");

// As a JSON string
String json = OpenApiGenerateApi.generateJson(api, "My API", "1.0.0");
```


Architecture
------------

The OpenAPI generator reuses the same introspection system (`AnalyzeApi`, `ApiGroupModel`, `ApiModel`, `ClassObjectModel`, `ClassEnumModel`) used by the TypeScript and Python client generators. This ensures consistency across all generated outputs.

```
@ApiDoc + JAX-RS annotations
         |
    AnalyzeApi (introspection)
         |
    +----+----+----+
    |    |    |    |
    TS  Python Dot OpenAPI
```
