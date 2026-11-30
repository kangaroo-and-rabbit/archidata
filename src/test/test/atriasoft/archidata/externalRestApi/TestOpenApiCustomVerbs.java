package test.atriasoft.archidata.externalRestApi;

import java.util.List;
import java.util.Map;

import org.atriasoft.archidata.annotation.method.ARCHIVE;
import org.atriasoft.archidata.annotation.method.CALL;
import org.atriasoft.archidata.annotation.method.RESTORE;
import org.atriasoft.archidata.externalRestApi.AnalyzeApi;
import org.atriasoft.archidata.externalRestApi.OpenApiGenerateApi;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;

/**
 * The archidata verbs ({@code @ARCHIVE}, {@code @RESTORE}, {@code @CALL}) have no place in the closed list of
 * methods of an OpenAPI 3.0 path item: they are written on the slot of the standard verb they stand for, and in
 * {@code x-custom-methods} of the path item when that slot is taken. None is lost.
 */
public class TestOpenApiCustomVerbs {

	@Path("/docs")
	@Produces({ MediaType.APPLICATION_JSON })
	@Consumes({ MediaType.APPLICATION_JSON })
	public static class ClashResource {
		// the methods are visited by name: archive comes before delete, restore after patch: the result must not
		// depend on that order
		@ARCHIVE
		@Path("{id}")
		@PermitAll
		public String archive(@PathParam("id") final Long id) {
			return null;
		}

		@DELETE
		@Path("{id}")
		@PermitAll
		public void delete(@PathParam("id") final Long id) {}

		@RESTORE
		@Path("{id}")
		@PermitAll
		public String restore(@PathParam("id") final Long id) {
			return null;
		}

		@PATCH
		@Path("{id}")
		@PermitAll
		public String patch(@PathParam("id") final Long id) {
			return null;
		}

		@POST
		@Path("{id}/run")
		@PermitAll
		public String run(@PathParam("id") final Long id) {
			return null;
		}

		@CALL
		@Path("{id}/run")
		@PermitAll
		public String call(@PathParam("id") final Long id) {
			return null;
		}
	}

	@Path("/solo")
	@Produces({ MediaType.APPLICATION_JSON })
	public static class SoloResource {
		@ARCHIVE
		@Path("a")
		@PermitAll
		public String archive() {
			return null;
		}

		@RESTORE
		@Path("b")
		@PermitAll
		public String restore() {
			return null;
		}

		@CALL
		@Path("c")
		@PermitAll
		public String call() {
			return null;
		}
	}

	@Path("/twice")
	@Produces({ MediaType.APPLICATION_JSON })
	public static class TwiceResource {
		@ARCHIVE
		@Path("{id}")
		@Consumes(MediaType.APPLICATION_JSON)
		@PermitAll
		public String archiveJson(@PathParam("id") final Long id) {
			return null;
		}

		@ARCHIVE
		@Path("{id}")
		@Consumes(MediaType.TEXT_PLAIN)
		@PermitAll
		public String archiveText(@PathParam("id") final Long id) {
			return null;
		}
	}

	@Path("/thrice")
	@Produces({ MediaType.APPLICATION_JSON })
	public static class ThriceResource {
		@ARCHIVE
		@Path("{id}")
		@Consumes(MediaType.APPLICATION_JSON)
		@PermitAll
		public String archiveJson(@PathParam("id") final Long id) {
			return null;
		}

		@ARCHIVE
		@Path("{id}")
		@Consumes(MediaType.TEXT_PLAIN)
		@PermitAll
		public String archiveText(@PathParam("id") final Long id) {
			return null;
		}

		@ARCHIVE
		@Path("{id}")
		@Consumes(MediaType.APPLICATION_XML)
		@PermitAll
		public String archiveXml(@PathParam("id") final Long id) {
			return null;
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> map(final Object value) {
		return (Map<String, Object>) value;
	}

	private static Map<String, Object> pathItem(final Class<?> resource, final String path) throws Exception {
		final AnalyzeApi api = new AnalyzeApi();
		api.addAllApi(List.of(resource));
		final Map<String, Object> spec = OpenApiGenerateApi.generate(api, "Test", "1.0");
		return map(map(spec.get("paths")).get(path));
	}

	@Test
	public void testDeleteAndArchiveOnOnePathAreBothDocumented() throws Exception {
		final Map<String, Object> item = pathItem(ClashResource.class, "/docs/{id}");
		// the real DELETE keeps the standard slot, a standard client calls the right route
		Assertions.assertEquals("ClashResource_delete", map(item.get("delete")).get("operationId"));
		Assertions.assertFalse(map(item.get("delete")).containsKey("x-http-method"));
		// the ARCHIVE is not lost
		final Map<String, Object> custom = map(item.get("x-custom-methods"));
		Assertions.assertEquals(List.of("ARCHIVE", "RESTORE"), List.copyOf(custom.keySet()));
		Assertions.assertEquals("ClashResource_archive", map(custom.get("ARCHIVE")).get("operationId"));
		Assertions.assertEquals("ARCHIVE", map(custom.get("ARCHIVE")).get("x-http-method"));
	}

	@Test
	public void testPatchAndRestoreOnOnePathAreBothDocumented() throws Exception {
		final Map<String, Object> item = pathItem(ClashResource.class, "/docs/{id}");
		Assertions.assertEquals("ClashResource_patch", map(item.get("patch")).get("operationId"));
		Assertions.assertFalse(map(item.get("patch")).containsKey("x-http-method"));
		final Map<String, Object> custom = map(item.get("x-custom-methods"));
		Assertions.assertEquals("ClashResource_restore", map(custom.get("RESTORE")).get("operationId"));
		Assertions.assertEquals("RESTORE", map(custom.get("RESTORE")).get("x-http-method"));
	}

	@Test
	public void testPostAndCallOnOnePathAreBothDocumented() throws Exception {
		final Map<String, Object> item = pathItem(ClashResource.class, "/docs/{id}/run");
		Assertions.assertEquals("ClashResource_run", map(item.get("post")).get("operationId"));
		Assertions.assertFalse(map(item.get("post")).containsKey("x-http-method"));
		final Map<String, Object> custom = map(item.get("x-custom-methods"));
		Assertions.assertEquals(List.of("CALL"), List.copyOf(custom.keySet()));
		Assertions.assertEquals("ClashResource_call", map(custom.get("CALL")).get("operationId"));
		Assertions.assertEquals("CALL", map(custom.get("CALL")).get("x-http-method"));
	}

	@Test
	public void testCustomVerbAloneKeepsItsStandardSlotAndTellsItsRealVerb() throws Exception {
		final Map<String, Object> archive = pathItem(SoloResource.class, "/solo/a");
		Assertions.assertEquals(List.of("delete"), List.copyOf(archive.keySet()));
		Assertions.assertEquals("SoloResource_archive", map(archive.get("delete")).get("operationId"));
		Assertions.assertEquals("ARCHIVE", map(archive.get("delete")).get("x-http-method"));
		final Map<String, Object> restore = pathItem(SoloResource.class, "/solo/b");
		Assertions.assertEquals(List.of("patch"), List.copyOf(restore.keySet()));
		Assertions.assertEquals("RESTORE", map(restore.get("patch")).get("x-http-method"));
		final Map<String, Object> call = pathItem(SoloResource.class, "/solo/c");
		Assertions.assertEquals(List.of("post"), List.copyOf(call.keySet()));
		Assertions.assertEquals("CALL", map(call.get("post")).get("x-http-method"));
	}

	@Test
	public void testTwoOperationsOfOneCustomVerbAreBothDocumented() throws Exception {
		final Map<String, Object> item = pathItem(TwiceResource.class, "/twice/{id}");
		Assertions.assertEquals("TwiceResource_archiveJson", map(item.get("delete")).get("operationId"));
		Assertions.assertEquals("TwiceResource_archiveText",
				map(map(item.get("x-custom-methods")).get("ARCHIVE")).get("operationId"));
	}

	@Test
	public void testAnOperationThatCannotBeRepresentedIsLoggedLoudly() throws Exception {
		final ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger) LoggerFactory
				.getLogger(OpenApiGenerateApi.class);
		final ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			final Map<String, Object> item = pathItem(ThriceResource.class, "/thrice/{id}");
			// the two first ones are kept, the third one is named in the log
			Assertions.assertNotNull(item.get("delete"));
			Assertions.assertNotNull(map(item.get("x-custom-methods")).get("ARCHIVE"));
			boolean found = false;
			for (final ILoggingEvent event : appender.list) {
				if (event.getLevel() == Level.ERROR
						&& event.getFormattedMessage().contains("ThriceResource_archiveXml")) {
					found = true;
				}
			}
			Assertions.assertTrue(found, "the dropped operation must be named in an ERROR log");
		} finally {
			logger.detachAppender(appender);
		}
	}
}
