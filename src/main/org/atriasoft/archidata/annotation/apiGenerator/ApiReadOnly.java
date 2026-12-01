package org.atriasoft.archidata.annotation.apiGenerator;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a field (or its getter or setter) as read-only for the API clients.
 *
 * <p>In the generated clients (TypeScript, Python, OpenAPI) the property is left out of every variant a
 * client sends, exactly as if it carried {@code @Null(groups = { GroupCreate.class, GroupUpdate.class })}: the
 * variants generated for an endpoint parameter {@code @Valid @ValidGroup(GroupCreate.class)} (or
 * {@code GroupUpdate}, alone or with other groups; the group class must be exactly one of those two). The
 * server drops the value anyway, so the generated create and update types do not offer it, and a front that
 * sets it no longer compiles. It stays, flagged read-only (TypeScript Zod {@code .readonly()}, Python pydantic
 * {@code Field(frozen=True)}, OpenAPI {@code readOnly: true}), in the read type. This holds for a property
 * declared in a base class, and wins over a contradictory {@code @NotNull(groups = GroupCreate.class)}.
 *
 * <p>What is kept as it was: a class used as a request body without {@code @ValidGroup} (a request DTO, or an
 * entity taken whole with a plain {@code @Valid}) is generated as its read type, so the property stays in it;
 * so does a variant of another group ({@code GroupPersistant}, a custom group). A field whose type is an
 * embedded class refers to the read type of that class, which keeps the read-only properties of the embedded
 * class.
 *
 * <p>The variant without validation ({@code @ValidGroup(GroupCreate.class)} with no {@code @Valid}, named
 * {@code XNVCreate}): TypeScript and Python leave the property out of it too (the server drops it whatever the
 * validation), whereas OpenAPI describes such a body with a reference to the read schema, which keeps it.
 *
 * <p>The server does not drop a property that a creator of the class takes: a record component, or a
 * parameter of a constructor or a static factory annotated {@code @JsonCreator} (properties mode). The
 * generators agree: such a property stays in the create and update variants, flagged read-only as in the read
 * type. They detect the creators of the class that declares the property only (a creator of a subclass that
 * takes an inherited property is not seen).
 *
 * <p>It also has effects on the server: a property sent by a client in a request body is ignored
 * (dropped by the JSON provider that {@code ContextGenericTools.registerArchidataJson} registers; the properties
 * a record or a {@code @JsonCreator} constructor takes are not filtered). Server code can still write it with an insert,
 * whereas an update skips it unless the {@code ForceReadOnlyField} option is passed.
 */
@Target({ ElementType.METHOD, ElementType.FIELD })
@Retention(RetentionPolicy.RUNTIME)
public @interface ApiReadOnly {}