package test.atriasoft.archidata.externalRestApi;

import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

import org.atriasoft.archidata.annotation.apiGenerator.ApiReadOnly;
import org.atriasoft.archidata.annotation.checker.GroupCreate;
import org.atriasoft.archidata.annotation.checker.GroupUpdate;
import org.atriasoft.archidata.annotation.checker.ValidGroup;
import org.atriasoft.archidata.externalRestApi.AnalyzeApi;
import org.atriasoft.archidata.externalRestApi.OpenApiGenerateApi;
import org.atriasoft.archidata.externalRestApi.PythonGenerateApi;
import org.atriasoft.archidata.externalRestApi.TsGenerateApi;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * A property marked {@code @ApiReadOnly} is left out of the variants a client sends (the ones generated for
 * {@code GroupCreate} and {@code GroupUpdate}) and kept, flagged read-only, in the read type: the three client
 * generators (TypeScript, Python, OpenAPI).
 */
public class TestApiReadOnlyVariants {

	/** A custom group: not a variant the rule knows, so it keeps the read-only property. */
	public interface GroupCustom {}

	/** Base class: a read-only property, inherited by the model. */
	public static class RoBase {
		@ApiReadOnly
		public Long baseStamp;
		public String baseName;
	}

	/** Embedded in the model, and also used alone as a create body. */
	public static class RoEmbedded {
		@ApiReadOnly
		public Long embeddedStamp;
		public String embeddedValue;
	}

	/** The model: read-only on a field, on a getter, on a setter, contradictory with a group @NotNull. */
	public static class RoItem extends RoBase {
		@ApiReadOnly
		public Long serialField;
		private String viaGetter;
		private String viaSetter;
		@ApiReadOnly
		@NotNull(groups = GroupCreate.class)
		public Long contradictory;
		public String plainName;
		public RoEmbedded embedded;

		@ApiReadOnly
		public String getViaGetter() {
			return this.viaGetter;
		}

		public void setViaGetter(final String viaGetter) {
			this.viaGetter = viaGetter;
		}

		public String getViaSetter() {
			return this.viaSetter;
		}

		@ApiReadOnly
		public void setViaSetter(final String viaSetter) {
			this.viaSetter = viaSetter;
		}
	}

	/** A dedicated request DTO, taken with a plain {@code @Valid}: its type is the read type. */
	public static class RoDto {
		@ApiReadOnly
		public Long dtoStamp;
		public String dtoValue;
	}

	/** A record: the server keeps a read-only component, as it takes it from the creator. */
	public record RoRecord(
			@ApiReadOnly Long recordStamp,
			String recordName) {}

	/** A {@code @JsonCreator} class: the server keeps a read-only property taken from the creator. */
	public static class RoCreator {
		@ApiReadOnly
		private final Long creatorStamp;
		private final String creatorName;
		@ApiReadOnly
		private Long setterStamp;

		@JsonCreator
		public RoCreator(@JsonProperty("creatorStamp") final Long creatorStamp,
				@JsonProperty("creatorName") final String creatorName) {
			this.creatorStamp = creatorStamp;
			this.creatorName = creatorName;
		}

		public Long getCreatorStamp() {
			return this.creatorStamp;
		}

		public String getCreatorName() {
			return this.creatorName;
		}

		public Long getSetterStamp() {
			return this.setterStamp;
		}

		public void setSetterStamp(final Long setterStamp) {
			this.setterStamp = setterStamp;
		}
	}

	@Path("/ro")
	@Produces(MediaType.APPLICATION_JSON)
	@Consumes(MediaType.APPLICATION_JSON)
	public static class RoResource {
		@GET
		public RoItem get() {
			return null;
		}

		@POST
		public RoItem create(@Valid @ValidGroup(GroupCreate.class) final RoItem data) {
			return null;
		}

		@PUT
		public RoItem update(@Valid @ValidGroup(GroupUpdate.class) final RoItem data) {
			return null;
		}

		@POST
		@Path("custom")
		public RoItem custom(@Valid @ValidGroup(GroupCustom.class) final RoItem data) {
			return null;
		}

		@POST
		@Path("embedded")
		public RoEmbedded createEmbedded(@Valid @ValidGroup(GroupCreate.class) final RoEmbedded data) {
			return null;
		}

		@POST
		@Path("nv")
		public RoItem noValidation(@ValidGroup(GroupCreate.class) final RoItem data) {
			return null;
		}

		@POST
		@Path("record")
		public RoRecord createRecord(@Valid @ValidGroup(GroupCreate.class) final RoRecord data) {
			return null;
		}

		@POST
		@Path("creator")
		public RoCreator createCreator(@Valid @ValidGroup(GroupCreate.class) final RoCreator data) {
			return null;
		}

		@POST
		@Path("dto")
		public RoDto dto(@Valid final RoDto data) {
			return null;
		}
	}

	private static AnalyzeApi api() throws Exception {
		final AnalyzeApi api = new AnalyzeApi();
		api.addAllApi(List.of(RoResource.class));
		return api;
	}

	/** The text of a TypeScript schema: from its declaration to the next declaration. */
	private static String tsBlock(final String content, final String zodName) {
		final int start = content.indexOf("export const " + zodName + " = ");
		Assertions.assertTrue(start >= 0, "no schema " + zodName + " in:\n" + content);
		final int end = content.indexOf("export type ", start);
		return content.substring(start, end);
	}

	/** The text of a Python class: from its declaration to the next class. */
	private static String pyBlock(final String content, final String className) {
		final int start = content.indexOf("class " + className + "(");
		Assertions.assertTrue(start >= 0, "no class " + className + " in:\n" + content);
		final int next = content.indexOf("\nclass ", start + 1);
		return next < 0 ? content.substring(start) : content.substring(start, next);
	}

	// ---------------------------------------------------------------- TypeScript

	@Test
	public void testTypeScriptReadKeepsReadOnlyFlagged() throws Exception {
		final Map<java.nio.file.Path, String> generation = TsGenerateApi.generateApi(api());
		final String item = generation.get(Paths.get("model/ro-item.ts"));
		final String read = tsBlock(item, "ZodRoItem");
		Assertions.assertTrue(read.contains("serialField: ZodLong.readonly()"), read);
		Assertions.assertTrue(read.contains("viaGetter: zod.string().readonly()"), read);
		Assertions.assertTrue(read.contains("viaSetter: zod.string().readonly()"), read);
		Assertions.assertTrue(read.contains("contradictory: ZodLong.readonly()"), read);
		Assertions.assertTrue(read.contains("plainName"), read);
		// the inherited property stays in the read type of the base class
		final String base = tsBlock(generation.get(Paths.get("model/ro-base.ts")), "ZodRoBase");
		Assertions.assertTrue(base.contains("baseStamp: ZodLong.readonly()"), base);
	}

	@Test
	public void testTypeScriptCreateAndUpdateLeaveReadOnlyOut() throws Exception {
		final Map<java.nio.file.Path, String> generation = TsGenerateApi.generateApi(api());
		final String item = generation.get(Paths.get("model/ro-item.ts"));
		for (final String variant : List.of("ZodRoItemCreate", "ZodRoItemUpdate")) {
			final String block = tsBlock(item, variant);
			Assertions.assertFalse(block.contains("serialField"), block);
			Assertions.assertFalse(block.contains("viaGetter"), block);
			Assertions.assertFalse(block.contains("viaSetter"), block);
			// contradictory @ApiReadOnly + @NotNull(groups = GroupCreate): the server drops it, so it is left out
			Assertions.assertFalse(block.contains("contradictory"), block);
			Assertions.assertTrue(block.contains("plainName"), block);
			Assertions.assertTrue(block.contains("embedded"), block);
			Assertions.assertFalse(block.contains("readonly"), block);
		}
		// inherited: the variants of the base class carry the same rule, and the item extends them
		final String base = generation.get(Paths.get("model/ro-base.ts"));
		Assertions.assertTrue(item.contains("ZodRoBaseCreate.extend({"), item);
		Assertions.assertTrue(item.contains("ZodRoBaseUpdate.extend({"), item);
		Assertions.assertFalse(tsBlock(base, "ZodRoBaseCreate").contains("baseStamp"), base);
		Assertions.assertFalse(tsBlock(base, "ZodRoBaseUpdate").contains("baseStamp"), base);
		Assertions.assertTrue(tsBlock(base, "ZodRoBaseCreate").contains("baseName"), base);
	}

	@Test
	public void testTypeScriptEmbeddedAndCustomGroupAndDto() throws Exception {
		final Map<java.nio.file.Path, String> generation = TsGenerateApi.generateApi(api());
		// the embedded class used as a create body: its own create variant leaves the property out ...
		final String embedded = generation.get(Paths.get("model/ro-embedded.ts"));
		Assertions.assertTrue(tsBlock(embedded, "ZodRoEmbedded").contains("embeddedStamp: ZodLong.readonly()"),
				embedded);
		Assertions.assertFalse(tsBlock(embedded, "ZodRoEmbeddedCreate").contains("embeddedStamp"), embedded);
		Assertions.assertTrue(tsBlock(embedded, "ZodRoEmbeddedCreate").contains("embeddedValue"), embedded);
		// ... while the field of the parent refers to the read type of the embedded class, as for @Null(groups)
		final String item = generation.get(Paths.get("model/ro-item.ts"));
		Assertions.assertTrue(tsBlock(item, "ZodRoItemCreate").contains("embedded: ZodRoEmbedded"), item);
		// a custom group is not a variant a client sends by name: unchanged, the property stays
		final String custom = tsBlock(item, "ZodRoItemCustom");
		Assertions.assertTrue(custom.contains("serialField: ZodLong.readonly()"), custom);
		// a DTO taken with a plain @Valid is the read type
		final String dto = generation.get(Paths.get("model/ro-dto.ts"));
		Assertions.assertTrue(tsBlock(dto, "ZodRoDto").contains("dtoStamp: ZodLong.readonly()"), dto);
	}

	// ---------------------------------------------------------------- Python

	@Test
	public void testPythonReadKeepsCreateAndUpdateLeaveOut() throws Exception {
		final Map<java.nio.file.Path, String> generation = PythonGenerateApi.generateApi(api());
		final String item = generation.get(Paths.get("model/ro_item.py"));
		final String read = pyBlock(item, "RoItem");
		Assertions.assertTrue(read.contains("serial_field"), read);
		Assertions.assertTrue(read.contains("via_getter"), read);
		Assertions.assertTrue(read.contains("via_setter"), read);
		Assertions.assertTrue(read.contains("contradictory"), read);
		Assertions.assertTrue(read.contains("frozen=True"), read);
		for (final String variant : List.of("RoItemCreate", "RoItemUpdate")) {
			final String block = pyBlock(item, variant);
			Assertions.assertFalse(block.contains("serial_field"), block);
			Assertions.assertFalse(block.contains("via_getter"), block);
			Assertions.assertFalse(block.contains("via_setter"), block);
			Assertions.assertFalse(block.contains("contradictory"), block);
			Assertions.assertFalse(block.contains("frozen"), block);
			Assertions.assertTrue(block.contains("plain_name"), block);
			Assertions.assertTrue(block.contains("embedded"), block);
		}
		// custom group: unchanged
		Assertions.assertTrue(pyBlock(item, "RoItemCustom").contains("serial_field"), item);
	}

	@Test
	public void testPythonInheritedEmbeddedAndDto() throws Exception {
		final Map<java.nio.file.Path, String> generation = PythonGenerateApi.generateApi(api());
		final String base = generation.get(Paths.get("model/ro_base.py"));
		Assertions.assertTrue(pyBlock(base, "RoBase").contains("base_stamp"), base);
		Assertions.assertFalse(pyBlock(base, "RoBaseCreate").contains("base_stamp"), base);
		Assertions.assertFalse(pyBlock(base, "RoBaseUpdate").contains("base_stamp"), base);
		Assertions.assertTrue(pyBlock(base, "RoBaseCreate").contains("base_name"), base);
		final String item = generation.get(Paths.get("model/ro_item.py"));
		Assertions.assertTrue(item.contains("class RoItemCreate(RoBaseCreate):"), item);
		final String embedded = generation.get(Paths.get("model/ro_embedded.py"));
		Assertions.assertTrue(pyBlock(embedded, "RoEmbedded").contains("embedded_stamp"), embedded);
		Assertions.assertFalse(pyBlock(embedded, "RoEmbeddedCreate").contains("embedded_stamp"), embedded);
		Assertions.assertTrue(pyBlock(embedded, "RoEmbeddedCreate").contains("embedded_value"), embedded);
		final String dto = generation.get(Paths.get("model/ro_dto.py"));
		Assertions.assertTrue(pyBlock(dto, "RoDto").contains("dto_stamp"), dto);
	}

	// ---------------------------------------------------------------- OpenAPI

	@SuppressWarnings("unchecked")
	private static Map<String, Object> bodySchema(
			final Map<String, Object> spec,
			final String path,
			final String verb) {
		final Map<String, Object> paths = (Map<String, Object>) spec.get("paths");
		final Map<String, Object> operation = (Map<String, Object>) ((Map<String, Object>) paths.get(path)).get(verb);
		final Map<String, Object> body = (Map<String, Object>) operation.get("requestBody");
		final Map<String, Object> content = (Map<String, Object>) body.get("content");
		final Map<String, Object> json = (Map<String, Object>) content.get("application/json");
		return (Map<String, Object>) json.get("schema");
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> properties(final Map<String, Object> schema) {
		return (Map<String, Object>) schema.get("properties");
	}

	@Test
	public void testOpenApiCreateAndUpdateLeaveReadOnlyOut() throws Exception {
		final Map<String, Object> spec = OpenApiGenerateApi.generate(api(), "Test", "1.0");
		for (final Map<String, Object> schema : List.of(bodySchema(spec, "/ro", "post"),
				bodySchema(spec, "/ro", "put"))) {
			final Map<String, Object> props = properties(schema);
			Assertions.assertFalse(props.containsKey("serialField"), props.toString());
			Assertions.assertFalse(props.containsKey("viaGetter"), props.toString());
			Assertions.assertFalse(props.containsKey("viaSetter"), props.toString());
			Assertions.assertFalse(props.containsKey("contradictory"), props.toString());
			// inherited
			Assertions.assertFalse(props.containsKey("baseStamp"), props.toString());
			Assertions.assertTrue(props.containsKey("baseName"), props.toString());
			Assertions.assertTrue(props.containsKey("plainName"), props.toString());
			Assertions.assertTrue(props.containsKey("embedded"), props.toString());
			@SuppressWarnings("unchecked")
			final List<String> required = (List<String>) schema.get("required");
			Assertions.assertTrue(required == null || !required.contains("contradictory"), String.valueOf(required));
		}
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testOpenApiReadSchemaKeepsReadOnlyFlagged() throws Exception {
		final Map<String, Object> spec = OpenApiGenerateApi.generate(api(), "Test", "1.0");
		final Map<String, Object> schemas = (Map<String, Object>) ((Map<String, Object>) spec.get("components"))
				.get("schemas");
		final Map<String, Object> item = (Map<String, Object>) schemas.get("RoItem");
		Assertions.assertNotNull(item, schemas.keySet().toString());
		// RoItem extends RoBase: its own properties are the second element of the allOf
		final Map<String, Object> props = properties(((List<Map<String, Object>>) item.get("allOf")).get(1));
		for (final String name : List.of("serialField", "viaGetter", "viaSetter", "contradictory")) {
			Assertions.assertTrue(props.containsKey(name), name);
			Assertions.assertEquals(Boolean.TRUE, ((Map<String, Object>) props.get(name)).get("readOnly"), name);
		}
		final Map<String, Object> base = (Map<String, Object>) schemas.get("RoBase");
		Assertions.assertEquals(Boolean.TRUE,
				((Map<String, Object>) properties(base).get("baseStamp")).get("readOnly"));
	}

	@Test
	@SuppressWarnings("unchecked")
	public void testOpenApiEmbeddedCustomGroupAndDto() throws Exception {
		final Map<String, Object> spec = OpenApiGenerateApi.generate(api(), "Test", "1.0");
		// embedded class used as a create body: left out of that body
		final Map<String, Object> embedded = properties(bodySchema(spec, "/ro/embedded", "post"));
		Assertions.assertFalse(embedded.containsKey("embeddedStamp"), embedded.toString());
		Assertions.assertTrue(embedded.containsKey("embeddedValue"), embedded.toString());
		// custom group: unchanged, the property stays
		final Map<String, Object> custom = properties(bodySchema(spec, "/ro/custom", "post"));
		Assertions.assertTrue(custom.containsKey("serialField"), custom.toString());
		// a DTO with a plain @Valid: the group is the read one, the property stays
		final Map<String, Object> dtoBody = bodySchema(spec, "/ro/dto", "post");
		final Map<String, Object> dto = dtoBody.containsKey("$ref") ? properties(
				((Map<String, Map<String, Object>>) ((Map<String, Object>) spec.get("components")).get("schemas"))
						.get("RoDto"))
				: properties(dtoBody);
		Assertions.assertTrue(dto.containsKey("dtoStamp"), dto.toString());
	}

	// ---------------------------------------------------------------- creators (kept by the server)

	@Test
	public void testTypeScriptCreatorPropertiesStay() throws Exception {
		final Map<java.nio.file.Path, String> generation = TsGenerateApi.generateApi(api());
		final String record = tsBlock(generation.get(Paths.get("model/ro-record.ts")), "ZodRoRecordCreate");
		Assertions.assertTrue(record.contains("recordStamp"), record);
		Assertions.assertTrue(record.contains("recordName"), record);
		// the property really is flagged read-only for the generator (it is the creator that keeps it)
		Assertions.assertTrue(record.contains("recordStamp: ZodLong.readonly()"), record);
		final String creator = tsBlock(generation.get(Paths.get("model/ro-creator.ts")), "ZodRoCreatorCreate");
		Assertions.assertTrue(creator.contains("creatorStamp"), creator);
		// the setter-based property of the same class is dropped by the server, so left out
		Assertions.assertFalse(creator.contains("setterStamp"), creator);
		Assertions.assertTrue(creator.contains("creatorName"), creator);
	}

	@Test
	public void testPythonCreatorPropertiesStay() throws Exception {
		final Map<java.nio.file.Path, String> generation = PythonGenerateApi.generateApi(api());
		final String record = pyBlock(generation.get(Paths.get("model/ro_record.py")), "RoRecordCreate");
		Assertions.assertTrue(record.contains("record_stamp"), record);
		final String creator = pyBlock(generation.get(Paths.get("model/ro_creator.py")), "RoCreatorCreate");
		Assertions.assertTrue(creator.contains("creator_stamp"), creator);
		Assertions.assertFalse(creator.contains("setter_stamp"), creator);
	}

	@Test
	public void testOpenApiCreatorPropertiesStay() throws Exception {
		final Map<String, Object> spec = OpenApiGenerateApi.generate(api(), "Test", "1.0");
		final Map<String, Object> record = properties(bodySchema(spec, "/ro/record", "post"));
		Assertions.assertTrue(record.containsKey("recordStamp"), record.toString());
		final Map<String, Object> creator = properties(bodySchema(spec, "/ro/creator", "post"));
		Assertions.assertTrue(creator.containsKey("creatorStamp"), creator.toString());
		Assertions.assertFalse(creator.containsKey("setterStamp"), creator.toString());
	}

	// ---------------------------------------------------------------- no validation variant

	@Test
	public void testTypeScriptAndPythonNoValidationVariantLeaveReadOnlyOut() throws Exception {
		final String ts = TsGenerateApi.generateApi(api()).get(Paths.get("model/ro-item.ts"));
		final String tsNv = tsBlock(ts, "ZodRoItemNVCreate");
		Assertions.assertFalse(tsNv.contains("serialField"), tsNv);
		final String py = PythonGenerateApi.generateApi(api()).get(Paths.get("model/ro_item.py"));
		final String pyNv = pyBlock(py, "RoItemNVCreate");
		Assertions.assertFalse(pyNv.contains("serial_field"), pyNv);
		Assertions.assertFalse(pyNv.contains("base_stamp"), pyNv);
		// the Python variant keeps the other fields (every one, as it always did)
		Assertions.assertTrue(pyNv.contains("plain_name"), pyNv);
		Assertions.assertTrue(pyNv.contains("embedded"), pyNv);
	}

	@Test
	public void testOpenApiNoValidationBodyIsTheReadSchema() throws Exception {
		final Map<String, Object> spec = OpenApiGenerateApi.generate(api(), "Test", "1.0");
		// @ValidGroup without @Valid: a reference to the read schema, which keeps the read-only property
		final Map<String, Object> body = bodySchema(spec, "/ro/nv", "post");
		Assertions.assertEquals("#/components/schemas/RoItem", body.get("$ref"), body.toString());
	}
}
