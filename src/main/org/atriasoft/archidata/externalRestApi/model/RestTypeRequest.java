package org.atriasoft.archidata.externalRestApi.model;

/**
 * Enumerates the supported HTTP method types for REST API endpoints.
 *
 * <p>Includes standard HTTP methods (GET, POST, PUT, PATCH, DELETE) and
 * custom methods (RESTORE, ARCHIVE, CALL). The custom methods are real HTTP methods: the clients send them as they
 * are. The OpenAPI generator, whose path items have a closed list of methods, writes them on the slot of a standard
 * verb and tells the real one in {@code x-http-method} (see {@code doc/openapi_generation.md}).
 */
public enum RestTypeRequest {
	/** HTTP GET method. */
	GET,
	/** HTTP POST method. */
	POST,
	/** HTTP PUT method. */
	PUT,
	/** HTTP PATCH method. */
	PATCH,
	/** HTTP DELETE method. */
	DELETE,
	/** Custom RESTORE method for un-archiving resources. */
	RESTORE,
	/** Custom ARCHIVE method for soft-deleting resources. */
	ARCHIVE,
	/** Custom CALL method for RPC-style endpoints. */
	CALL
}
