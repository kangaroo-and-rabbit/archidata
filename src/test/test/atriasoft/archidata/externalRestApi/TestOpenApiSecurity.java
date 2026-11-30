package test.atriasoft.archidata.externalRestApi;

import java.util.List;
import java.util.Map;

import org.atriasoft.archidata.annotation.security.PermitTokenInURI;
import org.atriasoft.archidata.annotation.security.RightAllowed;
import org.atriasoft.archidata.externalRestApi.AnalyzeApi;
import org.atriasoft.archidata.externalRestApi.OpenApiGenerateApi;
import org.atriasoft.archidata.filter.PartRight;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import jakarta.annotation.security.DenyAll;
import jakarta.annotation.security.PermitAll;
import jakarta.annotation.security.RolesAllowed;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * The {@code security} of an operation follows what {@code AuthenticationFilter} does: only the annotations of the
 * method (or of the method of its interface) count, never the ones of the class; {@code @DenyAll} wins over
 * {@code @PermitAll}; a method with none of {@code @PermitAll}, {@code @RolesAllowed}, {@code @RightAllowed} is
 * refused with 403, so it is not public.
 */
public class TestOpenApiSecurity {

	@Path("/methods")
	@Produces({ MediaType.APPLICATION_JSON })
	public static class MethodResource {
		@GET
		@Path("public")
		@PermitAll
		public String publicRoute() {
			return null;
		}

		@GET
		@Path("undeclared")
		public String undeclared() {
			return null;
		}

		@GET
		@Path("deny")
		@DenyAll
		public String deny() {
			return null;
		}

		@GET
		@Path("denyWins")
		@DenyAll
		@PermitAll
		public String denyAndPermit() {
			return null;
		}

		@GET
		@Path("roles")
		@RolesAllowed({ "ADMIN", "USER" })
		public String roles() {
			return null;
		}

		@GET
		@Path("right")
		@RightAllowed(right = "articles", access = PartRight.READ)
		public String right() {
			return null;
		}

		@GET
		@Path("both")
		@RolesAllowed("ADMIN")
		@RightAllowed(right = "articles", access = PartRight.WRITE)
		public String both() {
			return null;
		}

		@GET
		@Path("anyRoleAndRight")
		@RolesAllowed({ "ADMIN", "USER" })
		@RightAllowed(right = "articles", access = PartRight.WRITE)
		public String anyRoleAndRight() {
			return null;
		}

		@GET
		@Path("noRole")
		@RolesAllowed({})
		public String noRole() {
			return null;
		}

		@GET
		@Path("uri")
		@PermitTokenInURI
		@RolesAllowed("USER")
		public String tokenInUri() {
			return null;
		}

		@GET
		@Path("uriPublic")
		@PermitTokenInURI
		@PermitAll
		public String tokenInUriPublic() {
			return null;
		}
	}

	/** The filter does not read the annotations of the class: they decide nothing. */
	@Path("/classPermit")
	@PermitAll
	@Produces({ MediaType.APPLICATION_JSON })
	public static class ClassPermitResource {
		@GET
		@Path("inherits")
		public String inherits() {
			return null;
		}

		@GET
		@Path("own")
		@RolesAllowed("ADMIN")
		public String own() {
			return null;
		}
	}

	@Path("/classRoles")
	@RolesAllowed("ADMIN")
	@Produces({ MediaType.APPLICATION_JSON })
	public static class ClassRolesResource {
		@GET
		@Path("inherits")
		public String inherits() {
			return null;
		}

		@GET
		@Path("open")
		@PermitAll
		public String open() {
			return null;
		}
	}

	@Path("/classDeny")
	@DenyAll
	@Produces({ MediaType.APPLICATION_JSON })
	public static class ClassDenyResource {
		@GET
		@Path("route")
		@PermitAll
		public String route() {
			return null;
		}
	}

	public interface InterfaceApi {
		@GET
		@Path("route")
		@RolesAllowed("ADMIN")
		String route();
	}

	@Path("/interface")
	@Produces({ MediaType.APPLICATION_JSON })
	public static class InterfaceResource implements InterfaceApi {
		@Override
		public String route() {
			return null;
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> map(final Object value) {
		return (Map<String, Object>) value;
	}

	private static Map<String, Object> spec(final Class<?> resource) throws Exception {
		final AnalyzeApi api = new AnalyzeApi();
		api.addAllApi(List.of(resource));
		return OpenApiGenerateApi.generate(api, "Test", "1.0");
	}

	private static Map<String, Object> operation(final Class<?> resource, final String path) throws Exception {
		return map(map(map(spec(resource).get("paths")).get(path)).get("get"));
	}

	private static void assertPublic(final Map<String, Object> operation) {
		Assertions.assertEquals(List.of(), operation.get("security"));
		Assertions.assertEquals("**Access:** Public (no authentication required)", operation.get("description"));
	}

	private static void assertBearer(final Map<String, Object> operation, final List<String> scopes) {
		Assertions.assertEquals(List.of(Map.of("bearerAuth", scopes)), operation.get("security"));
	}

	/** One requirement per alternative: the requirements of a security list are alternatives. */
	private static void assertAlternatives(final Map<String, Object> operation, final List<List<String>> alternatives) {
		final List<Map<String, Object>> expected = new java.util.ArrayList<>();
		for (final List<String> scopes : alternatives) {
			expected.add(Map.of("bearerAuth", scopes));
		}
		Assertions.assertEquals(expected, operation.get("security"));
	}

	private static void assertNobodyAllowed(final Map<String, Object> operation) {
		assertBearer(operation, List.of());
		Assertions.assertEquals("denied", operation.get("x-access"));
	}

	@Test
	public void testPermitAllIsPublic() throws Exception {
		assertPublic(operation(MethodResource.class, "/methods/public"));
	}

	@Test
	public void testMethodWithoutAnnotationIsRefusedNotPublic() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/undeclared");
		// the filter answers 403 to everybody: no token opens it, but it is not public
		assertBearer(operation, List.of());
		Assertions.assertTrue(((String) operation.get("description")).startsWith("**Access:** Refused to everyone"),
				String.valueOf(operation.get("description")));
	}

	@Test
	public void testDenyAllIsRefusedNotPublic() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/deny");
		assertBearer(operation, List.of());
		Assertions.assertTrue(((String) operation.get("description")).startsWith("**Access:** Refused to everyone"),
				String.valueOf(operation.get("description")));
	}

	@Test
	public void testDenyAllWinsOverPermitAll() throws Exception {
		// AuthenticationFilter tests @DenyAll first
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/denyWins");
		assertBearer(operation, List.of());
		Assertions.assertTrue(((String) operation.get("description")).startsWith("**Access:** Refused to everyone"),
				String.valueOf(operation.get("description")));
	}

	@Test
	public void testRolesAllowedKeepsItsOutput() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/roles");
		// the filter accepts any one of the roles: alternatives, not scopes that are all needed
		assertAlternatives(operation, List.of(List.of("ADMIN"), List.of("USER")));
		Assertions.assertEquals("**Access:** Requires any of the role(s): ADMIN, USER", operation.get("description"));
		Assertions.assertFalse(operation.containsKey("x-access"));
	}

	@Test
	public void testRightAllowedIsDocumented() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/right");
		assertBearer(operation, List.of("right:articles:READ"));
		Assertions.assertEquals("**Access:** Requires right: articles (READ)", operation.get("description"));
	}

	@Test
	public void testRolesAndRightMustBothPass() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/both");
		assertBearer(operation, List.of("ADMIN", "right:articles:WRITE"));
		Assertions.assertEquals("**Access:** Requires role(s): ADMIN and right: articles (WRITE)",
				operation.get("description"));
	}

	@Test
	public void testAnyOfTheRolesAndTheRight() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/anyRoleAndRight");
		assertAlternatives(operation,
				List.of(List.of("ADMIN", "right:articles:WRITE"), List.of("USER", "right:articles:WRITE")));
		Assertions.assertEquals("**Access:** Requires any of the role(s): ADMIN, USER and right: articles (WRITE)",
				operation.get("description"));
	}

	@Test
	public void testRolesAllowedWithoutRoleIsRefused() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/noRole");
		assertNobodyAllowed(operation);
		final String description = (String) operation.get("description");
		Assertions.assertTrue(description.contains("401 without a token and 403 with any token"), description);
		Assertions.assertFalse(description.contains("@DenyAll"), description);
		Assertions.assertFalse(description.contains("whatever the token"), description);
	}

	@Test
	public void testNobodyAllowedIsMarkedForEveryRefusedRoute() throws Exception {
		assertNobodyAllowed(operation(MethodResource.class, "/methods/deny"));
		assertNobodyAllowed(operation(MethodResource.class, "/methods/denyWins"));
		assertNobodyAllowed(operation(MethodResource.class, "/methods/undeclared"));
		Assertions.assertFalse(operation(MethodResource.class, "/methods/public").containsKey("x-access"));
		Assertions.assertFalse(operation(MethodResource.class, "/methods/right").containsKey("x-access"));
	}

	@Test
	public void testTokenInUriIsTold() throws Exception {
		final Map<String, Object> operation = operation(MethodResource.class, "/methods/uri");
		assertBearer(operation, List.of("USER"));
		Assertions.assertTrue(((String) operation.get("description")).contains("query parameter `Authorization`"),
				String.valueOf(operation.get("description")));
		Assertions.assertEquals(Boolean.TRUE, operation.get("x-token-in-uri"));
		// without an annotation on the method nothing is said
		Assertions.assertFalse(operation(MethodResource.class, "/methods/roles").containsKey("x-token-in-uri"));
	}

	@Test
	public void testTokenInUriOfAPublicRouteChangesNothing() throws Exception {
		// @PermitAll does not read the token at all, wherever it is
		assertPublic(operation(MethodResource.class, "/methods/uriPublic"));
	}

	@Test
	public void testClassLevelPermitAllDecidesNothing() throws Exception {
		final Map<String, Object> inherits = operation(ClassPermitResource.class, "/classPermit/inherits");
		assertBearer(inherits, List.of());
		Assertions.assertTrue(((String) inherits.get("description")).startsWith("**Access:** Refused to everyone"),
				String.valueOf(inherits.get("description")));
		assertBearer(operation(ClassPermitResource.class, "/classPermit/own"), List.of("ADMIN"));
	}

	@Test
	public void testClassLevelRolesAllowedDecidesNothing() throws Exception {
		final Map<String, Object> inherits = operation(ClassRolesResource.class, "/classRoles/inherits");
		assertBearer(inherits, List.of());
		Assertions.assertTrue(((String) inherits.get("description")).startsWith("**Access:** Refused to everyone"),
				String.valueOf(inherits.get("description")));
		// the method annotation is the one the filter reads
		assertPublic(operation(ClassRolesResource.class, "/classRoles/open"));
	}

	@Test
	public void testClassLevelDenyAllDecidesNothing() throws Exception {
		assertPublic(operation(ClassDenyResource.class, "/classDeny/route"));
	}

	@Test
	public void testAnnotationOfTheInterfaceMethodCounts() throws Exception {
		assertBearer(operation(InterfaceResource.class, "/interface/route"), List.of("ADMIN"));
	}

	@Test
	public void testSecuritySchemeIsDeclaredForARefusedRoute() throws Exception {
		// a route that requires the bearer scheme in its security needs the scheme in the components
		final Map<String, Object> components = map(spec(ClassPermitResource.class).get("components"));
		Assertions.assertTrue(map(components.get("securitySchemes")).containsKey("bearerAuth"));
	}

	@Test
	public void testNoSecuritySchemeWhenEveryRouteIsPublic() throws Exception {
		final AnalyzeApi api = new AnalyzeApi();
		api.addAllApi(List.of(PublicOnlyResource.class));
		final Map<String, Object> components = map(OpenApiGenerateApi.generate(api, "Test", "1.0").get("components"));
		Assertions.assertNull(components.get("securitySchemes"));
	}

	@Path("/publicOnly")
	@Produces({ MediaType.APPLICATION_JSON })
	public static class PublicOnlyResource {
		@GET
		@PermitAll
		public String get() {
			return null;
		}
	}
}
