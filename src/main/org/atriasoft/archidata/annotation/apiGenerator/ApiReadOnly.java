package org.atriasoft.archidata.annotation.apiGenerator;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a field (or its getter or setter) as read-only for the API clients.
 *
 * <p>In the generated clients the property stays in every generated type, the create and update
 * variants included: it is only flagged read-only (TypeScript Zod {@code .readonly()}, Python pydantic
 * {@code Field(frozen=True)}, OpenAPI {@code readOnly: true}). The generators do not leave it out of the
 * create and update variants. What leaves a property out of those variants is a validation constraint
 * limited to the groups, as the base models do with
 * {@code @Null(groups = { GroupCreate.class, GroupUpdate.class })}.
 *
 * <p>It also has effects on the server: a property sent by a client in a request body is ignored
 * (dropped by the JSON provider that {@code ContextGenericTools.registerArchidataJson} registers; records and
 * {@code @JsonCreator} constructors are not filtered). Server code can still write it with an insert,
 * whereas an update skips it unless the {@code ForceReadOnlyField} option is passed.
 */
@Target({ ElementType.METHOD, ElementType.FIELD })
@Retention(RetentionPolicy.RUNTIME)
public @interface ApiReadOnly {}