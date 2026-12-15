Security & Authentication
========================

Archidata provides a complete authentication and authorization system based on JWT tokens, with role-based and resource-level access control.


Overview
--------

The security system consists of:
1. **AuthenticationFilter** — a JAX-RS filter that intercepts all requests and validates tokens
2. **JWTWrapper** — handles JWT token generation and validation (RSA 2048-bit in RS256 by default, or EC P-256
   in ES256)
3. **UserByToken** — represents the authenticated user extracted from the token
4. **MySecurityContext** — provides role and permission checks in your endpoints
5. **@RightAllowed** — annotation for fine-grained resource-level access control
6. **RightRoleMapper** — utility for generating rights from role mappings


Authentication Flow
-------------------

```
Client request
    │
    ▼
AuthenticationFilter
    ├── Check @DenyAll → 403 Forbidden
    ├── Check @PermitAll → pass through
    ├── Require @RolesAllowed or @RightAllowed (else 403)
    ├── Extract token from headers or URI
    ├── Validate token (JWT or API key)
    ├── Build UserByToken from claims (roles + rights)
    ├── Check @RolesAllowed → verify roles (OR logic)
    ├── Check @RightAllowed → verify resource right (bitmask)
    ├── Both must pass if both present (AND logic)
    └── Set SecurityContext on the request
    │
    ▼
Your endpoint method
```


Supported Token Formats
-----------------------

The filter accepts tokens in three ways:

| Method | Header / Parameter | Format |
|--------|--------------------|--------|
| Bearer JWT | `Authorization` header | `Bearer <jwt_token>` |
| API Key | `ApiKey` header | `<api_key_token>` |
| API Key in Auth | `Authorization` header | `ApiKey <api_key_token>` |
| URI token | Query parameter | `?Authorization=<token>` (requires `@PermitTokenInURI`) |


Setting Up JWT
--------------

### Generate a local key pair

For standalone servers that issue their own tokens:

```java
// Generate an RSA key pair (RS256) with a base UUID as key id
JWTWrapper.initLocalToken("my-application-uuid");
// Or an EC P-256 key pair (ES256)
JWTWrapper.initLocalToken("my-application-uuid", JWSAlgorithm.ES256);
```

The key pair lives in memory only: a new one is drawn at each call (so at each start), the private key is
never written anywhere, and the tokens signed with the previous key are refused from then on.
`JWTWrapper.SUPPORTED_ALGORITHMS` lists the two algorithms (`RS256`, `ES256`); any other one throws an
`IllegalArgumentException` and keeps the keys in place. `ES256` gives the same token about 256 characters
shorter: its signature takes 86 base64url characters instead of 342 (a user token of karso: 363 characters
instead of 619). The header keeps `typ: JWT` in both cases.

`RS256` stays the default (`JWTWrapper.DEFAULT_SIGNING_ALGORITHM`) because archidata 0.54.4 and older only
check RSA keys: an application on such a version cannot read an EC public key, keeps its previous key and
answers 401 to every token. Switch the SSO to `ES256` only once every application that reads its tokens runs
an archidata that knows it. The switch is an ordinary key rotation: after the restart of the SSO, a token in
the other algorithm asks the applications for a refresh of the public key (see below) and they get the new key,
whatever its type.

### Connect to a remote SSO

For applications that validate tokens issued by a separate SSO server:

```java
JWTWrapper.initLocalTokenRemote("https://sso.example.com/karso/api/", "my-app");
```

`UpdateJwtPublicKey` (a daemon thread) calls it with `SSO_ADDRESS` and refreshes the key every 5 minutes.
The fetch is protected:

- the address must be `https://`; `http://` is accepted only for a loopback host (the name `localhost`, a
  literal IPv4 address `127.x.y.z` or the literal IPv6 `[::1]`, checked without any DNS resolution: a name
  such as `127.evil.example` is not a loopback host), or for any host with `SSO_ALLOW_INSECURE=true`
  (`JWTWrapper.setAllowInsecureSsoAddress(true)` in code): plain HTTP exposes `SSO_TOKEN` and lets anyone
  on the path replace the key, then forge tokens;
- connection timeout 5 s, read timeout 10 s, answer bounded to 64 KiB, redirections not followed (they
  would carry `SSO_TOKEN` elsewhere);
- the key is an RSA key of at least 2048 bits or an EC key on the curve P-256; any other key is refused (an
  EC key on another curve such as P-384 or secp256k1, a symmetric `oct` key, an `OKP` key, a key whose `alg`
  is not the one of its type); the type may change from one fetch to the next; the algorithm and the
  thumbprint of a new key are logged at INFO;
- `SSO_TOKEN` and the answer are never logged.

A refused `SSO_ADDRESS` fails loudly at startup: `new UpdateJwtPublicKey()` throws an
`IllegalStateException` whose message names `SSO_ALLOW_INSECURE` (without it, the key would never be
loaded and every request would answer 401). On a trusted private network, an internal Docker network for
example, allow plain HTTP explicitly; a single WARN is written at startup:

```yaml
services:
  karideo_back_service:
    environment:
      SSO_ADDRESS: http://karso_back_service:80/karso/api/
      SSO_ALLOW_INSECURE: "true"  # internal Docker network only
```

A token with an unknown signature, or signed in the other supported algorithm (`ES256` while the known key is
RSA, or `RS256` while it is EC), asks the thread for an immediate refresh (the SSO may have rotated its
key), at most once per `JWTWrapper.MIN_REFRESH_INTERVAL` (60 s): anonymous clients sending bad tokens
cannot make the server hammer the SSO. Invalid, expired or malformed tokens are logged at WARN without a
stack trace.

### Load a public key directly

For token validation only:

```java
JWTWrapper.initValidateToken(publicKeyString);
```

The key (a JWK) obeys the same rules as a key fetched from the SSO: a key that cannot be parsed or that is
refused is logged at ERROR and the previous key stays. `JWTWrapper.getPublicKeyJava()` returns the key in use
as a `java.security.PublicKey` (an `RSAPublicKey` or an `ECPublicKey`).

### Generate a token

```java
// Roles (high-level: ADMIN, USER, etc.)
final Map<String, Object> roles = new HashMap<>();
final Map<String, Object> appRoles = new HashMap<>();
appRoles.put("ADMIN", PartRight.READ_WRITE.getValue());
appRoles.put("USER", PartRight.READ_WRITE.getValue());
roles.put("myapp", appRoles);

// Rights (fine-grained resource-level: articles, users, etc.)
final Map<String, Object> rights = new HashMap<>();
final Map<String, Object> appRights = new HashMap<>();
appRights.put("articles", PartRight.READ_WRITE.getValue());
appRights.put("users", PartRight.READ.getValue());
rights.put("myapp", appRights);

final String token = JWTWrapper.generateJWToken(
	userId,          // ObjectId: user ID (the only type AuthenticationFilter accepts)
	"john.doe",      // String: user login
	"my-app",        // String: issuer
	"my-app",        // String: application (also written as the standard "aud" claim)
	roles,           // Map<String, Object>: roles map (can be null)
	rights,          // Map<String, Object>: rights map (can be null)
	60               // int: timeout in minutes
);
```

### Extra claims and device tokens

An overload takes a last map of claims of the caller's own (`kind`, `scope`, `dev`, `jti`...):

```java
final String token = JWTWrapper.generateJWToken(ownerId, login, "Karso", "karoto",
		null, null, 15, // no roles, no rights
		Map.of(JWTWrapper.CLAIM_KIND, JWTWrapper.KIND_DEVICE, "scope", "karoto:upload", "dev", deviceId,
				"jti", UUID.randomUUID().toString()));
```

- **Reserved names**: `sub`, `aud`, `iss`, `iat`, `exp`, `nbf`, `login`, `application`, `roles` and `right`
  (`JWTWrapper.RESERVED_CLAIMS`) are refused in the map whatever their case, as are a `null` or blank name, a name
  that starts or ends with a space and a `null` value: `IllegalArgumentException`, nothing is signed. An extra claim
  can therefore never replace the subject, the audience, the dates, the roles or the rights. `kind` is accepted only
  spelt so and with the value `device`, and never together with `roles` or `rights` (a reader that does not know
  `kind` would grant them). The seven-argument method is unchanged.
- **`kind`** tells what the bearer is. Without it, the token is a person's (`UserByToken.TYPE_USER`), as before. With
  `kind=device` (`JWTWrapper.KIND_DEVICE`), `AuthenticationFilter` gives a `UserByToken` of type
  `UserByToken.TYPE_DEVICE`: `oid` = `sub` (the owner of the device), `name` = `login`, and **no role nor right**,
  even if the token carried some. Any other `kind` (unknown text, other case, number) is answered with 401.
- **Default refusal**: a device token is refused (403) by every `@RolesAllowed` and `@RightAllowed` route of the
  default filter, archidata's own `DataResource` routes (`@RolesAllowed("USER")`) included: a device sends its files
  through routes of the application made for it. `MySecurityContext` never grants `USER` to a `TYPE_DEVICE` principal: neither the bare `USER` role
  (granted to any other authenticated caller) nor `application/USER` (granted to any other caller with a roles entry
  for the application), even when a subclass adds roles to it. On a `@PermitAll` route the filter reads no token at
  all: the request goes on as an anonymous one, without security context, exactly as with no token. To accept a
  device on a route, an application overrides `validateJwtToken`, checks its own route annotation and the `scope`
  claim, and adds a dedicated role (such as `DEVICE`) to the principal; resources that look for a person must check
  `getType() == TYPE_USER`.
- A token without `roles` nor `right` (both `null`) has no role either for a person: `application/USER` fails, so
  only `@PermitAll` routes answer.

This serves both kinds of applications (shared catalogues and private data services), but only the private data
services (karoto) issue or accept device tokens for now.


Securing Endpoints
------------------

### @RolesAllowed

Annotation for role-based access control. Every endpoint should have at least one of `@RolesAllowed`, `@RightAllowed`, `@PermitAll`, or `@DenyAll`.

```java
@GET
@Path("/admin/stats")
@RolesAllowed("ADMIN")
public Response getStats() { ... }
```

### @RightAllowed

Annotation for fine-grained resource-level access control. Checks that the user has the required access level for a specific right using bitmask logic.

```java
@GET
@Path("/articles")
@RightAllowed(right = "articles", access = PartRight.READ)
public List<Article> listArticles() { ... }

@PUT
@Path("/articles/{id}")
@RightAllowed(right = "articles", access = PartRight.WRITE)
public Response updateArticle(@PathParam("id") final ObjectId id, final Article data) { ... }
```

### Combining @RolesAllowed and @RightAllowed

When both annotations are present, **both must pass** (AND logic):

```java
@DELETE
@Path("/articles/{id}")
@RolesAllowed("ADMIN")
@RightAllowed(right = "articles", access = PartRight.WRITE)
public Response deleteArticle(@PathParam("id") final ObjectId id) { ... }
// User must be ADMIN AND have articles:WRITE
```

### @PermitAll

Allow anyone: the filter does not read the token at all (no check, no security context), so an anonymous
request, an invalid token and a device token are all let through the same way:

```java
@GET
@Path("/public/info")
@PermitAll
public Response getPublicInfo() { ... }
```

### @DenyAll

Block all access to an endpoint:

```java
@GET
@Path("/disabled")
@DenyAll
public Response disabled() { ... }
```

### @PermitTokenInURI

Allow the token to be passed as a query parameter instead of a header. Useful for download endpoints or streaming where headers cannot be set:

```java
@GET
@Path("/download/{fileId}")
@PermitTokenInURI
@RolesAllowed("USER")
public Response downloadFile(@PathParam("fileId") final ObjectId fileId) { ... }
```

The client sends: `GET /download/abc123?Authorization=Bearer+<token>`


Permission Model
================

### JWT Token Structure

The JWT token contains two separate permission maps:

```json
{
  "sub": "68e6d5bfbc9e2533fd0763a9",
  "login": "john.doe",
  "application": "myapp",
  "iss": "Karso",
  "roles": {
    "myapp": {
      "ADMIN": 3,
      "USER": 3
    }
  },
  "right": {
    "myapp": {
      "articles": 3,
      "users": 1
    }
  },
  "iat": 1774185262,
  "exp": 1774225222
}
```

- **`roles`** — high-level roles (ADMIN, USER) checked by `@RolesAllowed`
- **`right`** — fine-grained resource rights (articles, users) checked by `@RightAllowed`

Both are optional. An endpoint using only `@RolesAllowed` does not require `right` in the token, and vice versa.

### Structure

Both maps share the same hierarchical structure:

```
Map<group, Map<name, PartRight>>
```

### PartRight values

| Value | Name | Description |
|-------|------|-------------|
| 0 | `NONE` | No access |
| 1 | `READ` | Read-only access |
| 2 | `WRITE` | Write-only access |
| 3 | `READ_WRITE` | Full access |

### Role format in @RolesAllowed

The `@RolesAllowed` annotation supports an extended format for fine-grained permission checks:

| Format | Meaning |
|--------|---------|
| `"USER"` | Any authenticated user with at least one group |
| `"admin"` | User has the "admin" role in any group |
| `"myapp/users"` | User has READ_WRITE permission on "users" role in "myapp" group: a bare role is not satisfied by READ or WRITE alone |
| `"myapp/users:r"` | User has READ or READ_WRITE permission on "users" in "myapp" |
| `"myapp/users:w"` | User has WRITE or READ_WRITE permission on "users" in "myapp" |
| `"myapp/users:rw"` | User has READ_WRITE permission on "users" in "myapp" |

Example:

```java
@PUT
@Path("/{id}")
@RolesAllowed("myapp/articles:w")
public Response updateArticle(
		@PathParam("id") final ObjectId id,
		final Article data) { ... }
```


Accessing User Info in Endpoints
================================

### From SecurityContext

```java
@GET
@Path("/me")
@RolesAllowed("USER")
public Response getCurrentUser(@Context final SecurityContext sc) {
	// archidata's own resources read the user through the principal, a GenericContext,
	// and not through a cast of the injected SecurityContext to MySecurityContext.
	final GenericContext ctx = (GenericContext) sc.getUserPrincipal();

	// Get user's ObjectId
	final ObjectId userId = ctx.getUserByToken().getOid();

	// Check group membership (roles)
	final boolean isAdmin = ctx.getUserByToken().groupExist("admin");

	// Check specific role permissions
	final PartRight roleRight = ctx.getUserByToken().getRoleForKey("myapp", "ADMIN");

	// Check a role the way AuthenticationFilter does (application name, then role)
	final boolean canWrite = sc.isUserInRole("myapp/ADMIN:w");

	// Get raw resource right value (the `right` claim)
	final PartRight articlesRight = ctx.getUserByToken().getRightForKey("myapp", "articles");

	return Response.ok(da.getById(User.class, userId)).build();
}
```

### Available methods on MySecurityContext

These are the methods of the class that `AuthenticationFilter` attaches to the request. archidata's own resources
(`DataResource`, `BackupResource`) do not cast the `SecurityContext` they receive through `@Context` to it: they go
through `getUserPrincipal()` (a `GenericContext`, with `getUserByToken()`, `getUserID()` and `getApplicationName()`) and
`isUserInRole(...)`, as above. The javadoc of `GenericContext` says the injected `SecurityContext` is a proxy.

#### Role checking (operates on `roles` claim)

| Method | Returns | Description |
|--------|---------|-------------|
| `getUserID()` | `ObjectId` | The authenticated user's ID |
| `getGroups()` | `Set<String>` | All role group names |
| `groupExist(group)` | `boolean` | Check if user has a specific group |
| `getRightOfRoleInGroup(group, role)` | `PartRight` | Get permission level for a role in a group |
| `checkRightInGroup(group, role, needRead, needWrite)` | `boolean` | Check if user has required read/write access for a role |
| `isUserInRole(role)` | `boolean` | Check role (supports extended format with `:r`, `:w`, `:rw` suffixes) |

#### Resource right checking (operates on `right` claim)

| Method | Returns | Description |
|--------|---------|-------------|
| `hasResourceRight(app, rightName, required)` | `boolean` | Check resource right with bitmask logic: `(user & required) == required` |
| `getResourceRight(app, rightName)` | `PartRight` | Get the raw right value for a resource |

#### On `UserByToken`

`hasRight(group, key, value)` checks a **role**, with the same bitmask logic: `READ_WRITE` satisfies `READ` and `WRITE`,
`READ` does not satisfy `WRITE`. `value` is a `PartRight`, its name, its code (`Long`, `Integer`, whole `Double`), or a
`Boolean` (`true` asks for `READ_WRITE`). `NONE`, `false` and `0` are no right: asking for them answers `false`, even for
a role set to `NONE`. A missing role, or a value that describes no right, answers `false`.

`setRoles` and `setRight` copy the map they receive. `getRight()` is read-only. `getRoles()` stays the live, writable map:
an `AuthenticationFilter` subclass adds the role of an application key with `getRoles().put(...)`.


RightRoleMapper — Generating Rights from Roles
===============================================

The `RightRoleMapper` utility generates fine-grained rights from a user's roles. This is typically used server-side (e.g., in karso) when generating JWT tokens, to automatically compute the `right` claim from the `roles`.

### Configuration

```java
// Define what rights each role grants
final RightRoleMapper mapper = new RightRoleMapper(Map.of(
    "ADMIN", List.of(
        new RightRoleMapper.RightDefinition("articles", PartRight.READ_WRITE),
        new RightRoleMapper.RightDefinition("users", PartRight.READ_WRITE),
        new RightRoleMapper.RightDefinition("settings", PartRight.READ_WRITE)
    ),
    "EDITOR", List.of(
        new RightRoleMapper.RightDefinition("articles", PartRight.READ_WRITE),
        new RightRoleMapper.RightDefinition("users", PartRight.READ)
    ),
    "USER", List.of(
        new RightRoleMapper.RightDefinition("articles", PartRight.READ),
        new RightRoleMapper.RightDefinition("users", PartRight.READ)
    )
));
```

### Usage during token generation

```java
// User has roles: {EDITOR: RW, USER: RW}
final Map<String, PartRight> userRoles = Map.of(
    "EDITOR", PartRight.READ_WRITE,
    "USER", PartRight.READ_WRITE
);

// Generate rights from roles (bitmask OR fusion)
final Map<String, PartRight> rights = mapper.generateRights(userRoles);
// Result: {articles: READ_WRITE, users: READ}

// Use both in token generation
final String token = JWTWrapper.generateJWToken(userId, login, issuer, app,
    rolesMap, rightsMap, timeoutMinutes);
```

The level of each role of the user caps the rights that role gives, with the same meaning as in `MySecurityContext`: the access level of
each definition is combined with the level of the role by bitmask AND.

| Level of the role | Rights it gives |
|---|---|
| `NONE` (or `null`) | none |
| `READ` | the read part of each right (a `WRITE` right is not given) |
| `WRITE` | the write part of each right (a `READ` right is not given) |
| `READ_WRITE` | every right at its own level |

A right left with no access by this cap is not in the result. When multiple roles grant the same right, the capped access levels are merged using bitmask OR (e.g., `READ | WRITE = READ_WRITE`). Unknown roles are ignored.


Registering the Authentication Filter
======================================

In your `WebLauncher`, register the authentication filter with your JAX-RS application:

```java
final ResourceConfig rc = new ResourceConfig();
rc.register(AuthenticationFilter.class);
// ... other registrations
```

> **Note:** Without the filter registered, no authentication or authorization checks are performed.


Complete Example
================

### Model

```java
public class Article extends OIDGenericDataSoftDelete {
	@NotNull
	@Size(max = 200)
	public String title;
	public String content;
	@CheckForeignKey(User.class)
	public ObjectId authorId;
}
```

### Resource

```java
@Path("/articles")
public class ArticleResource {

	@GET
	@RolesAllowed("USER")
	public List<Article> list() throws Exception {
		final DBAccessMongo da = DBAccessMongo.createInterface();
		return da.gets(Article.class,
			new OrderBy(new OrderItem("createdAt", Order.DESC)),
			new Limit(50)
		);
	}

	@POST
	@RolesAllowed("myapp/articles:w")
	public Article create(final Article data, @Context final SecurityContext sc) throws Exception {
		final GenericContext ctx = (GenericContext) sc.getUserPrincipal();
		data.authorId = ctx.getUserByToken().getOid();
		final DBAccessMongo da = DBAccessMongo.createInterface();
		return da.insert(data);
	}

	@GET
	@Path("/{id}")
	@RolesAllowed("USER")
	public Article get(@PathParam("id") final ObjectId id) throws Exception {
		final DBAccessMongo da = DBAccessMongo.createInterface();
		final Article article = da.getById(Article.class, id);
		if (article == null) {
			throw new NotFoundException("Article not found");
		}
		return article;
	}

	@PUT
	@Path("/{id}")
	@RolesAllowed("myapp/articles:w")
	public Response update(
			@PathParam("id") final ObjectId id,
			final Article data) throws Exception {
		final DBAccessMongo da = DBAccessMongo.createInterface();
		da.updateById(data, id, new FilterValue("title", "content"));
		return Response.ok().build();
	}

	@DELETE
	@Path("/{id}")
	@RolesAllowed("ADMIN")
	@RightAllowed(right = "articles", access = PartRight.WRITE)
	public Response delete(@PathParam("id") final ObjectId id) throws Exception {
		final DBAccessMongo da = DBAccessMongo.createInterface();
		da.deleteById(Article.class, id);
		return Response.ok().build();
	}
}
```


Web hardening
=============

What archidata does to protect the API and its users, and what is left to the application.

### Token audience

`JWTWrapper.generateJWToken` writes the standard `aud` claim with the application name, next to the
`application` claim. `AuthenticationFilter` accepts a JWT only when it is meant for the application
name given to its constructor: `aud` must contain it, or, for a token without `aud` (issued by an older
archidata), `application` must equal it. Otherwise the answer is 401. Several applications that trust
the same SSO key therefore no longer accept each other's tokens. `JWTWrapper.validateToken(token,
issuer, application)` does the same check when `application` is not `null`
(`JWTWrapper.isForApplication(claims, application)` exposes it).

Test tokens must name the application of the filter of the test server, as `Common.USER_TOKEN` does
with `TestAuthenticationFilter.APPLICATION_NAME`.

### Token validation

`JWTWrapper.validateToken` first takes the algorithm from the known public key, never from the token:
`RS256` for an RSA key, `ES256` for an EC P-256 key. A token whose header names another algorithm is refused
(`alg=none`, HMAC, `RS384`, `PS256`, `ES384`..., and `RS256` with an EC key or `ES256` with an RSA key), so
that no key can be used with another algorithm than its own. Then it checks the signature, then the
expiration: a token **without** `exp` is refused (it would be valid forever), as is an expired one. A
`nbf` (not before) claim, when present, must not be later than now plus 30 s of clock tolerance
(`JWTWrapper.MAX_CLOCK_SKEW_MS`). Then come the issuer and the audience. There is no revocation list: keep
the token lifetime short.

### Server-side requests (SSRF)

`DataResource.uploadMediaFromUri` (`POST /data/uploadUri`), `DataTools.uploadCoverFromUri` and
`ProxyResource` fetch a URL given by the caller. They go through `SafeHttpFetcher`: only `http` and
`https`, the host resolved once and every address checked by `SsrfGuard.isForbidden` (private,
loopback, link-local, CGNAT, multicast, ULA, NAT64, IPv4-mapped…), the connection opened to that
validated address (no DNS rebinding), no automatic redirection (each `Location` is checked again, 3 at
most), timeouts (5 s to connect, 30 s per read, 120 s in all) and a size limit
(`DataTools.setMaxRemoteDataSize`, 50 MiB by default, checked on the `Content-Length` before reading,
then while reading). `ProxyResource` answers raster images with their type and anything
else as `application/octet-stream`, with `X-Content-Type-Options: nosniff`, and no longer sends
`Access-Control-Allow-Origin: *`. Any server-side fetch of a user-supplied URL in an application
should use `SafeHttpFetcher` too (see [tools](tools.md)).


### Serving uploaded files

A file uploaded by a user and served on the origin of the API must never run there: the front is
usually served by the same server and keeps its token in `localStorage`. `DataResource` (`GET
/data/{oid}`, `/data/{oid}/{name}`, `/data/thumbnail/{oid}`) adds to every answer
`X-Content-Type-Options: nosniff` and `Content-Security-Policy: sandbox; default-src 'none'`, and
`Content-Disposition: attachment` when the type is active (SVG, HTML, XHTML, XML, JavaScript). An
`<img src>` or `<video src>` still renders the file; opening its URL downloads it instead of running it.

Choice: SVG remains accepted for upload (covers), because these headers already keep it from running.
To refuse it, filter the type in the application before calling `DataTools.uploadData`.


### Upload limits

`POST /data/upload` (`DataTools.uploadData`) and `DataTools.uploadCover` stop copying the stream above
`DataTools.setMaxUploadSize` (1 GiB by default) and answer 413. The temporary file of an upload is
always removed (refused type, data already stored, error), and the copy uses a 64 KiB buffer instead of
one of 50 MiB per request. An application that copies a client stream itself should use the bounded
`DataTools.saveTemporaryFile(stream, id, maxSize)`. Grizzly and Jersey do not limit the request body by
themselves: put a limit in the reverse proxy too (`client_max_body_size` for nginx).


### Thumbnails

`GET /data/thumbnail/{oid}` reads the dimensions of a JPEG or PNG from its header before decoding it,
and answers 415 above 20 000 pixels on a side or 100 Mpx in all
(`DataResource.MAX_THUMBNAIL_SOURCE_DIMENSION`, `MAX_THUMBNAIL_SOURCE_PIXELS`): a PNG of a few KiB
can declare a picture of several GiB. The picture is then decoded sub-sampled, at about twice the
thumbnail width. The output is bounded too: its height never exceeds
`DataResource.MAX_THUMBNAIL_HEIGHT_FACTOR` (4) times the thumbnail width, so, for a thumbnail width of 256, a
1 x 20 000 picture gives a thumbnail of 1 x 1024 pixels (both sides scaled down, aspect ratio kept) instead of a raster of
several GiB. The thumbnail is still computed on every request that the browser cache (ETag,
`Cache-Control: private, immutable`) does not absorb: there is no server-side cache.


### Client-controlled values in the logs

A request path (percent-decoded: `%0D%0A` becomes a real CR/LF), a token prefix, an uploaded file name or a
remote URL is written in the logs through `LogSanitizer.clean(...)`, which escapes CR, LF, TAB, the other
control characters and the Unicode format characters (bidi overrides such as U+202E, zero-width
characters) (`\r`, `\n`, `\t`, `\uXXXX`), and doubles the backslash (`\\`) so that an escape sequence cannot
be confused with a literal one: a caller cannot forge log lines. Do the same in application
code for any client string you log (`LOGGER.warn("... {}", LogSanitizer.clean(value))`).


### Static front files

`FrontGeneric` resolves the requested file against the real path of `baseFrontFolder` and compares
normalized `Path`s (`Path.startsWith(Path)`, whole name elements): `../front-old/config.json` is
refused even when the base is `/data/front`, and so is a symbolic link that leads out of the base. The
404 messages no longer repeat the requested name.

`GET <front>/karbone-manifest.json` answers (without authentication, like the rest of the front, and before
any file lookup: it is never replaced by `index.html`)
`{app, version, buildDate, files: [{path, size, sha256, type}]}`: the files the front serves (extensions
`FrontGeneric` knows, lazy chunks included), with paths relative to the front folder, never a link that leads
out of it. Not listed: hidden files and folders (a segment starting with `.`), audio and video (the copy only
holds the code of the front), files above `manifestMaxFileSize` (20 MiB), paths with a character outside
`[A-Za-z0-9._~@+-]`, unreadable folders (a WARN each). It is computed on the first request, one computation at a
time per front (the other requests wait and share it), and kept; at most every `manifestRevalidateMillis` (10 s)
a signature of the folder (count, sizes, newest date, no file read) is compared and the manifest recomputed if it
changed. A failure is kept 5 s. Answered with `Cache-Control: no-cache, no-store`. `index.html` and any file
without a build hash in its name (Vite `name-Ab3dE9fG.js`) are served `no-cache`, so a fresh manifest never meets a
stale page; hashed files keep `max-age=60`. It lists nothing that is not already served, except that a hidden
file stays reachable by its name as before. Set `appName`, `appVersion`
and `appBuildDate` in the constructor of the subclass (the values the application already answers in its health
check); without them `version` is a digest of the listed files and `buildDate` the newest file date. A real file
named `karbone-manifest.json` is shadowed and not listed. Never put a secret in a front bundle.


### CORS

`CORSFilter` reads the allowed origins from `CORS_ALLOWED_ORIGINS` (comma separated, see
[tools](tools.md); `ConfigBaseVariable.setCorsAllowedOrigins` in code):

| `CORS_ALLOWED_ORIGINS` | `Origin` of the request | Answer |
|---|---|---|
| not set | any | `Access-Control-Allow-Origin: *`, no `Access-Control-Allow-Credentials` |
| set | in the list | that origin, `Vary: Origin`, `Access-Control-Allow-Credentials: true` |
| set | not in the list, or absent | no CORS header, only `Vary: Origin` |

With the list set, `Vary: Origin` is on every answer (added once, unless a `Vary` already names
`Origin`): a shared cache never serves the answer made for one origin to another one.

The comparison is exact (scheme, host and port: `https://app.example.com`, without trailing slash).
Methods, allowed and exposed headers are sent only with an allowed origin. Override
`CORSFilter.allowedOrigins()` to take the list from elsewhere.

CORS only concerns browsers: it decides whether a page of another origin may read the answer. A
server-to-server call (another back-end, a script, curl) ignores these headers and is not affected. It
is not an access control either: the endpoints keep their `@RolesAllowed`. Set the list in production
to the origins of the fronts, so that a page of another site visited by a user of the internal network
cannot read the API.

### Error messages

The error answers no longer carry internal details: an unexpected exception, a 5xx
`WebApplicationException` and a raw Jackson error answer `Internal server error`; an invalid request
body names the field or the position only; every 401 of `AuthenticationFilter` says `Missing or invalid
authentication`. The detail is logged with the `oid` of the answer. Messages thrown on purpose
(`FailException`, `InputException`, `SystemException`, validation) are unchanged. See
[error handling](error_handling.md#what-the-client-sees).


### API documentation

`openApiResource` (`/openapi/swagger.json`) and `SwaggerUiExternal` are public (`@PermitAll`) and answer 404
unless `API_DOC_ENABLED=true`. The Swagger UI page loads its scripts and stylesheet from cdnjs with an
`integrity` hash and `crossorigin="anonymous"`: a modified file on the CDN is not run on the origin of the
API.


### Security headers

Register `SecurityHeadersFilter` next to `CORSFilter` (`rc.register(SecurityHeadersFilter.class)`, as the
[sample](../sample/archidata/basic) does). It adds to every answer, unless the resource already set them:

| Header | Value | Why |
|---|---|---|
| `X-Content-Type-Options` | `nosniff` | the browser never guesses an executable type |
| `Referrer-Policy` | `no-referrer` | an API URL (possibly with a token in its query string) never leaks to another site |
| `X-Frame-Options` | `DENY` | no page of the server can be framed (clickjacking) |
| `Strict-Transport-Security` | `max-age=31536000`, over https only | the browser refuses plain http afterwards |

Behind a reverse proxy that terminates TLS, the server sees http and sends no HSTS: let the proxy send it.
The files served by `DataResource` also get a sandbox CSP (see above). A front served by `FrontGeneric` that
needs to be framed must set its own `X-Frame-Options`, or not register the filter.

### Protected fields and the raw driver

The codecs of the MongoDB client of `DbIoMongo` refuse to encode an object of the application holding a
`@DataNotRead` or `@DataEncrypt` field at any depth among the properties the driver writes
(`ProtectedFieldEncodingException`, nothing written): the codecs of the driver ignore these annotations and
would write such a field like any other, a `@DataEncrypt` one in clear. This covers the raw APIs
(`insertBsonDocument`, `updateBsonDocuments`, the driver collection, `Updates`, `Filters`). Decoding through the
driver is unchanged and does not apply the annotations. `ChangeNotificationManager` opens a second client for its
change streams, without this guard: it only reads. See
[Raw access to the driver](database_access.md#raw-access-to-the-driver).

### Secrets in the configuration

`DB_PASSWORD`, `SSO_TOKEN`, `EMAIL_PASSWORD` and `DATA_ENCRYPT_KEY` accept `<NAME>_FILE`, a path to a file
mounted in the container, so that the configuration and `docker inspect` hold no value. A value left in the
environment raises a WARN, and `SECRETS_FILE_ONLY=true` turns it into a refusal to start. An unreadable secret
file stops the startup. Applications read their own secrets with `ConfigBaseVariable.readSecret`. See
[Secrets](tools.md#secrets).

This protects against a value leaking through a read of the configuration, not against an account able to run
`docker exec` in the container.

### Logs

No credential is logged in clear: the JWT is truncated to its first 20 characters when refused,
`SSO_TOKEN` is never logged, and `RESTApiRequest.showIOStream()` masks the `Authorization`, `ApiKey`,
`Cookie` and `Set-Cookie` headers and the `Authorization` / `ApiKey` query parameters
(`RESTApiRequest.maskHeader`, `maskUrl`), and logs the request and response bodies only at TRACE.
`MySecurityContext.getRole` logs the caller at TRACE. The access log of the reverse proxy still records the
token of a `@PermitTokenInURI` request: exclude the query string from it.

### Not handled by archidata

- **Rate limiting**: none (brute force, enumeration, upload floods). Put it in the reverse proxy.
- **Class-level security annotations**: `AuthenticationFilter` only reads `@RolesAllowed`, `@PermitAll`,
  `@RightAllowed` and `@DenyAll` on the method (or the interface method). A method without one is refused
  with 403, even if its class carries one.
  The OpenAPI specification follows the same rule, see
  [Security of the operations](openapi_generation.md#security-of-the-operations).
- **`MySecurityContext.isSecure()`** reflects the scheme seen by Grizzly: behind a TLS proxy it is false.
- **`@RightAllowed(access = PartRight.NONE)`** is granted as soon as the right key exists in the token: it
  protects nothing, use `READ` at least.
- **`ProxyResource`** carries no security annotation, so `AuthenticationFilter` answers 403 to it: subclass it
  and annotate the override to expose it.
- **Token revocation**: none (no `jti` list). A stolen token stays valid until `exp`: keep lifetimes short.


Migration Guide (Breaking Change)
==================================

This is a **breaking change**. All existing JWT tokens become invalid after upgrading.

### 1. JWT Token Format

The `"right"` claim has been renamed to `"roles"`. A new `"right"` claim has been added for fine-grained resource rights.

**Before:**
```json
{
  "right": {"myapp": {"ADMIN": 3, "USER": 3}}
}
```

**After:**
```json
{
  "roles": {"myapp": {"ADMIN": 3, "USER": 3}},
  "right": {"myapp": {"articles": 3, "users": 1}}
}
```

### 2. JWTWrapper API

`generateJWToken()` now takes two separate maps (roles + rights):

**Before:**
```java
JWTWrapper.generateJWToken(userId, login, issuer, app, rights, timeout);
```

**After:**
```java
JWTWrapper.generateJWToken(userId, login, issuer, app, roles, rights, timeout);
// roles and rights can each be null if not needed
```

`createJwtTestToken()` has been removed. Tests now use real RSA keys:

```java
// In your test Common class:
static {
    try {
        JWTWrapper.initLocalToken(null); // Ephemeral RSA key pair
    } catch (final Exception e) {
        throw new RuntimeException("Failed to init JWT keys for tests", e);
    }
}

// The subject must be an ObjectId and the role values PartRight codes:
// AuthenticationFilter rejects a Long subject or Boolean roles (401).
static final String TOKEN = JWTWrapper.generateJWToken(
    new ObjectId("000000000000000000004081"), "test_user", "Karso", "myapp",
    Map.of("myapp", Map.of("USER", PartRight.READ.getValue())), null, 3600);
```

archidata's own tests do the same in `src/test/.../apiExtern/Common.java` (`USER_TOKEN`,
`ADMIN_TOKEN`), with roles keyed by the application name of the test filter.

### 3. UserByToken API

The `right` field has been split into `roles` and `right`:

| Before | After | Description |
|--------|-------|-------------|
| `getRight()` | `getRoles()` | Get the roles map |
| `setRight(map)` | `setRoles(map)` | Set the roles map |
| `getRightForKey(group, key)` | `getRoleForKey(group, key)` | Get a role value |
| — | `getRight()` | Get the fine-grained rights map |
| — | `setRight(map)` | Set the fine-grained rights map |
| — | `getRightForKey(group, key)` | Get a right value |
| `getGroups()` | `getGroups()` | Now operates on roles |
| `groupExist(group)` | `groupExist(group)` | Now operates on roles |

### 4. AuthenticationFilter

- `checkRight()` has been renamed to `checkRole()` (if you override it in a subclass)
- `checkResourceRight()` has been added for `@RightAllowed` checks
- The security guard now accepts `@RolesAllowed` **or** `@RightAllowed` (previously only `@RolesAllowed`)

### 5. AuthenticationFilter subclasses

If your subclass calls `userByToken.getRight().put(...)` to add roles for API key tokens, change to `userByToken.getRoles().put(...)`:

**Before:**
```java
userByToken.getRight().put("myapp", Map.of("APPLICATION", PartRight.READ_WRITE));
```

**After:**
```java
userByToken.getRoles().put("myapp", Map.of("APPLICATION", PartRight.READ_WRITE));
```

### 6. MySecurityContext

`MySecurityContext` has methods for programmatic resource-right checking (`hasResourceRight`, `getResourceRight`).
archidata's own resources do not cast the injected `SecurityContext` to it, which the javadoc of `GenericContext`
describes as a proxy. They read the user through the principal instead:

```java
final GenericContext ctx = (GenericContext) securityContext.getUserPrincipal();
final PartRight level = ctx.getUserByToken().getRightForKey("myapp", "articles");
```

### 7. Test tokens

`createJwtTestToken()` has been removed. Replace with real RSA-signed tokens:

**Before:**
```java
ConfigBaseVariable.testMode = "true";
JWTWrapper.createJwtTestToken(16512, "test_user", "Karso", "myapp",
    Map.of("myapp", Map.of("USER", PartRight.READ)), null);
```

**After:**
```java
// In a static block (before token creation):
JWTWrapper.initLocalToken(null);

// Then generate tokens with real RSA signatures:
JWTWrapper.generateJWToken(new ObjectId(), "test_user", "Karso", "myapp",
    Map.of("myapp", Map.of("USER", PartRight.READ.getValue())), null, 3600);
```

### 8. Force re-login

All users must re-authenticate after this migration. Existing JWT tokens contain `"right"` instead of `"roles"`, so the roles will not be found and access will be denied.
