package org.atriasoft.archidata.api;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.swagger.v3.oas.annotations.Operation;
import jakarta.annotation.security.PermitAll;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.NotSupportedException;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.core.CacheControl;
import jakarta.ws.rs.core.PathSegment;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.Response.ResponseBuilder;

/**
 * JAX-RS resource that serves static front-end files (HTML, JS, CSS, images, etc.) from a configurable folder.
 *
 * <p>Subclass this resource and set {@link #baseFrontFolder} to point to your front-end build output directory.</p>
 */
public class FrontGeneric {
	private static final Logger LOGGER = LoggerFactory.getLogger(FrontGeneric.class);

	/** Base directory path from which front-end static files are served. */
	protected String baseFrontFolder = "/data/front";

	/** Name of the application, written in {@code karbone-manifest.json} ({@code app}). */
	protected String appName = "unknown";

	/**
	 * Version of the application, written in the manifest. Give the one the application already answers
	 * in its health check (same build, same image). When {@code null}, a digest of the listed files is used.
	 */
	protected String appVersion = null;

	/** Build date (ISO-8601) written in the manifest. When {@code null}, the newest file date is used. */
	protected String appBuildDate = null;

	/** Name of the manifest, answered before any file is looked up. */
	private static final String MANIFEST_NAME = "karbone-manifest.json";

	/** Paths a manifest may list: segments of {@code [A-Za-z0-9._~@+-]}, never {@code .} nor {@code ..}. */
	private static final Pattern MANIFEST_PATH = Pattern
			.compile("(?!\\.{1,2}(/|$))[A-Za-z0-9._~@+-]+(/(?!\\.{1,2}(/|$))[A-Za-z0-9._~@+-]+)*");

	/** Audio and video are not code of the front: never listed in the manifest. */
	private static final Set<String> MEDIA_EXTENSIONS = Set.of("mka", "mkv", "webm", "mp3", "mp4", "m4a", "ogg", "oga",
			"ogv", "wav", "flac", "avi", "mov", "opus");

	/** File name with a build hash of 8 characters containing a digit ({@code index-Ab3dE9fG.js}). */
	private static final Pattern FINGERPRINTED = Pattern
			.compile(".*[-.](?=[A-Za-z_]*[0-9])[A-Za-z0-9_]{8}\\.[A-Za-z0-9]{1,5}");

	/** How long a failed computation of the manifest is kept before trying again. */
	private static final long MANIFEST_FAILURE_MILLIS = 5000;

	/** Manifests already computed, by front folder and identity (the resource is created for each request). */
	private static final Map<String, ManifestEntry> MANIFESTS = new ConcurrentHashMap<>();

	/** Largest file listed in the manifest, in bytes: the copy kept by Karbone only holds the code of the front. */
	protected long manifestMaxFileSize = 20L * 1024 * 1024;

	/**
	 * Minimum delay between two checks of the front folder for a change (a front rebuilt in place), in
	 * milliseconds. A check reads no file.
	 */
	protected long manifestRevalidateMillis = 10_000;

	/** Default constructor used by the JAX-RS resource framework. */
	public FrontGeneric() {}

	private String getExtension(final String filename) {
		if (filename.contains(".")) {
			return filename.substring(filename.lastIndexOf(".") + 1);
		}
		return "";
	}

	/**
	 * Resolves a requested file inside {@link #baseFrontFolder}, or refuses it.
	 * <p>
	 * The comparison is done on normalized {@link java.nio.file.Path}s ({@link java.nio.file.Path#startsWith(java.nio.file.Path)} compares whole
	 * name elements): {@code ../front-old/x} is refused even when the base is {@code /data/front}. A
	 * symbolic link that leads out of the base is refused too.
	 * </p>
	 * @param fileName The file asked for, relative to the base folder.
	 * @return The resolved file, inside the base folder.
	 * @throws NotFoundException If the file is outside the base folder (or the base folder does not exist).
	 */
	protected java.nio.file.Path resolveInBase(final String fileName) {
		final java.nio.file.Path base;
		try {
			base = Paths.get(this.baseFrontFolder).toRealPath();
		} catch (final IOException ex) {
			LOGGER.error("Front folder is not available: {}", ex.getMessage());
			throw new NotFoundException("Not found");
		}
		final java.nio.file.Path requested = base.resolve(fileName).normalize();
		if (!requested.startsWith(base)) {
			LOGGER.warn("Refuse a front path outside of the base folder");
			throw new NotFoundException("Not found");
		}
		if (Files.exists(requested)) {
			try {
				if (!requested.toRealPath().startsWith(base)) {
					LOGGER.warn("Refuse a front link that leads outside of the base folder");
					throw new NotFoundException("Not found");
				}
			} catch (final IOException ex) {
				throw new NotFoundException("Not found");
			}
		}
		return requested;
	}

	/**
	 * Media type of a file served by the front, from its extension.
	 * @param extention The extension, without the dot.
	 * @return The media type, or {@code null} when the extension is not served.
	 */
	private static String mimeTypeOf(final String extention) {
		return switch (extention.toLowerCase(Locale.ROOT)) {
			case "jpg", "jpeg" -> "image/jpeg";
			case "gif" -> "image/gif";
			case "png" -> "image/png";
			case "svg" -> "image/svg+xml";
			case "webp" -> "image/webp";
			case "js" -> "application/javascript";
			case "json" -> "application/json";
			case "ico" -> "image/x-icon";
			case "html" -> "text/html";
			case "css" -> "text/css";
			case "mka" -> "audio/x-matroska";
			case "mkv" -> "video/x-matroska";
			case "webm" -> "video/webm";
			default -> null;
		};
	}

	/** A file the manifest lists: its path relative to the front folder, the real file, size and date. */
	private record Candidate(
			String relative,
			java.nio.file.Path real,
			long size,
			long modified,
			String type) {}

	/** Cache entry of one front: the manifest, when it was last checked and the signature it was built from. */
	private static final class ManifestEntry {
		byte[] body = null;
		String signature = null;
		long checkedAt = 0;
		long failedUntil = 0;
	}

	/**
	 * Called each time a manifest is computed from scratch (hashing every file). Does nothing; a test overrides it
	 * to count the computations.
	 */
	protected void onManifestBuild() {
		// nothing
	}

	/**
	 * Lists the files the manifest holds, sorted by path. Only regular files whose real path stays inside the base
	 * folder (a link that leads out is skipped), with an extension this resource serves, outside hidden files and
	 * folders (a segment starting with a dot), with a path of {@code [A-Za-z0-9._~@+-]} segments, that are not audio
	 * or video and not above {@link #manifestMaxFileSize}. The manifest itself is not listed. An unreadable folder
	 * is skipped with a warning.
	 */
	private List<Candidate> listCandidates(final java.nio.file.Path base) throws IOException {
		final List<Candidate> found = new ArrayList<>();
		Files.walkFileTree(base, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(final java.nio.file.Path dir, final BasicFileAttributes attrs) {
				final java.nio.file.Path name = dir.getFileName();
				if (!dir.equals(base) && name != null && name.toString().startsWith(".")) {
					return FileVisitResult.SKIP_SUBTREE;
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(final java.nio.file.Path file, final BasicFileAttributes attrs) {
				try {
					final Candidate candidate = toCandidate(base, file);
					if (candidate != null) {
						found.add(candidate);
					}
				} catch (final IOException ex) {
					LOGGER.warn("Front manifest: skip an unreadable file: {}", ex.getClass().getSimpleName());
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(final java.nio.file.Path file, final IOException ex) {
				LOGGER.warn("Front manifest: skip an unreadable entry: {}", ex.getClass().getSimpleName());
				return FileVisitResult.CONTINUE;
			}
		});
		found.sort(Comparator.comparing(Candidate::relative));
		return found;
	}

	private Candidate toCandidate(final java.nio.file.Path base, final java.nio.file.Path file) throws IOException {
		if (!Files.isRegularFile(file)) {
			return null;
		}
		final String relative = base.relativize(file).toString().replace(File.separatorChar, '/');
		final String extention = getExtension(relative);
		final String type = extention.length() != 0 && extention.length() <= 5 ? mimeTypeOf(extention) : null;
		if (type == null || MANIFEST_NAME.equals(relative)
				|| MEDIA_EXTENSIONS.contains(extention.toLowerCase(Locale.ROOT))) {
			return null;
		}
		for (final String segment : relative.split("/")) {
			if (segment.startsWith(".")) {
				return null;
			}
		}
		if (!MANIFEST_PATH.matcher(relative).matches()) {
			LOGGER.warn("Front manifest: skip a file whose path has characters outside of [A-Za-z0-9._~@+-]");
			return null;
		}
		final java.nio.file.Path real = file.toRealPath();
		if (!real.startsWith(base)) {
			LOGGER.warn("Front manifest: skip a link that leads outside of the base folder");
			return null;
		}
		final long size = Files.size(real);
		if (size > this.manifestMaxFileSize) {
			LOGGER.warn("Front manifest: skip a file of {} bytes, above the limit of {}", size,
					this.manifestMaxFileSize);
			return null;
		}
		return new Candidate(relative, real, size, Files.getLastModifiedTime(real).toMillis(), type);
	}

	/** Cheap signature of a listing (count, total size, newest date): no file is read. */
	private static String signatureOf(final List<Candidate> candidates) {
		long total = 0;
		long newest = 0;
		for (final Candidate candidate : candidates) {
			total += candidate.size();
			newest = Math.max(newest, candidate.modified());
		}
		return candidates.size() + ":" + total + ":" + newest;
	}

	/** Builds the manifest of the front from its (sorted) listing: size, SHA-256 and media type of each file. */
	private byte[] buildManifest(final List<Candidate> candidates) throws IOException {
		onManifestBuild();
		final List<Map<String, Object>> files = new ArrayList<>();
		final MessageDigest global = newDigest();
		long newest = 0;
		for (final Candidate candidate : candidates) {
			final MessageDigest digest = newDigest();
			long size = 0;
			try (InputStream in = Files.newInputStream(candidate.real())) {
				final byte[] buffer = new byte[65536];
				int count;
				while ((count = in.read(buffer)) > 0) {
					digest.update(buffer, 0, count);
					size += count;
				}
			}
			final String hash = HexFormat.of().formatHex(digest.digest());
			newest = Math.max(newest, candidate.modified());
			global.update((candidate.relative() + ":" + hash + "\n").getBytes(StandardCharsets.UTF_8));
			final Map<String, Object> item = new LinkedHashMap<>();
			item.put("path", candidate.relative());
			item.put("size", size);
			item.put("sha256", hash);
			item.put("type", candidate.type());
			files.add(item);
		}
		final Map<String, Object> manifest = new LinkedHashMap<>();
		manifest.put("app", this.appName);
		manifest.put("version",
				this.appVersion != null ? this.appVersion : HexFormat.of().formatHex(global.digest()).substring(0, 16));
		manifest.put("buildDate",
				this.appBuildDate != null ? this.appBuildDate : Instant.ofEpochMilli(newest).toString());
		manifest.put("files", files);
		return new ObjectMapper().writeValueAsBytes(manifest);
	}

	private static MessageDigest newDigest() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (final NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	/**
	 * The manifest of this front. One computation at a time per front (the other requests wait for it and share
	 * its result); the result is kept and, at most every {@link #manifestRevalidateMillis}, checked against a cheap
	 * signature of the folder (no file read) and recomputed only if it changed. A failure is kept a few seconds.
	 */
	private byte[] currentManifest() {
		final String key = this.baseFrontFolder + '\0' + this.appName + '\0' + this.appVersion + '\0'
				+ this.appBuildDate;
		final ManifestEntry entry = MANIFESTS.computeIfAbsent(key, k -> new ManifestEntry());
		synchronized (entry) {
			final long now = System.currentTimeMillis();
			if (entry.body != null && now - entry.checkedAt < this.manifestRevalidateMillis) {
				return entry.body;
			}
			if (now < entry.failedUntil) {
				throw new NotFoundException("Not found");
			}
			try {
				final java.nio.file.Path base = Paths.get(this.baseFrontFolder).toRealPath();
				final List<Candidate> candidates = listCandidates(base);
				final String signature = signatureOf(candidates);
				if (entry.body == null || !signature.equals(entry.signature)) {
					entry.body = buildManifest(candidates);
					entry.signature = signature;
				}
				entry.checkedAt = now;
				entry.failedUntil = 0;
				return entry.body;
			} catch (final IOException | RuntimeException ex) {
				LOGGER.error("Front manifest is not available: {}", ex.getClass().getSimpleName());
				entry.failedUntil = now + MANIFEST_FAILURE_MILLIS;
				throw new NotFoundException("Not found");
			}
		}
	}

	/** Answers {@code karbone-manifest.json}, never cached by the client. */
	private Response manifest() {
		final CacheControl cc = new CacheControl();
		cc.setNoCache(true);
		cc.setNoStore(true);
		return Response.ok(currentManifest()).type("application/json").cacheControl(cc).build();
	}

	/**
	 * True when the file name carries a build hash (Vite: {@code index-Ab3dE9fG.js}): its content never changes
	 * under that name, so it may be kept a while. Anything else (index.html first) must be revalidated, otherwise
	 * a client would pair a fresh manifest with a stale page.
	 */
	private static boolean isFingerprinted(final String filePathName) {
		final String name = filePathName.substring(filePathName.lastIndexOf('/') + 1);
		return FINGERPRINTED.matcher(name).matches();
	}

	private Response retrive(final String fileName) throws Exception {
		if (MANIFEST_NAME.equals(fileName)) {
			return manifest();
		}
		// Prevent path traversal: the resolved path must stay within baseFrontFolder
		String filePathName = resolveInBase(fileName).toString();
		final String extention = getExtension(filePathName);
		String mineType = null;
		LOGGER.debug("try retrive : '{}' '{}'", filePathName, extention);
		if (extention.length() != 0 && extention.length() <= 5) {
			mineType = mimeTypeOf(extention);
			if (mineType == null) {
				throw new NotSupportedException("Not supported file type");
			}
		} else {
			mineType = "text/html";
			filePathName = resolveInBase("index.html").toString();
		}
		LOGGER.debug("    ==> '{}'", filePathName);
		// reads input image
		final File download = new File(filePathName);
		if (!download.exists()) {
			throw new NotFoundException("Not found");
		}
		final ResponseBuilder response = Response.ok(download);
		// use this if I want to download the file:
		// response.header("Content-Disposition", "attachment; filename=" + fileName);
		final CacheControl cc = new CacheControl();
		if (isFingerprinted(filePathName)) {
			cc.setMaxAge(60);
			cc.setNoCache(false);
		} else {
			cc.setNoCache(true);
		}
		response.cacheControl(cc);
		response.type(mineType);

		return response.build();
	}

	/**
	 * Serves the index.html page for root GET requests.
	 * @return A response containing the index.html file.
	 * @throws Exception If the file cannot be read or the MIME type is unsupported.
	 */
	@GET
	@PermitAll()
	@Operation(description = "Retrieve native element (index)", tags = "SYSTEM")
	// @Produces(MediaType.APPLICATION_OCTET_STREAM)
	// @CacheMaxAge(time = 1, unit = TimeUnit.DAYS)
	public Response retrive0() throws Exception {
		return retrive("index.html");
	}

	/**
	 * Serves a specific file from the front-end directory based on the URL path segments.
	 * @param segments The URL path segments identifying the file to serve.
	 * @return A response containing the requested file.
	 * @throws Exception If the file is not found or the MIME type is unsupported.
	 */
	@GET
	@Path("{any: .*}")
	@PermitAll()
	@Operation(description = "Get specific file from the front environment", tags = "SYSTEM")
	// @Produces(MediaType.APPLICATION_OCTET_STREAM)
	// @CacheMaxAge(time = 10, unit = TimeUnit.DAYS)
	public Response retrive1(@PathParam("any") final List<PathSegment> segments) throws Exception {
		String filename = "";
		for (final PathSegment elem : segments) {
			if (!filename.isEmpty()) {
				filename += File.separator;
			}
			filename += elem.getPath();
		}
		return retrive(filename);
	}
}
