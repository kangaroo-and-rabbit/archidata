package test.atriasoft.archidata.backup;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.ReadableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.atriasoft.archidata.backup.BackupEngine;
import org.atriasoft.archidata.backup.BackupEngine.EngineBackupType;
import org.atriasoft.archidata.backup.BackupService;
import org.atriasoft.archidata.backup.BackupServiceBridge;
import org.atriasoft.archidata.backup.BackupStart;
import org.atriasoft.archidata.tools.ConfigBaseVariable;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import com.exceptionfactory.jagged.RecipientStanzaReader;
import com.exceptionfactory.jagged.framework.stream.StandardDecryptingChannelFactory;
import com.exceptionfactory.jagged.x25519.X25519KeyPairGenerator;
import com.exceptionfactory.jagged.x25519.X25519RecipientStanzaReaderFactory;
import com.mongodb.client.MongoCollection;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import test.atriasoft.archidata.ConfigureDb;

/** I-02: the archives are encrypted with age for public keys only; the private key stays offline. */
public class TestBackupEncryption {
	private static final String COLLECTION = "backupEncryption";
	private static final String BASE_NAME = "encrypted";
	/** A value of the database that must never appear on the disk in clear. */
	private static final String MARKER = "clear-marker-7f3a9c";
	private static final byte[] AGE_HEADER = "age-encryption.org/v1\n".getBytes(StandardCharsets.US_ASCII);
	private static final int WAIT_SECONDS = 30;

	private Path tempRoot;
	private Path store;

	/** A generated age key pair, as {@code age-keygen} writes it. */
	private record AgeKey(
			String recipient,
			String identity) {
		static AgeKey generate() throws Exception {
			final KeyPair pair = new X25519KeyPairGenerator().generateKeyPair();
			return new AgeKey(pair.getPublic().toString(), pair.getPrivate().toString());
		}

		/** The content of the {@code key.txt} file {@code age-keygen -o key.txt} writes. */
		String identityFile() {
			return "# created: 2026-12-14T10:00:00+01:00\n# public key: " + this.recipient + "\n" + this.identity
					+ "\n";
		}
	}

	@BeforeAll
	public static void configureDb() throws Exception {
		ConfigureDb.configure();
	}

	@AfterAll
	public static void removeDb() throws IOException {
		ConfigureDb.clear();
	}

	@BeforeEach
	public void setUp() throws IOException {
		this.tempRoot = Files.createTempDirectory("test_backup_encryption_");
		this.store = this.tempRoot.resolve("store");
		collection().drop();
		collection().insertOne(new Document("name", "one").append("secret", MARKER));
		collection().insertOne(new Document("name", "two").append("secret", MARKER));
	}

	@AfterEach
	public void tearDown() throws IOException {
		ConfigBaseVariable.setBackupAgeRecipients(null);
		ConfigBaseVariable.setBackupAgeRecipientsFile(null);
		BackupTestTools.deleteRecursive(this.tempRoot);
	}

	private static MongoCollection<Document> collection() {
		return ConfigureDb.da.getInterface().getDatabase().getCollection(COLLECTION);
	}

	private BackupEngine engine(final AgeKey... keys) {
		final BackupEngine engine = new BackupEngine(this.store, BASE_NAME, EngineBackupType.JSON_EXTENDED);
		engine.addCollection(COLLECTION);
		engine.setEnableStoreOrRestoreData(false);
		engine.setAgeRecipients(Stream.of(keys).map(AgeKey::recipient).toList());
		return engine;
	}

	private List<String> namesIn() throws IOException {
		try (Stream<Path> files = Files.list(this.store)) {
			return files.map(file -> file.getFileName().toString()).sorted().toList();
		}
	}

	private static String sha256(final Path file) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
	}

	/** Decrypt as {@code age -d -i key.txt archive.age > archive.tar.gz} does, then read the tar.gz. */
	private Map<String, String> decryptAndExtract(final Path archive, final AgeKey key) throws Exception {
		final RecipientStanzaReader reader = X25519RecipientStanzaReaderFactory
				.newRecipientStanzaReader(key.identity());
		final Path clear = this.tempRoot.resolve("decrypted.tar.gz");
		try (ReadableByteChannel channel = new StandardDecryptingChannelFactory()
				.newDecryptingChannel(Files.newByteChannel(archive), List.of(reader));
				InputStream in = Channels.newInputStream(channel)) {
			Files.copy(in, clear);
		}
		try {
			return BackupTestTools.extractTarGzToMap(clear);
		} finally {
			Files.delete(clear);
		}
	}

	private static void assertEncryptedOnDisk(final Path archive) throws IOException {
		final byte[] bytes = Files.readAllBytes(archive);
		Assertions.assertTrue(bytes.length > AGE_HEADER.length);
		for (int i = 0; i < AGE_HEADER.length; i++) {
			Assertions.assertEquals(AGE_HEADER[i], bytes[i], "the archive must start with the age header");
		}
		final String raw = new String(bytes, StandardCharsets.ISO_8859_1);
		Assertions.assertFalse(raw.contains(MARKER), "a value of the database is on the disk in clear");
		Assertions.assertFalse(raw.contains(COLLECTION), "a collection name is on the disk in clear");
	}

	@Test
	public void testRoundTripWithTheOfflineKey() throws Exception {
		final AgeKey key = AgeKey.generate();
		final BackupEngine engine = engine(key);
		Assertions.assertTrue(engine.isEncrypted());
		engine.store("2026-12-14");
		Assertions.assertEquals(List.of("encrypted_2026-12-14.tar.gz.age", "encrypted_2026-12-14.tar.gz.age.sha256"),
				namesIn(), "nothing else, no clear temporary file, is left on the disk");
		final Path archive = this.store.resolve("encrypted_2026-12-14.tar.gz.age");
		assertEncryptedOnDisk(archive);
		// The sum is the one of the file on the disk: it is checked without the private key.
		Assertions.assertTrue(Files.readString(BackupEngine.checksumPath(archive)).startsWith(sha256(archive)));
		final Map<String, String> content = decryptAndExtract(archive, key);
		Assertions.assertTrue(content.keySet().stream().anyMatch(name -> name.contains(COLLECTION)),
				content.keySet().toString());
		Assertions.assertTrue(content.values().stream().anyMatch(value -> value.contains(MARKER)));
	}

	private static Path findOnPath(final String program) {
		final String path = System.getenv("PATH");
		if (path == null) {
			return null;
		}
		for (final String folder : path.split(File.pathSeparator)) {
			final Path candidate = Path.of(folder, program);
			if (Files.isExecutable(candidate)) {
				return candidate;
			}
		}
		return null;
	}

	/** The restore procedure of doc/backup.md, with the reference CLI; skipped when {@code age} is not installed. */
	@Test
	public void testTheAgeCommandDecryptsTheArchive() throws Exception {
		final Path age = findOnPath("age");
		Assumptions.assumeTrue(age != null, "the age command is not installed");
		final AgeKey key = AgeKey.generate();
		engine(key).store("2026-12-14");
		final Path archive = this.store.resolve("encrypted_2026-12-14.tar.gz.age");
		final Path keyFile = Files.writeString(this.tempRoot.resolve("key.txt"), key.identityFile());
		final Path clear = this.tempRoot.resolve("encrypted_2026-12-14.tar.gz");
		final Process process = new ProcessBuilder(age.toString(), "-d", "-i", keyFile.toString(), "-o",
				clear.toString(), archive.toString()).redirectErrorStream(true).start();
		final String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		Assertions.assertTrue(process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS));
		Assertions.assertEquals(0, process.exitValue(), output);
		Assertions.assertTrue(
				BackupTestTools.extractTarGzToMap(clear).values().stream().anyMatch(value -> value.contains(MARKER)));
	}

	@Test
	public void testEveryRecipientCanDecrypt() throws Exception {
		final AgeKey first = AgeKey.generate();
		final AgeKey second = AgeKey.generate();
		final BackupEngine engine = engine(first, second, first);
		Assertions.assertEquals(List.of(first.recipient(), second.recipient()), engine.getAgeRecipients());
		engine.store("2026-12-14");
		final Path archive = this.store.resolve("encrypted_2026-12-14.tar.gz.age");
		for (final AgeKey key : List.of(first, second)) {
			Assertions.assertTrue(decryptAndExtract(archive, key).values().stream().anyMatch(v -> v.contains(MARKER)));
		}
		Assertions.assertThrows(Exception.class, () -> decryptAndExtract(archive, AgeKey.generate()));
	}

	@Test
	public void testWithoutRecipientTheArchiveStaysInClear() throws Exception {
		final BackupEngine engine = engine();
		Assertions.assertFalse(engine.isEncrypted());
		engine.store("2026-12-14");
		Assertions.assertEquals(List.of("encrypted_2026-12-14.tar.gz", "encrypted_2026-12-14.tar.gz.sha256"),
				namesIn());
		collection().drop();
		Assertions.assertTrue(engine.restoreFile(this.store.resolve("encrypted_2026-12-14.tar.gz"), COLLECTION));
		Assertions.assertEquals(2, collection().countDocuments());
	}

	@Test
	public void testRestoreNeedsThePrivateKeyGivenAtRestoreTime() throws Exception {
		final AgeKey key = AgeKey.generate();
		final BackupEngine engine = engine(key);
		engine.store("2026-12-14");
		final Path archive = this.store.resolve("encrypted_2026-12-14.tar.gz.age");
		collection().drop();

		final IOException withoutKey = Assertions.assertThrows(IOException.class,
				() -> engine.restoreFile(archive, COLLECTION));
		Assertions.assertTrue(withoutKey.getMessage().contains("age -d"), withoutKey.getMessage());
		Assertions.assertEquals(0, collection().countDocuments(), "nothing is restored without the key");

		engine.setRestoreIdentities(AgeKey.generate().identityFile());
		final IOException wrongKey = Assertions.assertThrows(IOException.class,
				() -> engine.restoreFile(archive, COLLECTION));
		Assertions.assertFalse(wrongKey.getMessage().contains("AGE-SECRET-KEY"), wrongKey.getMessage());
		Assertions.assertEquals(0, collection().countDocuments());

		engine.setRestoreIdentities(key.identityFile());
		Assertions.assertTrue(engine.restoreFile(archive, COLLECTION));
		Assertions.assertEquals(2, collection().countDocuments());
	}

	@Test
	public void testTheOfflineProcedureRestoresTheDecryptedFile() throws Exception {
		final AgeKey key = AgeKey.generate();
		final BackupEngine engine = engine(key);
		engine.store("2026-12-14");
		final Path archive = this.store.resolve("encrypted_2026-12-14.tar.gz.age");
		final Path clear = this.tempRoot.resolve("encrypted_2026-12-14.tar.gz");
		final RecipientStanzaReader reader = X25519RecipientStanzaReaderFactory
				.newRecipientStanzaReader(key.identity());
		try (ReadableByteChannel channel = new StandardDecryptingChannelFactory()
				.newDecryptingChannel(Files.newByteChannel(archive), List.of(reader));
				InputStream in = Channels.newInputStream(channel)) {
			Files.copy(in, clear);
		}
		collection().drop();
		// An engine without any key, as on the server: the clear file has no sidecar, so the sum is not required.
		final BackupEngine restorer = new BackupEngine(this.tempRoot, BASE_NAME, EngineBackupType.JSON_EXTENDED);
		restorer.setEnableStoreOrRestoreData(false);
		Assertions.assertTrue(restorer.restoreFile(clear, COLLECTION));
		Assertions.assertEquals(2, collection().countDocuments());
	}

	@Test
	public void testRestoreLatestChecksEveryKeyBeforeWriting() throws Exception {
		final AgeKey key = AgeKey.generate();
		final BackupEngine engine = engine(key);
		final Date fullDate = engine.store("2026-01-01_00:00:00.000_full");
		collection().insertOne(new Document("name", "three"));
		Assertions.assertNotNull(engine.storeDeltaIfChanged("2026-01-01_00:15:00.000", fullDate));
		final List<Path> chain = engine.getLatestRestoreChain();
		Assertions.assertEquals(
				List.of("encrypted_2026-01-01_00:00:00.000_full.tar.gz.age",
						"encrypted_2026-01-01_00:15:00.000_delta.tar.gz.age"),
				chain.stream().map(path -> path.getFileName().toString()).toList());
		Assertions.assertNotNull(engine.getLastFullBackupDate(), "the date of the full is read from its name");
		collection().drop();

		Assertions.assertThrows(IOException.class, engine::restoreLatest);
		Assertions.assertEquals(0, collection().countDocuments(), "nothing is restored without the key");

		final BackupEngine restorer = engine();
		restorer.setRestoreIdentities(key.identityFile());
		Assertions.assertTrue(restorer.restoreLatest());
		Assertions.assertEquals(3, collection().countDocuments());
	}

	@Test
	public void testAnIdenticalEncryptedDeltaIsDroppedUntilARestart() throws Exception {
		final AgeKey key = AgeKey.generate();
		final BackupEngine engine = engine(key);
		final Date fullDate = engine.store("2026-01-01_00:00:00.000_full");
		Assertions.assertNotNull(engine.storeDeltaIfChanged("2026-01-01_00:15:00.000", fullDate));
		// The same content: the engine compares it with what it kept in memory, without the private key.
		Assertions.assertNull(engine.storeDeltaIfChanged("2026-01-01_00:30:00.000", fullDate));
		Assertions.assertEquals(4, namesIn().size(), namesIn().toString());
		// After a restart nothing tells the previous content: the delta is kept.
		Assertions.assertNotNull(engine(key).storeDeltaIfChanged("2026-01-01_00:45:00.000", fullDate));
		collection().insertOne(new Document("name", "three"));
		Assertions.assertNotNull(engine.storeDeltaIfChanged("2026-01-01_01:00:00.000", fullDate));
		Assertions.assertTrue(namesIn().stream().noneMatch(name -> name.endsWith("_tmp")), namesIn().toString());
	}

	@Test
	public void testAPrivateKeyIsRefusedAsARecipientWithoutBeingShown() throws Exception {
		final AgeKey key = AgeKey.generate();
		final BackupEngine engine = new BackupEngine(this.store, BASE_NAME, EngineBackupType.JSON_EXTENDED);
		final IllegalArgumentException privateKey = Assertions.assertThrows(IllegalArgumentException.class,
				() -> engine.setAgeRecipients(List.of(key.identity())));
		Assertions.assertFalse(privateKey.getMessage().contains(key.identity()), privateKey.getMessage());
		final IllegalArgumentException lowerCase = Assertions.assertThrows(IllegalArgumentException.class,
				() -> engine.setAgeRecipients(List.of(key.identity().toLowerCase())));
		Assertions.assertFalse(lowerCase.getMessage().toLowerCase().contains(key.identity().toLowerCase()));
		Assertions.assertThrows(IllegalArgumentException.class, () -> engine.setAgeRecipients(List.of("age1notakey")));
		Assertions.assertFalse(engine.isEncrypted());
		final IllegalArgumentException badIdentity = Assertions.assertThrows(IllegalArgumentException.class,
				() -> engine.setRestoreIdentities("# comment\n" + key.recipient() + "\n"));
		Assertions.assertFalse(badIdentity.getMessage().contains(key.recipient()), badIdentity.getMessage());
	}

	@Test
	public void testTheRecipientsComeFromTheVariableAndTheFile() throws Exception {
		final AgeKey first = AgeKey.generate();
		final AgeKey second = AgeKey.generate();
		final AgeKey third = AgeKey.generate();
		Files.createDirectories(this.store);
		final Path file = Files.writeString(this.tempRoot.resolve("recipients.txt"),
				"# USB key 1\n" + third.recipient() + "\n\n  " + first.recipient() + "  \n");
		ConfigBaseVariable.setBackupAgeRecipients(first.recipient() + ", " + second.recipient());
		ConfigBaseVariable.setBackupAgeRecipientsFile(file.toString());
		Assertions.assertEquals(List.of(first.recipient(), second.recipient(), third.recipient()),
				ConfigBaseVariable.getBackupAgeRecipients());

		ConfigBaseVariable.setBackupAgeRecipients(null);
		ConfigBaseVariable.setBackupAgeRecipientsFile(this.tempRoot.resolve("missing.txt").toString());
		Assertions.assertThrows(IllegalStateException.class, ConfigBaseVariable::getBackupAgeRecipients);
		Files.writeString(file, "# nothing but comments\n\n");
		ConfigBaseVariable.setBackupAgeRecipientsFile(file.toString());
		Assertions.assertThrows(IllegalStateException.class, ConfigBaseVariable::getBackupAgeRecipients);

		ConfigBaseVariable.setBackupAgeRecipientsFile(null);
		Assertions.assertEquals(List.of(), ConfigBaseVariable.getBackupAgeRecipients());
	}

	private static List<ILoggingEvent> logsOfANewService(final Path folder) throws Exception {
		final Logger logger = (Logger) LoggerFactory.getLogger(BackupService.class);
		final ListAppender<ILoggingEvent> appender = new ListAppender<>();
		appender.start();
		logger.addAppender(appender);
		try {
			BackupServiceBridge.on(folder, BASE_NAME, List.of(), List.of(COLLECTION));
		} finally {
			logger.detachAppender(appender);
		}
		return appender.list;
	}

	@Test
	public void testAServiceWithoutRecipientWarnsAndStaysInClear() throws Exception {
		final List<ILoggingEvent> logs = logsOfANewService(this.store);
		Assertions.assertTrue(logs.stream().anyMatch(
				event -> event.getLevel() == Level.WARN && event.getFormattedMessage().contains("NOT encrypted")),
				logs.toString());
	}

	@Test
	public void testAServiceWithARecipientEncryptsItsBackups() throws Exception {
		final AgeKey key = AgeKey.generate();
		ConfigBaseVariable.setBackupAgeRecipients(key.recipient());
		final List<ILoggingEvent> logs = logsOfANewService(this.store);
		Assertions.assertTrue(logs.stream().noneMatch(event -> event.getLevel().isGreaterOrEqual(Level.WARN)),
				logs.toString());

		final BackupService service = BackupServiceBridge.on(this.store, BASE_NAME, List.of(), List.of(COLLECTION));
		Assertions.assertEquals(BackupStart.STARTED, service.startAsync());
		final long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS);
		while (service.getState().running()) {
			Assertions.assertTrue(System.nanoTime() < limit, "the backup did not finish");
			Thread.sleep(5);
		}
		Assertions.assertEquals(1, service.getState().archives().size(), service.getState().toString());
		final List<String> names = namesIn();
		final List<String> archives = names.stream().filter(name -> !name.endsWith(BackupEngine.SUFFIX_SHA256))
				.toList();
		Assertions.assertEquals(1, archives.size(), names.toString());
		Assertions.assertTrue(archives.get(0).endsWith(".tar.gz.age"), names.toString());
		final Path archive = this.store.resolve(archives.get(0));
		assertEncryptedOnDisk(archive);
		Assertions.assertTrue(decryptAndExtract(archive, key).values().stream().anyMatch(v -> v.contains(MARKER)));
	}
}
