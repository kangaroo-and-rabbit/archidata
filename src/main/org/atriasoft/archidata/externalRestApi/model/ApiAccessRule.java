package org.atriasoft.archidata.externalRestApi.model;

import java.util.List;

import org.atriasoft.archidata.filter.PartRight;

/**
 * Who can call an endpoint, as {@code AuthenticationFilter} decides it: only the annotations of the method (or of the
 * method of its interface) are read, never the ones of the class.
 *
 * <p>The filter tests, in this order: {@code @DenyAll} (403), {@code @PermitAll} (no token read), then it requires
 * {@code @RolesAllowed} or {@code @RightAllowed} (403 when neither is there) and a token; when both are there, both
 * must pass. The generators cannot know whether an application registers the filter: this rule is what the filter
 * would do.
 *
 * @param kind the access class of the endpoint
 * @param roles the roles of {@code @RolesAllowed} (any one is enough), empty when the kind is not
 *        {@link Kind#RESTRICTED} or when only a right is required
 * @param right the right name of {@code @RightAllowed}, {@code null} when there is none
 * @param rightAccess the access level of {@code @RightAllowed}, {@code null} when there is no right
 * @param tokenInUri {@code true} when the method carries {@code @PermitTokenInURI}: the token can also be sent in
 *        the query parameters {@code Authorization} and {@code ApiKey}
 */
public record ApiAccessRule(
		Kind kind,
		List<String> roles,
		String right,
		PartRight rightAccess,
		boolean tokenInUri) {

	/** The access classes of an endpoint. */
	public enum Kind {
		/** {@code @PermitAll} (and no {@code @DenyAll}): no token is read. */
		PUBLIC,
		/** {@code @DenyAll}: the filter answers 403 to everyone, before reading any token. */
		DENIED,
		/**
		 * A {@code @RolesAllowed} without any role: the filter answers 401 without a token and 403 with any token, since
		 * no role can match.
		 */
		NO_ROLE,
		/** None of {@code @PermitAll}, {@code @RolesAllowed}, {@code @RightAllowed}: the filter answers 403 to everyone. */
		UNDECLARED,
		/** {@code @RolesAllowed} and/or {@code @RightAllowed}: a token with the role and the right is needed. */
		RESTRICTED
	}

	/**
	 * Creates a rule, keeping an immutable copy of the roles.
	 *
	 * @param kind the access class of the endpoint
	 * @param roles the roles of {@code @RolesAllowed}
	 * @param right the right name of {@code @RightAllowed}, or {@code null}
	 * @param rightAccess the access level of {@code @RightAllowed}, or {@code null}
	 * @param tokenInUri whether the token is also accepted in the URI
	 */
	public ApiAccessRule {
		roles = List.copyOf(roles);
	}
}
