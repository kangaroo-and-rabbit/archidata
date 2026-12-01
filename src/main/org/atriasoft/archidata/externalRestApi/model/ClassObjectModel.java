package org.atriasoft.archidata.externalRestApi.model;

import java.io.IOException;
import java.lang.reflect.AnnotatedType;
import java.lang.reflect.Field;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Set;

import org.atriasoft.archidata.annotation.AnnotationTools;
import org.atriasoft.archidata.annotation.ManyToManyDoc;
import org.atriasoft.archidata.annotation.ManyToOneDoc;
import org.atriasoft.archidata.annotation.OneToManyDoc;
import org.atriasoft.archidata.annotation.apiGenerator.ApiDoc;
import org.atriasoft.archidata.annotation.checker.CheckForeignKey;
import org.atriasoft.archidata.annotation.checker.GroupCreate;
import org.atriasoft.archidata.annotation.checker.GroupUpdate;
import org.atriasoft.archidata.annotation.apiGenerator.ApiGenerationMode;
import org.atriasoft.archidata.annotation.apiGenerator.ApiNotNull;
import org.atriasoft.archidata.annotation.apiGenerator.ApiOptionalIsNullable;
import org.atriasoft.archidata.annotation.apiGenerator.ApiReadOnly;
import org.atriasoft.archidata.bean.PropertyDescriptor;
import org.atriasoft.archidata.bean.exception.IntrospectionException;
import org.atriasoft.archidata.exception.DataAccessException;
import org.atriasoft.archidata.tools.TypeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.annotation.Nullable;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Null;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Represents an object (class/record) model extracted from a Java class for API generation.
 *
 * <p>Handles field introspection, inheritance resolution, validation constraints,
 * and access limitation annotations for each property of the modeled class.
 */
public class ClassObjectModel extends ClassModel {
	/** Logger instance. */
	private static final Logger LOGGER = LoggerFactory.getLogger(ClassObjectModel.class);

	/**
	 * Constructs a new object model for the given class.
	 * @param clazz the Java class to model
	 */
	@SuppressWarnings("removal")
	public ClassObjectModel(final Class<?> clazz) {
		this.originClasses = clazz;
		final ApiGenerationMode tmp = AnnotationTools.get(clazz, ApiGenerationMode.class);
		if (tmp != null) {
			this.apiGenerationMode = tmp;
		}
	}

	@Override
	public String toString() {
		final StringBuilder out = new StringBuilder();
		out.append("ClassObjectModel [");
		out.append(this.originClasses.getCanonicalName());
		out.append("]");
		return out.toString();
	}

	/**
	 * Tells whether the server takes the property from a creator of the class: a record component, or a parameter
	 * of a constructor or a static factory annotated {@code @JsonCreator} (properties mode). The JSON provider
	 * of the server does not drop an {@code @ApiReadOnly} property it takes from a creator, so the client
	 * can still send it.
	 * @param name the property name
	 * @return {@code true} if a creator of the class takes the property
	 */
	private boolean isCreatorProperty(final String name) {
		final Class<?> clazz = this.originClasses;
		if (clazz == null) {
			return false;
		}
		if (clazz.isRecord()) {
			for (final java.lang.reflect.RecordComponent component : clazz.getRecordComponents()) {
				if (component.getName().equals(name)) {
					return true;
				}
			}
			return false;
		}
		final List<java.lang.reflect.Executable> creators = new ArrayList<>();
		for (final java.lang.reflect.Constructor<?> constructor : clazz.getDeclaredConstructors()) {
			creators.add(constructor);
		}
		for (final java.lang.reflect.Method method : clazz.getDeclaredMethods()) {
			if (java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
				creators.add(method);
			}
		}
		for (final java.lang.reflect.Executable creator : creators) {
			final JsonCreator annotation = creator.getAnnotation(JsonCreator.class);
			if (annotation == null || annotation.mode() == JsonCreator.Mode.DISABLED
					|| annotation.mode() == JsonCreator.Mode.DELEGATING) {
				continue;
			}
			for (final java.lang.reflect.Parameter parameter : creator.getParameters()) {
				final JsonProperty jsonProperty = parameter.getAnnotation(JsonProperty.class);
				if (jsonProperty == null && creator.getParameterCount() == 1
						&& annotation.mode() == JsonCreator.Mode.DEFAULT) {
					// a single parameter without a name is a delegating creator
					continue;
				}
				final String parameterName = jsonProperty != null && !jsonProperty.value().isEmpty()
						? jsonProperty.value()
						: parameter.getName();
				if (parameterName.equals(name)) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * Tells whether the property is left out of the variant generated for the given validation groups because of
	 * {@code @ApiReadOnly}: the property is read-only, the groups name {@code GroupCreate} or {@code GroupUpdate},
	 * and the server really drops it from a request body. It does not when the class takes the property from a
	 * creator (a record component, a {@code @JsonCreator} parameter): the property then stays in the variant.
	 * @param field a property of this model
	 * @param groups the validation groups of the variant ({@code null} for none)
	 * @return {@code true} if the generators leave the property out of the variant
	 */
	public boolean isLeftOutByReadOnly(final FieldProperty field, final Class<?>[] groups) {
		return field.isLeftOutByReadOnly(groups) && !isCreatorProperty(field.name());
	}

	private static boolean hasJsonIncludeNonNull(final Class<?> clazz) {
		final JsonInclude annotation = clazz.getDeclaredAnnotation(JsonInclude.class);
		return annotation != null && annotation.value() == JsonInclude.Include.NON_NULL;
	}

	private static boolean isPropertyFromSuperClass(final Class<?> model, final String propertyName) {
		final Class<?> superClass = model.getSuperclass();
		if (superClass == null) {
			return false;
		}
		try {
			final org.atriasoft.archidata.bean.ClassModel superBeanModel = org.atriasoft.archidata.bean.ClassModel
					.of(superClass);
			return superBeanModel.getProperty(propertyName) != null;
		} catch (final IntrospectionException e) {
			LOGGER.trace("Catch error introspecting parent class: {}", e.getMessage());
			return false;
		}
	}

	/**
	 * Describes a single field/property of a modeled class, including its type,
	 * validation constraints, and access limitations.
	 *
	 * @param name the field name
	 * @param model the class model representing the field type
	 * @param linkClass the linked entity class model for remote ID references (e.g., {@code List<UUID>})
	 * @param checkForeignKey the foreign key annotation specifying the target entity
	 * @param comment the description from {@code @ApiDoc} or {@code @Schema}
	 * @param example the example value from {@code @ApiDoc} or {@code @Schema}
	 * @param stringSize the {@code @Size} constraint for strings
	 * @param min the {@code @Min} constraint for numeric values
	 * @param max the {@code @Max} constraint for numeric values
	 * @param decimalMin the {@code @DecimalMin} constraint
	 * @param decimalMax the {@code @DecimalMax} constraint
	 * @param pattern the {@code @Pattern} constraint
	 * @param email the {@code @Email} constraint
	 * @param apiReadOnly the API read-only annotation
	 * @param apiNotNull the API not-null annotation
	 * @param annotationNotNull the Jakarta {@code @NotNull} annotation
	 * @param annotationNull the Jakarta {@code @Null} annotation
	 * @param nullable whether the field is annotated as nullable
	 */
	public record FieldProperty(
			String name,
			ClassModel model,
			ClassModel linkClass,
			CheckForeignKey checkForeignKey,
			String comment,
			String example,
			Size stringSize,
			Min min,
			Max max,
			DecimalMin decimalMin,
			DecimalMax decimalMax,
			Pattern pattern,
			Email email,
			ApiReadOnly apiReadOnly,
			ApiNotNull apiNotNull,
			NotNull annotationNotNull,
			Null annotationNull,
			Boolean nullable) {

		/**
		 * Constructs a FieldProperty with all parameters, applying defaults for access limitation and example.
		 * @param name the field name
		 * @param model the class model representing the field type
		 * @param linkClass the linked entity class model
		 * @param checkForeignKey the foreign key annotation
		 * @param comment the field description
		 * @param example the example value (auto-generated if {@code null})
		 * @param stringSize the size constraint
		 * @param min the minimum value constraint
		 * @param max the maximum value constraint
		 * @param decimalMin the decimal minimum constraint
		 * @param decimalMax the decimal maximum constraint
		 * @param pattern the pattern constraint
		 * @param email the email constraint
		 * @param apiReadOnly the read-only annotation
		 * @param apiNotNull the API not-null annotation
		 * @param annotationNotNull the Jakarta not-null annotation
		 * @param annotationNull the Jakarta null annotation
		 * @param nullable whether the field is nullable
		 */
		public FieldProperty(//
				final String name, //
				final ClassModel model, //
				final ClassModel linkClass, //
				final CheckForeignKey checkForeignKey, //
				final String comment, //
				final String example, //
				final Size stringSize, //
				final Min min, //
				final Max max, //
				final DecimalMin decimalMin, //
				final DecimalMax decimalMax, //
				final Pattern pattern, //
				final Email email, //
				final ApiReadOnly apiReadOnly, //
				final ApiNotNull apiNotNull, //
				final NotNull annotationNotNull, //
				final Null annotationNull, //
				final Boolean nullable) {
			this.name = name;
			this.model = model;
			this.linkClass = linkClass;
			this.checkForeignKey = checkForeignKey;
			this.comment = comment;
			if (example != null) {
				this.example = example;
			} else {
				this.example = ExampleGenerator.generate(name, model, stringSize, min, max, decimalMin, decimalMax,
						pattern, email);
			}
			this.stringSize = stringSize;
			this.decimalMin = decimalMin;
			this.decimalMax = decimalMax;
			this.pattern = pattern;
			this.email = email;
			this.min = min;
			this.max = max;
			this.apiReadOnly = apiReadOnly;
			this.annotationNotNull = annotationNotNull;
			this.apiNotNull = apiNotNull;
			this.annotationNull = annotationNull;
			this.nullable = nullable;

		}

		/**
		 * Tells whether the property is left out of the variant generated for the given validation groups
		 * because of {@code @ApiReadOnly}: a read-only property is dropped by the server from a request body, so
		 * a variant a client sends ({@code GroupCreate} or {@code GroupUpdate} among its groups) does not hold it.
		 * The read variant keeps it. The match is the one of {@code @Null(groups = ...)}: the exact group class.
		 * @param groups the validation groups of the variant ({@code null} for none)
		 * @return {@code true} if the property carries {@code @ApiReadOnly} and the groups name
		 *         {@code GroupCreate} or {@code GroupUpdate}
		 */
		public boolean isLeftOutByReadOnly(final Class<?>[] groups) {
			if (this.apiReadOnly == null || groups == null) {
				return false;
			}
			for (final Class<?> group : groups) {
				if (TypeUtils.isSameClass(group, GroupCreate.class)
						|| TypeUtils.isSameClass(group, GroupUpdate.class)) {
					return true;
				}
			}
			return false;
		}

		// -- PropertyDescriptor-based helpers (bean introspection) --

		private static String getSchemaDescription(final PropertyDescriptor property) {
			final ApiDoc apiDoc = property.getAnnotation(ApiDoc.class);
			if (apiDoc != null && !apiDoc.description().isEmpty()) {
				return apiDoc.description();
			}
			// Fallback to @Schema (deprecated)
			final Schema schema = property.getAnnotation(Schema.class);
			if (schema == null) {
				return null;
			}
			final String desc = schema.description();
			if (desc == null || desc.isEmpty()) {
				return null;
			}
			LOGGER.warn(
					"@Schema(description=...) on property '{}' is deprecated. Use @ApiDoc(description=...) instead.",
					property.getName());
			return desc;
		}

		private static String getSchemaExample(final PropertyDescriptor property) {
			final ApiDoc apiDoc = property.getAnnotation(ApiDoc.class);
			if (apiDoc != null && !apiDoc.example().isEmpty()) {
				return apiDoc.example();
			}
			// Fallback to @Schema (deprecated)
			final Schema schema = property.getAnnotation(Schema.class);
			if (schema == null) {
				return null;
			}
			final String example = schema.example();
			if (example == null || example.isEmpty()) {
				return null;
			}
			LOGGER.warn("@Schema(example=...) on property '{}' is deprecated. Use @ApiDoc(example=...) instead.",
					property.getName());
			return example;
		}

		/**
		 * Returns the target entity of a relation annotation ({@code @ManyToOneDoc}, {@code @OneToManyDoc} or
		 * {@code @ManyToManyDoc}), or {@code null} if there is none.
		 * @param manyToOne the {@code @ManyToOneDoc} annotation, or {@code null}
		 * @param oneToMany the {@code @OneToManyDoc} annotation, or {@code null}
		 * @param manyToMany the {@code @ManyToManyDoc} annotation, or {@code null}
		 * @return the target entity class, or {@code null}
		 */
		private static Class<?> getLinkTarget(
				final ManyToOneDoc manyToOne,
				final OneToManyDoc oneToMany,
				final ManyToManyDoc manyToMany) {
			Class<?> target = null;
			if (manyToOne != null) {
				target = manyToOne.targetEntity();
			} else if (oneToMany != null) {
				target = oneToMany.targetEntity();
			} else if (manyToMany != null) {
				target = manyToMany.targetEntity();
			}
			if (target == null || target == void.class) {
				return null;
			}
			return target;
		}

		/**
		 * Resolves the class model of the relation target, used by the graph generators to draw the
		 * relation edges.
		 * @param target the target entity class, or {@code null}
		 * @param previous the model group for resolving referenced types
		 * @return the target class model, or {@code null} if the property is not a relation
		 * @throws IOException if type resolution fails
		 */
		private static ClassModel getLinkClass(final Class<?> target, final ModelGroup previous) throws IOException {
			if (target == null) {
				return null;
			}
			return ClassModel.getModel(target, previous);
		}

		/**
		 * Returns the annotated type of the property (from its backing field, or its getter as a
		 * fallback). Used to read type-use annotations on generic arguments (e.g. nullability).
		 * @param property the bean property descriptor
		 * @return the annotated type, or {@code null} if neither a field nor a getter is available
		 */
		private static AnnotatedType getAnnotatedType(final PropertyDescriptor property) {
			if (property.getField() != null) {
				return property.getField().getAnnotatedType();
			}
			if (property.getGetter() != null) {
				return property.getGetter().getAnnotatedReturnType();
			}
			return null;
		}

		/**
		 * Constructs a FieldProperty from a bean PropertyDescriptor (supports POJO, Record, Bean).
		 * @param property the bean property descriptor
		 * @param previous the model group for resolving referenced types
		 * @throws DataAccessException if data access fails during introspection
		 * @throws IOException if type resolution fails
		 */
		public FieldProperty(final PropertyDescriptor property, final ModelGroup previous)
				throws DataAccessException, IOException {
			this(property.getName(), //
					ClassModel.getModel(getAnnotatedType(property), property.getTypeInfo().genericType(), previous), //
					getLinkClass(getLinkTarget(property.getAnnotation(ManyToOneDoc.class),
							property.getAnnotation(OneToManyDoc.class), property.getAnnotation(ManyToManyDoc.class)),
							previous), //
					property.getAnnotation(CheckForeignKey.class), //
					getSchemaDescription(property), //
					getSchemaExample(property), //
					property.getAnnotation(Size.class), //
					property.getAnnotation(Min.class), //
					property.getAnnotation(Max.class), //
					property.getAnnotation(DecimalMin.class), //
					property.getAnnotation(DecimalMax.class), //
					property.getAnnotation(Pattern.class), //
					property.getAnnotation(Email.class), //
					property.getAnnotation(ApiReadOnly.class), //
					property.getAnnotation(ApiNotNull.class), //
					property.getAnnotation(NotNull.class), //
					property.getAnnotation(Null.class), //
					property.hasAnnotation(Nullable.class));
		}

		// -- Legacy Field-based helpers (kept for backward compatibility) --

		/**
		 * Constructs a FieldProperty from a legacy Field (kept for backward compatibility).
		 * @param field the Java field to extract metadata from
		 * @param previous the model group for resolving referenced types
		 * @throws DataAccessException if data access fails during introspection
		 * @throws IOException if type resolution fails
		 * @deprecated use {@link #FieldProperty(PropertyDescriptor, ModelGroup)} instead
		 */
		@Deprecated
		public FieldProperty(final Field field, final ModelGroup previous) throws DataAccessException, IOException {
			this(field.getName(), //
					ClassModel.getModel(field.getGenericType(), previous), //
					getLinkClass(getLinkTarget(AnnotationTools.get(field, ManyToOneDoc.class),
							AnnotationTools.get(field, OneToManyDoc.class),
							AnnotationTools.get(field, ManyToManyDoc.class)), previous), //
					AnnotationTools.get(field, CheckForeignKey.class), //
					AnnotationTools.getSchemaDescription(field), //
					AnnotationTools.getSchemaExample(field), //
					AnnotationTools.getConstraintsSize(field), //
					AnnotationTools.getConstraintsMin(field), //
					AnnotationTools.getConstraintsMax(field), //
					AnnotationTools.getConstraintsDecimalMin(field), //
					AnnotationTools.getConstraintsDecimalMax(field), //
					AnnotationTools.getConstraintsPattern(field), //
					AnnotationTools.getConstraintsEmail(field), //
					AnnotationTools.get(field, ApiReadOnly.class), //
					AnnotationTools.get(field, ApiNotNull.class), //
					AnnotationTools.get(field, NotNull.class), //
					AnnotationTools.get(field, Null.class), //
					AnnotationTools.getNullable(field));
		}

	}

	String name = "";
	boolean isPrimitive = false;
	boolean jsonIncludeNonNull = false;
	Class<?>[] optionalIsNullableGroups = null;
	String description = null;
	String example = null;
	ClassModel extendsClass = null;
	List<FieldProperty> fields = new ArrayList<>();

	/**
	 * Returns the name of this model: the binary name of the class ({@link Class#getName()}). For a class
	 * nested once ({@code Outer$Inner}) it is reduced to the inner name ({@code Inner}), and a warning is logged.
	 * @return the model name
	 */
	public String getName() {
		return this.name;
	}

	/**
	 * Returns whether this model represents a Java primitive type.
	 * @return {@code true} if the modeled class is a primitive
	 */
	public boolean isPrimitive() {
		return this.isPrimitive;
	}

	/**
	 * Returns whether the modeled class is annotated with {@code @JsonInclude(NON_NULL)}.
	 * @return {@code true} if non-null JSON inclusion is enabled
	 */
	public boolean isJsonIncludeNonNull() {
		return this.jsonIncludeNonNull;
	}

	/**
	 * Returns the groups for which optional fields should be treated as nullable.
	 * @return a copy of the array of group classes, empty when every usage is concerned ({@code @ApiOptionalIsNullable} without
	 *         groups), or {@code null} if the class is not annotated
	 */
	public Class<?>[] getOptionalIsNullableGroups() {
		return this.optionalIsNullableGroups == null ? null : this.optionalIsNullableGroups.clone();
	}

	/**
	 * Returns the description of this model from schema annotations.
	 * @return the description, or {@code null} if not specified
	 */
	public String getDescription() {
		return this.description;
	}

	/**
	 * Returns the example value of this model from schema annotations.
	 * @return the example, or {@code null} if not specified
	 */
	public String getExample() {
		return this.example;
	}

	/**
	 * Returns the model representing the parent class, if any.
	 * @return the parent class model, or {@code null} if no inheritance
	 */
	public ClassModel getExtendsClass() {
		return this.extendsClass;
	}

	/**
	 * Returns the list of field properties for this model.
	 * @return a read-only view of the field properties
	 */
	public List<FieldProperty> getFields() {
		return Collections.unmodifiableList(this.fields);
	}

	@Override
	public void analyze(final ModelGroup previous) throws Exception {
		if (this.analyzeDone) {
			return;
		}
		this.analyzeDone = true;
		final Class<?> clazz = this.originClasses;
		this.isPrimitive = clazz.isPrimitive();
		if (this.isPrimitive) {
			return;
		}
		final List<Class<?>> basicClass = List.of(Void.class, void.class, Character.class, char.class, Short.class,
				short.class, Integer.class, int.class, Long.class, long.class, Float.class, float.class, Double.class,
				double.class, Boolean.class, boolean.class, String.class, Object.class, Date.class, LocalDate.class,
				LocalTime.class, byte[].class);
		if (basicClass.contains(clazz)) {
			return;
		}

		// Detect @JsonInclude(NON_NULL) declared on this class itself (a parent class is not looked at)
		this.jsonIncludeNonNull = hasJsonIncludeNonNull(clazz);

		// Detect @ApiOptionalIsNullable on this class
		final ApiOptionalIsNullable optionalIsNullable = clazz.getAnnotation(ApiOptionalIsNullable.class);
		if (optionalIsNullable != null) {
			this.optionalIsNullableGroups = optionalIsNullable.groups();
		}

		// Use bean introspection (supports POJO, Record, Bean)
		LOGGER.trace("parse class: '{}'", clazz.getCanonicalName());

		final org.atriasoft.archidata.bean.ClassModel beanModel = org.atriasoft.archidata.bean.ClassModel.of(clazz);

		final List<String> alreadyAdded = new ArrayList<>();
		for (final PropertyDescriptor prop : beanModel.getProperties()) {
			// Only consider properties backed by a field (skip getter-only computed
			// properties from external classes like ObjectId.getDate()).
			if (prop.getField() == null) {
				LOGGER.trace("        SKIP (no field): '{}'", prop.getName());
				continue;
			}
			// any @ApiDoc(hidden = true) hides the property: getAnnotation() only returns the first one (the
			// field's), so look at all of them (field, getter, setter; a record component reaches the field and
			// the accessor)
			if (prop.getAnnotations(ApiDoc.class).stream().anyMatch(ApiDoc::hidden)) {
				LOGGER.trace("        SKIP (@ApiDoc(hidden = true)): '{}'", prop.getName());
				continue;
			}
			final String dataName = prop.getName();
			if (isPropertyFromSuperClass(clazz, dataName)) {
				LOGGER.trace("        SKIP:  '{}'", dataName);
				continue;
			}
			if (alreadyAdded.contains(dataName)) {
				LOGGER.trace("        SKIP2: '{}'", dataName);
				continue;
			}
			alreadyAdded.add(dataName);
			LOGGER.trace("        + '{}'", dataName);
			LOGGER.trace("Create type for: {} ==> {}", dataName, prop.getType());
			final FieldProperty fieldProperty = new FieldProperty(prop, previous);
			for (final ClassModel depModel : fieldProperty.model().getAlls()) {
				if (!this.dependencyModels.contains(depModel)) {
					this.dependencyModels.add(depModel);
				}
			}
			this.fields.add(fieldProperty);
		}
		this.name = clazz.getName();

		final String[] elems = this.name.split("\\$");
		if (elems.length == 2) {
			LOGGER.warn("Can have conflict in generation: {} (Remove class path) ==> {}", this.name, elems[1]);
			this.name = elems[1];
		}
		this.description = AnnotationTools.getSchemaDescription(clazz);
		this.example = AnnotationTools.getSchemaExample(clazz);
		final Class<?> parentClass = clazz.getSuperclass();
		// manage heritage
		if (parentClass != null && parentClass != Object.class && parentClass != Record.class) {
			this.extendsClass = previous.add(parentClass);
			this.dependencyModels.add(this.extendsClass);
		}
	}

	@Override
	public Set<ClassModel> getDependencyGroupModels() {
		return Set.of(this);
	}

	@Override
	public Set<ClassModel> getAlls() {
		return Set.of(this);
	}

}
