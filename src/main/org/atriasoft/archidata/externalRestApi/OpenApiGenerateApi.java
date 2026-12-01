package org.atriasoft.archidata.externalRestApi;

import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.atriasoft.archidata.externalRestApi.model.ApiAccessRule;
import org.atriasoft.archidata.externalRestApi.model.ApiGroupModel;
import org.atriasoft.archidata.externalRestApi.model.ApiModel;
import org.atriasoft.archidata.externalRestApi.model.ClassEnumModel;
import org.atriasoft.archidata.externalRestApi.model.ClassListModel;
import org.atriasoft.archidata.externalRestApi.model.ClassPaginationModel;
import org.atriasoft.archidata.externalRestApi.model.ClassMapModel;
import org.atriasoft.archidata.externalRestApi.model.ClassModel;
import org.atriasoft.archidata.externalRestApi.model.ClassObjectModel;
import org.atriasoft.archidata.externalRestApi.model.ClassObjectModel.FieldProperty;
import org.atriasoft.archidata.externalRestApi.model.ParameterClassModelList;
import org.atriasoft.archidata.externalRestApi.model.RestTypeRequest;
import org.bson.types.ObjectId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

/**
 * Generates an OpenAPI 3.0.3 specification from the {@link AnalyzeApi} introspection data.
 *
 * <p>This generator is independent of the Swagger library — it builds a plain
 * {@code Map<String, Object>} tree that is serialized to JSON via Jackson.
 *
 * <p>The archidata HTTP verbs ({@code ARCHIVE}, {@code RESTORE}, {@code CALL}) are not in the closed list of methods of
 * an OpenAPI 3.0 path item: see {@code doc/openapi_generation.md}.
 */
public class OpenApiGenerateApi {
	/** Logger instance. */
	private static final Logger LOGGER = LoggerFactory.getLogger(OpenApiGenerateApi.class);
	/** Extension of a path item holding the operations of an archidata verb whose standard slot is taken. */
	private static final String EXTENSION_CUSTOM_METHODS = "x-custom-methods";
	/** Extension of an operation of an archidata verb: the real HTTP method of the route. */
	private static final String EXTENSION_HTTP_METHOD = "x-http-method";
	/** Extension of an operation whose method carries {@code @PermitTokenInURI}. */
	private static final String EXTENSION_TOKEN_IN_URI = "x-token-in-uri";
	/** Extension of an operation nobody can call (the filter refuses every request): the value is {@code denied}. */
	private static final String EXTENSION_ACCESS = "x-access";

	private OpenApiGenerateApi() {
		// Utility class
	}

	/**
	 * Generate an OpenAPI 3.0.3 specification as a JSON string.
	 *
	 * @param api   the analyzed API metadata
	 * @param title the API title
	 * @param version the API version
	 * @return the OpenAPI spec as a JSON string
	 * @throws Exception on generation error
	 */
	public static String generateJson(final AnalyzeApi api, final String title, final String version) throws Exception {
		final Map<String, Object> spec = generate(api, title, version);
		final ObjectMapper mapper = new ObjectMapper();
		mapper.enable(SerializationFeature.INDENT_OUTPUT);
		return mapper.writeValueAsString(spec);
	}

	/**
	 * Generate an OpenAPI 3.0.3 specification as a Map tree.
	 *
	 * @param api   the analyzed API metadata
	 * @param title the API title
	 * @param version the API version
	 * @return the OpenAPI spec as a nested Map
	 * @throws Exception on generation error
	 */
	public static Map<String, Object> generate(final AnalyzeApi api, final String title, final String version)
			throws Exception {
		final Map<String, Object> spec = new LinkedHashMap<>();
		spec.put("openapi", "3.0.3");

		// Info
		final Map<String, Object> info = new LinkedHashMap<>();
		info.put("title", title);
		info.put("version", version);
		spec.put("info", info);

		// Paths
		spec.put("paths", buildPaths(api));

		// Components
		final Map<String, Object> components = new LinkedHashMap<>();
		components.put("schemas", buildSchemas(api));
		// Security schemes (bearer auth for every endpoint that is not public)
		if (hasSecuredEndpoints(api)) {
			final Map<String, Object> securitySchemes = new LinkedHashMap<>();
			final Map<String, Object> bearerAuth = new LinkedHashMap<>();
			bearerAuth.put("type", "http");
			bearerAuth.put("scheme", "bearer");
			bearerAuth.put("bearerFormat", "JWT");
			securitySchemes.put("bearerAuth", bearerAuth);
			components.put("securitySchemes", securitySchemes);
		}
		spec.put("components", components);

		return spec;
	}

	// ========== PATHS ==========

	/**
	 * Gives every endpoint an {@code operationId} that is unique in the specification: always
	 * {@code <resource>_<method>}, so that it never changes because another resource gains a method of the same name.
	 * The overloads of a method name of one resource get a counter ({@code _2}, {@code _3}...) in the order of
	 * {@link ApiGroupModel}, which sorts them by HTTP verb, path and parameter types (stable between two JVMs).
	 */
	private static Map<ApiModel, String> buildOperationIds(final AnalyzeApi api) {
		final Map<ApiModel, String> operationIds = new IdentityHashMap<>();
		final Set<String> used = new HashSet<>();
		for (final ApiGroupModel group : api.getAllApi()) {
			for (final ApiModel endpoint : group.interfaces) {
				final String base = group.name + "_" + endpoint.name;
				String operationId = base;
				for (int counter = 2; !used.add(operationId); counter++) {
					operationId = base + "_" + counter;
				}
				operationIds.put(endpoint, operationId);
			}
		}
		return operationIds;
	}

	/**
	 * Builds the {@code paths} object.
	 *
	 * <p>An OpenAPI 3.0 path item has a closed list of methods: the archidata verbs ({@code ARCHIVE}, {@code RESTORE},
	 * {@code CALL}) are written on the slot of the standard verb they stand for ({@code delete}, {@code patch},
	 * {@code post}) and carry {@code x-http-method} with their real HTTP method. When a standard operation of the same
	 * path already uses that slot, it keeps it (a standard client then calls the right route) and the archidata
	 * operation goes to {@code x-custom-methods} of the path item, an object keyed by the real HTTP method. The only
	 * operation left out is an archidata operation whose verb is already taken both in its slot and in
	 * {@code x-custom-methods} of the same path (a third operation of one verb): the first two are kept, the third is
	 * logged with an error naming its {@code operationId}. Two standard operations with the same verb and path (they
	 * differ by {@code @Consumes} only) still overwrite each other without a log: that is the earlier behaviour, not
	 * addressed here.
	 */
	private static Map<String, Object> buildPaths(final AnalyzeApi api) {
		final Map<String, Object> paths = new LinkedHashMap<>();
		final Map<ApiModel, String> operationIds = buildOperationIds(api);
		// The slots taken by a standard verb, whatever the order the methods are visited in.
		final Set<String> standardSlots = new HashSet<>();
		for (final ApiGroupModel group : api.getAllApi()) {
			for (final ApiModel endpoint : group.interfaces) {
				if (!isCustomVerb(endpoint.restTypeRequest)) {
					standardSlots.add(ApiNaming.normalizePath(endpoint.restEndPoint) + " "
							+ toHttpMethod(endpoint.restTypeRequest));
				}
			}
		}
		for (final ApiGroupModel group : api.getAllApi()) {
			for (final ApiModel endpoint : group.interfaces) {
				final String path = ApiNaming.normalizePath(endpoint.restEndPoint);
				@SuppressWarnings("unchecked")
				Map<String, Object> pathItem = (Map<String, Object>) paths.get(path);
				if (pathItem == null) {
					pathItem = new LinkedHashMap<>();
					paths.put(path, pathItem);
				}
				final String httpMethod = toHttpMethod(endpoint.restTypeRequest);
				final Map<String, Object> operation = buildOperation(endpoint, group.name, operationIds.get(endpoint));
				if (!isCustomVerb(endpoint.restTypeRequest)) {
					pathItem.put(httpMethod, operation);
					continue;
				}
				operation.put(EXTENSION_HTTP_METHOD, endpoint.restTypeRequest.name());
				if (!standardSlots.contains(path + " " + httpMethod) && !pathItem.containsKey(httpMethod)) {
					pathItem.put(httpMethod, operation);
					continue;
				}
				@SuppressWarnings("unchecked")
				Map<String, Object> customMethods = (Map<String, Object>) pathItem.get(EXTENSION_CUSTOM_METHODS);
				if (customMethods == null) {
					customMethods = new LinkedHashMap<>();
					pathItem.put(EXTENSION_CUSTOM_METHODS, customMethods);
				}
				final Object already = customMethods.putIfAbsent(endpoint.restTypeRequest.name(), operation);
				if (already != null) {
					LOGGER.error(
							"OpenAPI: the operation {} ({} {}) is NOT in the specification: the operation {} already holds"
									+ " this method of this path",
							operation.get("operationId"), endpoint.restTypeRequest.name(), path,
							((Map<?, ?>) already).get("operationId"));
				}
			}
		}
		return paths;
	}

	private static Map<String, Object> buildOperation(
			final ApiModel endpoint,
			final String groupName,
			final String operationId) {
		final Map<String, Object> operation = new LinkedHashMap<>();

		// Tags — use @ApiDoc(group=...) if available, otherwise class name
		final List<String> tags = new ArrayList<>();
		if (endpoint.group != null && !endpoint.group.isEmpty()) {
			tags.add(endpoint.group);
		} else {
			tags.add(groupName);
		}
		operation.put("tags", tags);

		// Operation ID
		operation.put("operationId", operationId);

		// Summary / description
		if (endpoint.description != null && !endpoint.description.isEmpty()) {
			operation.put("summary", endpoint.description);
		}

		// Build description with security roles info
		final StringBuilder descriptionBuilder = new StringBuilder();
		if (endpoint.description != null && !endpoint.description.isEmpty()) {
			descriptionBuilder.append(endpoint.description);
		}
		if (descriptionBuilder.length() > 0) {
			descriptionBuilder.append("\n\n");
		}
		descriptionBuilder.append(buildAccessDescription(endpoint.accessRule));
		if (descriptionBuilder.length() > 0) {
			operation.put("description", descriptionBuilder.toString());
		}

		// Parameters (path, query, header)
		final List<Map<String, Object>> parameters = new ArrayList<>();
		for (final Map.Entry<String, ParameterClassModelList> entry : endpoint.parameters.entrySet()) {
			parameters.add(buildParameter(entry.getKey(), "path", entry.getValue(), true));
		}
		for (final Map.Entry<String, ParameterClassModelList> entry : endpoint.queries.entrySet()) {
			parameters.add(buildParameter(entry.getKey(), "query", entry.getValue(), !entry.getValue().optional()));
		}
		for (final Map.Entry<String, ParameterClassModelList> entry : endpoint.headers.entrySet()) {
			parameters.add(buildParameter(entry.getKey(), "header", entry.getValue(), !entry.getValue().optional()));
		}
		// A paginated endpoint reading @PaginationContext takes its page from headers the
		// signature does not show; an endpoint declaring its own offset / limit query
		// parameters already listed them above.
		if (!endpoint.returnTypes.isEmpty() && endpoint.returnTypes.get(0) instanceof ClassPaginationModel
				&& !endpoint.queries.containsKey("offset") && !endpoint.queries.containsKey("limit")) {
			parameters.addAll(buildPaginationRequestParameters());
		}
		if (!parameters.isEmpty()) {
			operation.put("parameters", parameters);
		}

		// Request body
		if (!endpoint.unnamedElement.isEmpty()) {
			operation.put("requestBody", buildRequestBody(endpoint));
		} else if (!endpoint.multiPartParameters.isEmpty()) {
			operation.put("requestBody", buildMultiPartRequestBody(endpoint));
		}

		// Responses
		operation.put("responses", buildResponses(endpoint));

		// Security
		operation.put("security", buildSecurity(endpoint.accessRule));
		if (endpoint.accessRule.tokenInUri()) {
			operation.put(EXTENSION_TOKEN_IN_URI, true);
		}
		if (isNobodyAllowed(endpoint.accessRule)) {
			operation.put(EXTENSION_ACCESS, "denied");
		}

		return operation;
	}

	/**
	 * The {@code Access} paragraph of the description of an operation, what {@code AuthenticationFilter} does with it.
	 * The generator does not know whether the application registers the filter: it assumes so, as it always did for
	 * {@code @RolesAllowed}.
	 */
	private static String buildAccessDescription(final ApiAccessRule rule) {
		final StringBuilder access = new StringBuilder("**Access:** ");
		if (rule.kind() == ApiAccessRule.Kind.PUBLIC) {
			return access.append("Public (no authentication required)").toString();
		}
		if (rule.kind() == ApiAccessRule.Kind.DENIED) {
			return access.append(
					"Refused to everyone (`@DenyAll`): the authentication filter answers 403 whatever the token")
					.toString();
		}
		if (rule.kind() == ApiAccessRule.Kind.UNDECLARED) {
			return access
					.append("Refused to everyone: the method has none of `@PermitAll`, `@RolesAllowed` and"
							+ " `@RightAllowed`, so the authentication filter answers 403 whatever the token")
					.toString();
		}
		if (rule.kind() == ApiAccessRule.Kind.NO_ROLE) {
			return access.append("Nobody can call it: `@RolesAllowed` lists no role, so the authentication filter"
					+ " answers 401 without a token and 403 with any token").toString();
		}
		if (rule.roles().size() == 1) {
			access.append("Requires role(s): ").append(rule.roles().get(0));
		} else if (rule.roles().size() > 1) {
			access.append("Requires any of the role(s): ").append(String.join(", ", rule.roles()));
		}
		if (rule.right() != null) {
			access.append(rule.roles().isEmpty() ? "Requires right: " : " and right: ").append(rule.right())
					.append(" (").append(rule.rightAccess().name()).append(")");
		}
		if (rule.tokenInUri()) {
			access.append(". The token can also be sent in the query parameter `Authorization` (same value as the"
					+ " header) or `ApiKey`");
		}
		return access.toString();
	}

	/** Whether the filter refuses every request of the operation, whatever the token. */
	private static boolean isNobodyAllowed(final ApiAccessRule rule) {
		return rule.kind() == ApiAccessRule.Kind.DENIED || rule.kind() == ApiAccessRule.Kind.UNDECLARED
				|| rule.kind() == ApiAccessRule.Kind.NO_ROLE;
	}

	/**
	 * The {@code security} of an operation: an explicit empty list for a public one, the bearer scheme for every other
	 * (a refused one included: it is not public).
	 *
	 * <p>The filter accepts any one of the roles, and the right too when there is one. The requirement objects of a
	 * {@code security} list are alternatives, the scopes of one requirement are all needed: there is one requirement
	 * per role, each with the right as {@code right:<name>:<access>} after the role, and a single requirement with the
	 * right alone when there is no role. A refused operation has one requirement without scope.
	 */
	private static List<Map<String, Object>> buildSecurity(final ApiAccessRule rule) {
		final List<Map<String, Object>> security = new ArrayList<>();
		if (rule.kind() == ApiAccessRule.Kind.PUBLIC) {
			return security;
		}
		if (rule.kind() == ApiAccessRule.Kind.RESTRICTED) {
			final String right = rule.right() == null ? null
					: "right:" + rule.right() + ":" + rule.rightAccess().name();
			if (rule.roles().isEmpty()) {
				security.add(bearerRequirement(right == null ? List.of() : List.of(right)));
			}
			for (final String role : rule.roles()) {
				security.add(bearerRequirement(right == null ? List.of(role) : List.of(role, right)));
			}
			return security;
		}
		security.add(bearerRequirement(List.of()));
		return security;
	}

	private static Map<String, Object> bearerRequirement(final List<String> scopes) {
		final Map<String, Object> bearerAuth = new LinkedHashMap<>();
		bearerAuth.put("bearerAuth", scopes);
		return bearerAuth;
	}

	private static Map<String, Object> buildParameter(
			final String name,
			final String in,
			final ParameterClassModelList paramList,
			final boolean required) {
		final Map<String, Object> param = new LinkedHashMap<>();
		param.put("name", name);
		param.put("in", in);
		param.put("required", required);
		if (!paramList.models().isEmpty()) {
			param.put("schema", buildSchemaRef(paramList.models().get(0)));
		}
		return param;
	}

	private static Map<String, Object> buildRequestBody(final ApiModel endpoint) {
		final Map<String, Object> requestBody = new LinkedHashMap<>();
		requestBody.put("required", true);

		final List<String> mediaTypes = endpoint.consumes == null || endpoint.consumes.isEmpty()
				? List.of("application/json")
				: endpoint.consumes;
		final Map<String, Object> content = new LinkedHashMap<>();
		for (final String mediaType : mediaTypes) {
			content.put(mediaType, buildBodyMediaContent(endpoint));
		}
		requestBody.put("content", content);
		return requestBody;
	}

	private static Map<String, Object> buildBodyMediaContent(final ApiModel endpoint) {
		final Map<String, Object> mediaContent = new LinkedHashMap<>();
		if (!endpoint.unnamedElement.isEmpty()) {
			final ParameterClassModelList body = endpoint.unnamedElement.get(0);
			if (!body.models().isEmpty()) {
				mediaContent.put("schema", buildSchemaRefWithGroups(body));
			}
		}
		return mediaContent;
	}

	private static Map<String, Object> buildMultiPartRequestBody(final ApiModel endpoint) {
		final Map<String, Object> requestBody = new LinkedHashMap<>();
		requestBody.put("required", true);

		final Map<String, Object> properties = new LinkedHashMap<>();
		final List<String> requiredFields = new ArrayList<>();
		for (final Map.Entry<String, ParameterClassModelList> entry : endpoint.multiPartParameters.entrySet()) {
			final String partName = entry.getKey();
			final ParameterClassModelList paramList = entry.getValue();
			if (!paramList.models().isEmpty()) {
				final ClassModel model = paramList.models().get(0);
				if (isFileType(model)) {
					final Map<String, Object> fileProp = new LinkedHashMap<>();
					fileProp.put("type", "string");
					fileProp.put("format", "binary");
					properties.put(partName, fileProp);
				} else {
					properties.put(partName, buildSchemaRef(model));
				}
			}
			if (!paramList.optional()) {
				requiredFields.add(partName);
			}
		}

		final Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("type", "object");
		schema.put("properties", properties);
		if (!requiredFields.isEmpty()) {
			schema.put("required", requiredFields);
		}

		final Map<String, Object> mediaContent = new LinkedHashMap<>();
		mediaContent.put("schema", schema);

		final Map<String, Object> content = new LinkedHashMap<>();
		content.put("multipart/form-data", mediaContent);
		requestBody.put("content", content);
		return requestBody;
	}

	private static Map<String, Object> buildResponses(final ApiModel endpoint) {
		final Map<String, Object> responses = new LinkedHashMap<>();
		final Map<String, Object> response200 = new LinkedHashMap<>();
		response200.put("description", "Successful operation");

		if (!endpoint.returnTypes.isEmpty()) {
			final ClassModel returnModel = endpoint.returnTypes.get(0);
			final Class<?> returnClass = returnModel.getOriginClasses();
			if (returnClass != Void.class && returnClass != void.class) {
				final Map<String, Object> content = new LinkedHashMap<>();
				if (endpoint.produces != null) {
					for (final String mediaType : endpoint.produces) {
						final Map<String, Object> mediaContent = new LinkedHashMap<>();
						mediaContent.put("schema", buildSchemaRef(returnModel));
						content.put(mediaType, mediaContent);
					}
				}
				if (content.isEmpty()) {
					final Map<String, Object> mediaContent = new LinkedHashMap<>();
					mediaContent.put("schema", buildSchemaRef(returnModel));
					content.put("application/json", mediaContent);
				}
				response200.put("content", content);
			}
			if (returnModel instanceof ClassPaginationModel) {
				response200.put("headers", buildPaginationResponseHeaders());
			}
		}
		responses.put("200", response200);
		return responses;
	}

	/**
	 * Headers {@code PaginationResponseFilter} adds to a {@code Pagination<T>} answer. They
	 * carry what the body does not: without them a client cannot tell a full page from the
	 * last one.
	 */
	private static Map<String, Object> buildPaginationResponseHeaders() {
		final Map<String, Object> headers = new LinkedHashMap<>();
		final Map<String, Object> totalCount = new LinkedHashMap<>();
		totalCount.put("description", "Total number of items matching the query, across every page");
		totalCount.put("schema", Map.of("type", "integer", "format", "int64"));
		headers.put("X-Total-Count", totalCount);
		final Map<String, Object> link = new LinkedHashMap<>();
		link.put("description", "RFC 5988 navigation links: first, prev, next, last");
		link.put("schema", Map.of("type", "string"));
		headers.put("Link", link);
		return headers;
	}

	/**
	 * Parameters a client uses to ask for a page, when the endpoint takes its input from
	 * {@code @PaginationContext} rather than from its own query parameters.
	 * @return the two header parameters, offset and limit
	 */
	private static List<Map<String, Object>> buildPaginationRequestParameters() {
		final List<Map<String, Object>> parameters = new ArrayList<>();
		parameters.add(buildPaginationHeaderParameter("X-Pagination-Offset",
				"Index of the first item of the page (default 0). Also accepted as a query parameter of the same name, which is how the Link header carries it."));
		parameters.add(buildPaginationHeaderParameter("X-Pagination-Limit",
				"Maximum number of items in the page (server default when absent). Also accepted as a query parameter of the same name."));
		return parameters;
	}

	private static Map<String, Object> buildPaginationHeaderParameter(final String name, final String description) {
		final Map<String, Object> parameter = new LinkedHashMap<>();
		parameter.put("name", name);
		parameter.put("in", "header");
		parameter.put("required", false);
		parameter.put("description", description);
		parameter.put("schema", Map.of("type", "integer", "format", "int64"));
		return parameter;
	}

	// ========== SCHEMAS ==========

	private static Map<String, Object> buildSchemas(final AnalyzeApi api) {
		final Map<String, Object> schemas = new LinkedHashMap<>();
		for (final ClassModel model : api.getAllModel()) {
			if (model instanceof ClassObjectModel) {
				final ClassObjectModel objModel = (ClassObjectModel) model;
				if (objModel.isPrimitive() || isBasicType(objModel.getOriginClasses())) {
					continue;
				}
				final String name = getSchemaName(objModel);
				if (name == null) {
					continue;
				}
				schemas.put(name, buildObjectSchema(objModel));
			} else if (model instanceof ClassEnumModel) {
				final ClassEnumModel enumModel = (ClassEnumModel) model;
				schemas.put(ApiNaming.simpleName(enumModel), buildEnumSchema(enumModel));
			}
		}
		return schemas;
	}

	private static Map<String, Object> buildObjectSchema(final ClassObjectModel model) {
		final Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("type", "object");

		if (model.getDescription() != null) {
			schema.put("description", model.getDescription());
		}
		if (model.getExample() != null) {
			schema.put("example", model.getExample());
		}

		final Map<String, Object> properties = new LinkedHashMap<>();
		final List<String> required = new ArrayList<>();
		final Map<String, Object> example = new LinkedHashMap<>();

		for (final FieldProperty field : model.getFields()) {
			final Map<String, Object> prop = buildFieldSchema(field);
			properties.put(field.name(), prop);

			// Required: fields with @NotNull and no @Null
			if (field.annotationNotNull() != null && field.annotationNull() == null) {
				required.add(field.name());
			} else if (field.apiNotNull() != null && field.apiNotNull().value()) {
				required.add(field.name());
			}

			// Build aggregated example
			if (field.example() != null) {
				example.put(field.name(), typedExample(field.example(), field.model()));
			}
		}

		if (!properties.isEmpty()) {
			schema.put("properties", properties);
		}
		if (!required.isEmpty()) {
			schema.put("required", required);
		}
		if (!example.isEmpty()) {
			schema.put("example", example);
		}

		// Inheritance
		if (model.getExtendsClass() != null) {
			final String parentName = getSchemaName(model.getExtendsClass());
			if (parentName != null) {
				final List<Map<String, Object>> allOf = new ArrayList<>();
				final Map<String, Object> parentRef = new LinkedHashMap<>();
				parentRef.put("$ref", "#/components/schemas/" + parentName);
				allOf.add(parentRef);

				final Map<String, Object> ownProperties = new LinkedHashMap<>();
				ownProperties.put("type", "object");
				if (!properties.isEmpty()) {
					ownProperties.put("properties", properties);
				}
				if (!required.isEmpty()) {
					ownProperties.put("required", required);
				}
				allOf.add(ownProperties);

				schema.clear();
				if (model.getDescription() != null) {
					schema.put("description", model.getDescription());
				}
				schema.put("allOf", allOf);
				if (!example.isEmpty()) {
					schema.put("example", example);
				}
			}
		}

		return schema;
	}

	private static Map<String, Object> buildFieldSchema(final FieldProperty field) {
		final Map<String, Object> prop = buildSchemaRef(field.model());

		if (field.comment() != null) {
			prop.put("description", field.comment());
		}
		if (field.example() != null) {
			prop.put("example", typedExample(field.example(), field.model()));
		}
		if (field.nullable() != null && field.nullable()) {
			prop.put("nullable", true);
		}
		if (field.apiReadOnly() != null) {
			prop.put("readOnly", true);
		}

		// String constraints
		if (field.stringSize() != null) {
			if (field.stringSize().min() > 0) {
				prop.put("minLength", field.stringSize().min());
			}
			if (field.stringSize().max() < Integer.MAX_VALUE) {
				prop.put("maxLength", field.stringSize().max());
			}
		}
		if (field.pattern() != null) {
			prop.put("pattern", field.pattern().regexp());
		}
		if (field.email() != null) {
			prop.put("format", "email");
		}

		// Number constraints
		if (field.min() != null) {
			prop.put("minimum", field.min().value());
		}
		if (field.max() != null) {
			prop.put("maximum", field.max().value());
		}
		if (field.decimalMin() != null) {
			prop.put("minimum", Double.parseDouble(field.decimalMin().value()));
			if (!field.decimalMin().inclusive()) {
				prop.put("exclusiveMinimum", true);
			}
		}
		if (field.decimalMax() != null) {
			prop.put("maximum", Double.parseDouble(field.decimalMax().value()));
			if (!field.decimalMax().inclusive()) {
				prop.put("exclusiveMaximum", true);
			}
		}

		return prop;
	}

	private static Map<String, Object> buildEnumSchema(final ClassEnumModel model) {
		final Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("type", hasIntegerValues(model) ? "integer" : "string");
		final List<Object> enumValues = new ArrayList<>(model.getListOfValues().values());
		schema.put("enum", enumValues);
		return schema;
	}

	/** An enum whose {@code getValue()} is a number is serialized as that number. */
	private static boolean hasIntegerValues(final ClassEnumModel model) {
		final Collection<Object> values = model.getListOfValues().values();
		if (values.isEmpty()) {
			return false;
		}
		for (final Object value : values) {
			if (!(value instanceof Integer || value instanceof Long || value instanceof Short)) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Gives an example the JSON type of its schema: the example of a field is a text, but a number or a boolean
	 * property must not carry a string. An example that does not parse (written by hand) stays a text.
	 */
	private static Object typedExample(final String example, final ClassModel model) {
		try {
			if (model instanceof final ClassEnumModel enumModel) {
				return hasIntegerValues(enumModel) ? (Object) Long.valueOf(example) : example;
			}
			final Class<?> type = model.getOriginClasses();
			if (type == Boolean.class || type == boolean.class) {
				if ("true".equalsIgnoreCase(example) || "false".equalsIgnoreCase(example)) {
					return Boolean.valueOf(example);
				}
			} else if (type == Integer.class || type == int.class || type == Short.class || type == short.class
					|| type == Long.class || type == long.class) {
				return Long.valueOf(example);
			} else if (type == Float.class || type == float.class || type == Double.class || type == double.class) {
				return Double.valueOf(example);
			}
		} catch (final NumberFormatException e) {
			// not a number: keep the text written by the developer
		}
		return example;
	}

	// ========== SCHEMA REFERENCES ==========

	/**
	 * Build a schema ref that respects @ValidGroup annotations.
	 * If the body has valid=true and groups are set, generates an inline schema
	 * with only the fields compatible with the group (filtering out @Null fields).
	 */
	private static Map<String, Object> buildSchemaRefWithGroups(final ParameterClassModelList body) {
		final ClassModel model = body.models().get(0);
		if (!body.valid() || body.groups() == null || body.groups().length == 0) {
			return buildSchemaRef(model);
		}
		// For group-aware schemas, generate inline filtered schema
		if (model instanceof ClassObjectModel) {
			final ClassObjectModel objModel = (ClassObjectModel) model;
			if (objModel.isPrimitive() || isBasicType(objModel.getOriginClasses())) {
				return buildPrimitiveSchema(objModel.getOriginClasses());
			}
			return buildGroupAwareObjectSchema(objModel, body.groups());
		}
		return buildSchemaRef(model);
	}

	/**
	 * Build an object schema filtered by validation groups.
	 * Fields with @Null for the target group are excluded.
	 * Fields with @NotNull for the target group are marked required.
	 */
	private static Map<String, Object> buildGroupAwareObjectSchema(
			final ClassObjectModel model,
			final Class<?>[] groups) {
		final Map<String, Object> schema = new LinkedHashMap<>();
		schema.put("type", "object");

		if (model.getDescription() != null) {
			schema.put("description", model.getDescription());
		}

		final Map<String, Object> properties = new LinkedHashMap<>();
		final List<String> required = new ArrayList<>();

		// Collect fields from this model and all parents
		collectGroupAwareFields(model, groups, properties, required);

		if (!properties.isEmpty()) {
			schema.put("properties", properties);
		}
		if (!required.isEmpty()) {
			schema.put("required", required);
		}

		return schema;
	}

	/**
	 * Recursively collect fields from a model and its parent, filtered by validation group.
	 */
	private static void collectGroupAwareFields(
			final ClassObjectModel model,
			final Class<?>[] groups,
			final Map<String, Object> properties,
			final List<String> required) {
		// First collect parent fields
		if (model.getExtendsClass() != null && model.getExtendsClass() instanceof ClassObjectModel) {
			collectGroupAwareFields((ClassObjectModel) model.getExtendsClass(), groups, properties, required);
		}

		for (final FieldProperty field : model.getFields()) {
			if (!isFieldCompatibleWithGroup(model, field, groups)) {
				continue;
			}
			final Map<String, Object> prop = buildFieldSchema(field);
			properties.put(field.name(), prop);

			if (isFieldRequiredForGroup(field, groups)) {
				required.add(field.name());
			}
		}
	}

	/**
	 * Check if a field should be included for a specific validation group.
	 * A field with @Null(groups={targetGroup}) is excluded, and so is a @ApiReadOnly field when the groups hold
	 * GroupCreate or GroupUpdate.
	 */
	private static boolean isFieldCompatibleWithGroup(
			final ClassObjectModel model,
			final FieldProperty field,
			final Class<?>[] groups) {
		if (model.isLeftOutByReadOnly(field, groups)) {
			// @ApiReadOnly: the server drops it from a request body, so a variant a client sends does not hold it
			return false;
		}
		if (field.annotationNotNull() != null) {
			if (hasMatchingGroup(field.annotationNotNull().groups(), groups)) {
				return true;
			}
			if (field.annotationNotNull().groups() == null || field.annotationNotNull().groups().length == 0) {
				return true;
			}
		}
		if (field.annotationNull() != null) {
			if (hasMatchingGroup(field.annotationNull().groups(), groups)) {
				return false;
			}
			if (field.annotationNull().groups() == null || field.annotationNull().groups().length == 0) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Check if a field is required for a specific validation group.
	 */
	private static boolean isFieldRequiredForGroup(final FieldProperty field, final Class<?>[] groups) {
		if (field.apiNotNull() != null && field.apiNotNull().value()) {
			return true;
		}
		if (field.annotationNotNull() != null) {
			if (hasMatchingGroup(field.annotationNotNull().groups(), groups)) {
				return true;
			}
			if (field.annotationNotNull().groups() == null || field.annotationNotNull().groups().length == 0) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Check if any group in groupsA matches any group in groupsB.
	 */
	private static boolean hasMatchingGroup(final Class<?>[] groupsA, final Class<?>[] groupsB) {
		if (groupsA == null || groupsB == null) {
			return false;
		}
		for (final Class<?> a : groupsA) {
			for (final Class<?> b : groupsB) {
				if (a == b) {
					return true;
				}
			}
		}
		return false;
	}

	private static Map<String, Object> buildSchemaRef(final ClassModel model) {
		if (model instanceof ClassObjectModel) {
			final ClassObjectModel objModel = (ClassObjectModel) model;
			if (objModel.isPrimitive() || isBasicType(objModel.getOriginClasses())) {
				return buildPrimitiveSchema(objModel.getOriginClasses());
			}
			final String name = getSchemaName(objModel);
			if (name != null) {
				final Map<String, Object> ref = new LinkedHashMap<>();
				ref.put("$ref", "#/components/schemas/" + name);
				return ref;
			}
			return buildPrimitiveSchema(objModel.getOriginClasses());
		}
		if (model instanceof ClassEnumModel) {
			final Map<String, Object> ref = new LinkedHashMap<>();
			ref.put("$ref", "#/components/schemas/" + ApiNaming.simpleName(model));
			return ref;
		}
		if (model instanceof final ClassPaginationModel paginationModel) {
			// On the wire a Pagination<T> is the plain item list: the totals travel in the
			// X-Total-Count and Link headers (see PaginationResponseFilter).
			final Map<String, Object> schema = new LinkedHashMap<>();
			schema.put("type", "array");
			schema.put("items", buildSchemaRef(paginationModel.valueModel));
			return schema;
		}
		if (model instanceof ClassListModel) {
			final ClassListModel listModel = (ClassListModel) model;
			final Map<String, Object> schema = new LinkedHashMap<>();
			schema.put("type", "array");
			schema.put("items", buildSchemaRef(listModel.valueModel));
			return schema;
		}
		if (model instanceof ClassMapModel) {
			final ClassMapModel mapModel = (ClassMapModel) model;
			final Map<String, Object> schema = new LinkedHashMap<>();
			schema.put("type", "object");
			schema.put("additionalProperties", buildSchemaRef(mapModel.valueModel));
			return schema;
		}
		return buildPrimitiveSchema(model.getOriginClasses());
	}

	// ========== TYPE MAPPING ==========

	private static Map<String, Object> buildPrimitiveSchema(final Class<?> type) {
		final Map<String, Object> schema = new LinkedHashMap<>();
		if (type == null || type == Object.class) {
			schema.put("type", "object");
			return schema;
		}
		if (type == String.class) {
			schema.put("type", "string");
		} else if (type == Boolean.class || type == boolean.class) {
			schema.put("type", "boolean");
		} else if (type == Integer.class || type == int.class || type == Short.class || type == short.class) {
			schema.put("type", "integer");
			schema.put("format", "int32");
		} else if (type == Long.class || type == long.class) {
			schema.put("type", "integer");
			schema.put("format", "int64");
		} else if (type == Float.class || type == float.class) {
			schema.put("type", "number");
			schema.put("format", "float");
		} else if (type == Double.class || type == double.class) {
			schema.put("type", "number");
			schema.put("format", "double");
		} else if (type == UUID.class) {
			schema.put("type", "string");
			schema.put("format", "uuid");
			schema.put("example", "550e8400-e29b-41d4-a716-446655440000");
		} else if (type == ObjectId.class) {
			schema.put("type", "string");
			schema.put("format", "objectid");
			schema.put("description", "MongoDB ObjectId (24 hex characters)");
			schema.put("pattern", "^[a-fA-F0-9]{24}$");
			schema.put("example", "507f1f77bcf86cd799439011");
		} else if (type == Date.class || type == Instant.class) {
			schema.put("type", "string");
			schema.put("format", "date-time");
			schema.put("description", "ISO 8601 date-time (e.g. 2024-01-15T10:30:00.000Z)");
			schema.put("example", "2024-01-15T10:30:00.000Z");
		} else if (type == LocalDate.class) {
			schema.put("type", "string");
			schema.put("format", "date");
			schema.put("description", "ISO 8601 date (e.g. 2024-01-15)");
			schema.put("example", "2024-01-15");
		} else if (type == LocalTime.class) {
			schema.put("type", "string");
			schema.put("format", "time");
			schema.put("description", "ISO 8601 time (e.g. 10:30:00)");
			schema.put("example", "10:30:00");
		} else if (type == Character.class || type == char.class) {
			schema.put("type", "string");
			schema.put("minLength", 1);
			schema.put("maxLength", 1);
		} else if (type == byte[].class) {
			schema.put("type", "string");
			schema.put("format", "byte");
			schema.put("description", "Base64-encoded binary data");
		} else if (type == InputStream.class) {
			schema.put("type", "string");
			schema.put("format", "binary");
		} else {
			schema.put("type", "object");
		}
		return schema;
	}

	// ========== HELPERS ==========

	/** The slot of a path item for an HTTP method: the archidata verbs take the one of the standard verb they stand for. */
	private static String toHttpMethod(final RestTypeRequest restType) {
		return switch (restType) {
			case GET -> "get";
			case POST -> "post";
			case PUT -> "put";
			case PATCH -> "patch";
			case DELETE -> "delete";
			case ARCHIVE -> "delete"; // ARCHIVE maps to DELETE in OpenAPI
			case RESTORE -> "patch"; // RESTORE maps to PATCH in OpenAPI
			case CALL -> "post"; // CALL maps to POST in OpenAPI
		};
	}

	/** Whether the HTTP method is one of the archidata verbs, which OpenAPI 3.0 has no slot for. */
	private static boolean isCustomVerb(final RestTypeRequest restType) {
		return restType == RestTypeRequest.ARCHIVE || restType == RestTypeRequest.RESTORE
				|| restType == RestTypeRequest.CALL;
	}

	private static String getSchemaName(final ClassModel model) {
		if (model == null || model.getOriginClasses() == null) {
			return null;
		}
		return ApiNaming.simpleName(model);
	}

	private static boolean isBasicType(final Class<?> type) {
		return type == Void.class || type == void.class || type == String.class || type == Boolean.class
				|| type == boolean.class || type == Integer.class || type == int.class || type == Long.class
				|| type == long.class || type == Float.class || type == float.class || type == Double.class
				|| type == double.class || type == Short.class || type == short.class || type == Character.class
				|| type == char.class || type == Date.class || type == LocalDate.class || type == LocalTime.class
				|| type == Instant.class || type == UUID.class || type == ObjectId.class || type == byte[].class
				|| type == Object.class;
	}

	private static boolean hasSecuredEndpoints(final AnalyzeApi api) {
		for (final ApiGroupModel group : api.getAllApi()) {
			for (final ApiModel endpoint : group.interfaces) {
				if (endpoint.accessRule.kind() != ApiAccessRule.Kind.PUBLIC) {
					return true;
				}
			}
		}
		return false;
	}

	private static boolean isFileType(final ClassModel model) {
		final Class<?> type = model.getOriginClasses();
		return type == InputStream.class || (type != null && type.getName().contains("FormDataContentDisposition"));
	}
}
