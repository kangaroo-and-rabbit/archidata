package org.atriasoft.archidata.annotation.apiGenerator;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Class-level marker holding the three flags {@code read}, {@code create} and {@code update}.
 *
 * <p><b>No generator or server code reads the flags.</b> The annotation is copied into the
 * generator model ({@code ClassModel.getApiGenerationMode()}) and nothing else uses it: changing a flag,
 * or removing the annotation, does not change the OpenAPI, TypeScript or Python output, nor any server
 * behaviour. The {@code MyClassCreate} / {@code MyClassUpdate} variants are generated from the endpoints:
 * an endpoint parameter annotated {@code @Valid @ValidGroup(GroupCreate.class)} (or {@code GroupUpdate})
 * asks for the variant of that group, and the group name is appended to the type name. A request DTO
 * dedicated to one endpoint needs neither this annotation nor {@code @ValidGroup}.
 *
 * <p>Which properties a variant holds is decided by the validation constraints limited to groups
 * ({@code @NotNull(groups = ...)}, {@code @Null(groups = ...)}) and by {@code @ApiReadOnly} (left out of the
 * {@code GroupCreate} and {@code GroupUpdate} variants), not by this annotation.
 *
 * <p>Example (the annotation is accepted and kept, with no generation effect):
 * <pre>{@code
 * @ApiGenerationMode(create = true, update = true)
 * public class User {
 *     public String username;
 * }
 * }</pre>
 *
 * @deprecated read by no generator and no server code: remove it from the classes. The
 *             {@code XCreate} / {@code XUpdate} types come from {@code @ValidGroup} on the endpoints.
 */
@Deprecated(since = "0.55.0", forRemoval = true)
@Target({ ElementType.TYPE })
@Retention(RetentionPolicy.RUNTIME)
public @interface ApiGenerationMode {
	/**
	 * Flag for read access. Read by no generator.
	 * @return the flag, true by default
	 */
	boolean read() default true;

	/**
	 * Flag for create access. Read by no generator.
	 * @return the flag, false by default
	 */
	boolean create() default false;

	/**
	 * Flag for update access. Read by no generator.
	 * @return the flag, false by default
	 */
	boolean update() default false;

}
