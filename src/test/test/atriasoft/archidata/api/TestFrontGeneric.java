package test.atriasoft.archidata.api;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

import org.atriasoft.archidata.api.FrontGeneric;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Response;

/** {@link FrontGeneric} serves only files inside its folder, a sibling folder with the same prefix included. */
class TestFrontGeneric {
	private static Path root;

	private static final class Front extends FrontGeneric {
		Front(final Path folder) {
			this.baseFrontFolder = folder.toString();
		}

		void setIdentity(final String name, final String version, final String buildDate) {
			this.appName = name;
			this.appVersion = version;
			this.appBuildDate = buildDate;
		}
	}

	private static List<PathSegment> segments(final String... names) {
		final List<PathSegment> out = new ArrayList<>();
		for (final String name : names) {
			out.add(new PathSegment() {
				@Override
				public String getPath() {
					return name;
				}

				@Override
				public MultivaluedMap<String, String> getMatrixParameters() {
					return new MultivaluedHashMap<>();
				}
			});
		}
		return out;
	}

	@BeforeAll
	static void createFolders() throws Exception {
		root = Files.createTempDirectory("archidata-front");
		Files.createDirectories(root.resolve("front"));
		Files.createDirectories(root.resolve("front-old"));
		Files.writeString(root.resolve("front/index.html"), "<html></html>", StandardCharsets.UTF_8);
		Files.writeString(root.resolve("front/app.js"), "console.log(1);", StandardCharsets.UTF_8);
		Files.writeString(root.resolve("front-old/config.json"), "{\"secret\":1}", StandardCharsets.UTF_8);
	}

	@Test
	void fileInsideTheFolderIsServed() throws Exception {
		final Response response = new Front(root.resolve("front")).retrive1(segments("app.js"));
		Assertions.assertEquals(200, response.getStatus());
	}

	@Test
	void siblingFolderWithSamePrefixIsRefused() {
		final NotFoundException ex = Assertions.assertThrows(NotFoundException.class,
				() -> new Front(root.resolve("front")).retrive1(segments("..", "front-old", "config.json")));
		Assertions.assertFalse(ex.getMessage().contains("config"));
	}

	@Test
	void parentFolderIsRefused() {
		Assertions.assertThrows(NotFoundException.class,
				() -> new Front(root.resolve("front")).retrive1(segments("..", "..", "etc", "passwd.json")));
	}

	@Test
	void symbolicLinkOutOfTheFolderIsRefused() throws Exception {
		final Path link = root.resolve("front/link.json");
		if (!Files.exists(link)) {
			Files.createSymbolicLink(link, root.resolve("front-old/config.json"));
		}
		Assertions.assertThrows(NotFoundException.class,
				() -> new Front(root.resolve("front")).retrive1(segments("link.json")));
	}

	private static String sha256(final byte[] data) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
	}

	private static JsonNode manifestOf(final Front front) throws Exception {
		final Response response = front.retrive1(segments("karbone-manifest.json"));
		Assertions.assertEquals(200, response.getStatus());
		Assertions.assertEquals("application/json", response.getMediaType().toString());
		final String cache = response.getHeaderString("Cache-Control");
		Assertions.assertTrue(cache.contains("no-cache"), cache);
		return new ObjectMapper().readTree((byte[]) response.getEntity());
	}

	@Test
	void manifestListsServedFilesWithTheirDigest() throws Exception {
		final Path folder = Files.createDirectories(root.resolve("manifest-front"));
		Files.createDirectories(folder.resolve("assets"));
		Files.createDirectories(folder.resolve("outside"));
		final byte[] js = "console.log('chunk');".getBytes(StandardCharsets.UTF_8);
		Files.write(folder.resolve("index.html"), "<html></html>".getBytes(StandardCharsets.UTF_8));
		Files.write(folder.resolve("assets/index-1.js"), js);
		Files.write(folder.resolve("assets/chunk-2.js"), js);
		Files.write(folder.resolve("assets/my file (1).js"), js); // characters Karbone refuses
		Files.write(folder.resolve("notes.txt"), new byte[] { 1 }); // extension not served
		Files.write(folder.resolve("README"), new byte[] { 1 }); // no extension
		Files.write(folder.resolve("karbone-manifest.json"), "{\"fake\":1}".getBytes(StandardCharsets.UTF_8));
		Files.createSymbolicLink(folder.resolve("secret.json"), root.resolve("front-old/config.json"));
		final Front front = new Front(folder);
		front.setIdentity("karusic", "1.2.3", "2026-12-15T10:00:00Z");
		final JsonNode manifest = manifestOf(front);
		Assertions.assertEquals("karusic", manifest.get("app").asText());
		Assertions.assertEquals("1.2.3", manifest.get("version").asText());
		Assertions.assertEquals("2026-12-15T10:00:00Z", manifest.get("buildDate").asText());
		final JsonNode files = manifest.get("files");
		final List<String> paths = new ArrayList<>();
		for (final JsonNode item : files) {
			paths.add(item.get("path").asText());
		}
		Assertions.assertEquals(List.of("assets/chunk-2.js", "assets/index-1.js", "index.html"), paths);
		final JsonNode first = files.get(0);
		Assertions.assertEquals(js.length, first.get("size").asLong());
		Assertions.assertEquals(sha256(js), first.get("sha256").asText());
		Assertions.assertEquals("application/javascript", first.get("type").asText());
		Assertions.assertEquals("text/html", files.get(2).get("type").asText());
		Assertions.assertFalse(manifest.toString().contains(root.toString()));
	}

	@Test
	void manifestIsNotReplacedByIndexHtml() throws Exception {
		final Path folder = Files.createDirectories(root.resolve("manifest-front-2"));
		Files.writeString(folder.resolve("index.html"), "<html></html>", StandardCharsets.UTF_8);
		final Response response = new Front(folder).retrive1(segments("karbone-manifest.json"));
		Assertions.assertEquals("application/json", response.getMediaType().toString());
		final JsonNode manifest = new ObjectMapper().readTree((byte[]) response.getEntity());
		Assertions.assertEquals(1, manifest.get("files").size());
		// without identity: version and date are derived from the files
		Assertions.assertEquals(16, manifest.get("version").asText().length());
		Assertions.assertFalse(manifest.get("buildDate").asText().isEmpty());
	}

	@Test
	void missingFolderGivesNotFoundForTheManifest() {
		Assertions.assertThrows(NotFoundException.class,
				() -> new Front(root.resolve("does-not-exist")).retrive1(segments("karbone-manifest.json")));
	}

	@Test
	void missingFileMessageDoesNotEchoTheName() {
		final NotFoundException ex = Assertions.assertThrows(NotFoundException.class,
				() -> new Front(root.resolve("front")).retrive1(segments("missing-name.js")));
		Assertions.assertFalse(ex.getMessage().contains("missing-name"));
	}
}
