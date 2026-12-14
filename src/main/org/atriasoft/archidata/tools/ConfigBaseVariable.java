package org.atriasoft.archidata.tools;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Central configuration holder initialized from environment variables.
 *
 * <p>All fields are populated from the corresponding environment variables at class loading
 * and can be set via setters before the configuration is locked. Secrets are read through
 * {@link SecretReader}, so {@code <NAME>_FILE} is accepted for each of them; an unusable secret file
 * stops the application here, at startup. Once {@link #lock()} is called,
 * no further modifications are allowed unless {@link #allowReconfiguration(boolean)} was called
 * with {@code true} beforehand (typically only in test environments).</p>
 *
 * <p>Attempting to unlock a locked configuration without reconfiguration permission will log the
 * full stack trace, flush logs, and terminate the JVM immediately — this is treated as a security
 * violation.</p>
 */
public class ConfigBaseVariable {
	private ConfigBaseVariable() {
		// Utility class
	}

	private static final Logger LOGGER = LoggerFactory.getLogger(ConfigBaseVariable.class);
	private static final SecretReader SECRETS = new SecretReader(System::getenv);

	private static boolean locked = false;
	private static boolean reconfigurationAllowed = false;

	private static String tmpDataFolder;
	private static String dataFolder;
	private static String dbAbleToCreate;
	private static String dbHost;
	private static String dbPort;
	private static String dbUser;
	private static String dbKeepConnected;
	private static String dbTls;
	private static String dbAuthSource;
	private static String dbPassword;
	private static String dbName;
	private static String apiAddress;
	private static String ssoAddress;
	private static String ssoToken;
	private static String ssoAllowInsecure;
	private static String testMode;
	private static String eMailFrom;
	private static String eMailLogin;
	private static String eMailPassword;
	private static String thumbnailFormat;
	private static String thumbnailWidth;
	private static String dataDecryptEnable;
	private static String queryStatisticsFile;
	private static String queryStatisticsPeriod;
	private static byte[] encryptDefaultKey;
	private static String encryptKeysDir;
	private static String corsAllowedOrigins;
	private static String apiDocEnabled;
	private static String backupAgeRecipients;
	private static String backupAgeRecipientsFile;
	private static Class<?>[] dbInterfacesClasses;

	/**
	 * Checks that the configuration is not locked before allowing a set operation. The setters must run before
	 * {@code lock()}; calling {@code unlock()} to get around it halts the JVM unless
	 * {@link #allowReconfiguration(boolean)} was set to {@code true}.
	 * @param fieldName The name of the field being set (for error messages).
	 * @throws IllegalStateException If the configuration is locked.
	 */
	private static void checkNotLocked(final String fieldName) {
		if (locked) {
			throw new IllegalStateException(
					"Configuration is locked. Cannot modify '" + fieldName + "'. Call unlock() first.");
		}
	}

	/**
	 * Enables or disables the ability to unlock a locked configuration.
	 * This must be called BEFORE {@link #lock()} and is intended for test environments only.
	 *
	 * <p>In production, this should never be called — leaving reconfiguration disabled means
	 * {@link #lock()} is permanent and any attempt to {@link #unlock()} will crash the JVM.</p>
	 *
	 * @param allowed {@code true} to allow future unlock() calls, {@code false} to forbid them.
	 */
	public static void allowReconfiguration(final boolean allowed) {
		reconfigurationAllowed = allowed;
	}

	/**
	 * Locks the configuration, preventing any further modifications via setters.
	 * Typically called after server startup.
	 *
	 * <p>If {@link #allowReconfiguration(boolean)} was not called with {@code true},
	 * this lock is permanent — any call to {@link #unlock()} will terminate the JVM.</p>
	 */
	public static void lock() {
		locked = true;
		LOGGER.info("Configuration locked (reconfiguration {})", reconfigurationAllowed ? "allowed" : "FORBIDDEN");
	}

	/**
	 * Unlocks the configuration, allowing modifications via setters.
	 * Only works if {@link #allowReconfiguration(boolean)} was called with {@code true}.
	 *
	 * <p>If reconfiguration is not allowed, this method logs the full stack trace of the caller,
	 * flushes logs, and terminates the JVM with exit code 1. This is treated as a security violation.</p>
	 */
	public static void unlock() {
		if (!reconfigurationAllowed) {
			final RuntimeException violation = new RuntimeException(
					"SECURITY VIOLATION: unauthorized attempt to unlock configuration");
			LOGGER.error("==========================================================");
			LOGGER.error("SECURITY VIOLATION: unauthorized attempt to unlock configuration.");
			LOGGER.error("Caller stack trace:", violation);
			LOGGER.error("The JVM will now terminate.");
			LOGGER.error("==========================================================");
			// Deliberate System.err use (the only one besides the logger): this message must be visible even if
			// logging is misconfigured, as the JVM is about to be halted
			System.err.println("SECURITY VIOLATION: unauthorized attempt to unlock configuration.");
			violation.printStackTrace(System.err);
			System.err.flush();
			// Terminate immediately — Runtime.halt bypasses shutdown hooks
			Runtime.getRuntime().halt(1);
		}
		locked = false;
		LOGGER.info("Configuration unlocked");
	}

	/**
	 * Returns whether the configuration is currently locked.
	 * @return {@code true} if locked.
	 */
	public static boolean isLocked() {
		return locked;
	}

	// ========== Setters ==========

	/**
	 * Sets the temporary data folder path.
	 * @param value the new temporary data folder path
	 */
	public static void setTmpDataFolder(final String value) {
		checkNotLocked("tmpDataFolder");
		tmpDataFolder = value;
	}

	/**
	 * Sets the data folder path.
	 * @param value the new data folder path
	 */
	public static void setDataFolder(final String value) {
		checkNotLocked("dataFolder");
		dataFolder = value;
	}

	/**
	 * Sets whether the database may be created automatically.
	 * @param value the new "able to create" flag value
	 */
	public static void setDbAbleToCreate(final String value) {
		checkNotLocked("dbAbleToCreate");
		dbAbleToCreate = value;
	}

	/**
	 * Sets the database host.
	 * @param value the new database host
	 */
	public static void setDbHost(final String value) {
		checkNotLocked("dbHost");
		dbHost = value;
	}

	/**
	 * Sets the database port.
	 * @param value the new database port
	 */
	public static void setDbPort(final String value) {
		checkNotLocked("dbPort");
		dbPort = value;
	}

	/**
	 * Sets the database user.
	 * @param value the new database user
	 */
	public static void setDbUser(final String value) {
		checkNotLocked("dbUser");
		dbUser = value;
	}

	/**
	 * Sets whether the database connection is kept alive.
	 * @param value the new "keep connected" flag value
	 */
	public static void setDbKeepConnected(final String value) {
		checkNotLocked("dbKeepConnected");
		dbKeepConnected = value;
	}

	/**
	 * Sets whether the database connection uses TLS ({@code DB_TLS}).
	 * @param value {@code "true"} to enable TLS
	 */
	public static void setDbTls(final String value) {
		checkNotLocked("dbTls");
		dbTls = value;
	}

	/**
	 * Sets the authentication database of the connection ({@code DB_AUTH_SOURCE}).
	 * @param value the authentication database, or {@code null} for the default
	 */
	public static void setDbAuthSource(final String value) {
		checkNotLocked("dbAuthSource");
		dbAuthSource = value;
	}

	/**
	 * Sets the database password.
	 * @param value the new database password
	 */
	public static void setDbPassword(final String value) {
		checkNotLocked("dbPassword");
		dbPassword = value;
	}

	/**
	 * Sets the database name ({@code DB_DATABASE}).
	 * @param value the new database name
	 */
	public static void setDbName(final String value) {
		checkNotLocked("bdDatabase");
		dbName = value;
	}

	/**
	 * Sets the database name ({@code DB_DATABASE}).
	 * @param value the new database name
	 * @deprecated misspelt name, use {@link #setDbName(String)}, the counterpart of {@link #getDBName()}.
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static void setBdDatabase(final String value) {
		setDbName(value);
	}

	/**
	 * Sets the API address.
	 * @param value the new API address
	 */
	public static void setApiAddress(final String value) {
		checkNotLocked("apiAdress");
		apiAddress = value;
	}

	/**
	 * Sets the SSO address.
	 * @param value the new SSO address
	 */
	public static void setSsoAddress(final String value) {
		checkNotLocked("ssoAdress");
		ssoAddress = value;
	}

	/**
	 * Sets the SSO token.
	 * @param value the new SSO token
	 */
	public static void setSsoToken(final String value) {
		checkNotLocked("ssoToken");
		ssoToken = value;
	}

	/**
	 * Sets the test mode flag.
	 * @param value the new test mode value
	 */
	public static void setTestMode(final String value) {
		checkNotLocked("testMode");
		testMode = value;
	}

	/**
	 * Sets the "from" address used for outgoing e-mails.
	 * @param value the new e-mail "from" address
	 */
	public static void setEMailFrom(final String value) {
		checkNotLocked("eMailFrom");
		eMailFrom = value;
	}

	/**
	 * Sets the login used for the e-mail account.
	 * @param value the new e-mail login
	 */
	public static void setEMailLogin(final String value) {
		checkNotLocked("eMailLogin");
		eMailLogin = value;
	}

	/**
	 * Sets the password used for the e-mail account.
	 * @param value the new e-mail password
	 */
	public static void setEMailPassword(final String value) {
		checkNotLocked("eMailPassword");
		eMailPassword = value;
	}

	/**
	 * Sets the thumbnail output format.
	 * @param value the new thumbnail format
	 */
	public static void setThumbnailFormat(final String value) {
		checkNotLocked("thumbnailFormat");
		thumbnailFormat = value;
	}

	/**
	 * Sets the thumbnail width.
	 * @param value the new thumbnail width
	 */
	public static void setThumbnailWidth(final String value) {
		checkNotLocked("thumbnailWidth");
		thumbnailWidth = value;
	}

	/**
	 * Sets the path of the query-statistics JSON file. Setting a non-empty value enables the
	 * query-statistics collection mode.
	 * @param value the new query-statistics file path, or {@code null} to disable the mode
	 */
	public static void setQueryStatisticsFile(final String value) {
		checkNotLocked("queryStatisticsFile");
		queryStatisticsFile = value;
	}

	/**
	 * Sets the cron expression driving the query-statistics flush period.
	 * @param value the new cron expression
	 */
	public static void setQueryStatisticsPeriod(final String value) {
		checkNotLocked("queryStatisticsPeriod");
		queryStatisticsPeriod = value;
	}

	/**
	 * Enables or disables the decryption of {@code @DataEncrypt} fields on read.
	 * @param value {@code "true"} to allow decryption, anything else (or {@code null}) to forbid it.
	 */
	public static void setDataDecryptEnabled(final String value) {
		checkNotLocked("dataDecryptEnable");
		dataDecryptEnable = value;
	}

	/**
	 * Enables or disables the decryption of {@code @DataEncrypt} fields on read.
	 * @param value {@code "true"} to allow decryption, anything else (or {@code null}) to forbid it.
	 * @deprecated use {@link #setDataDecryptEnabled(String)}, the counterpart of {@link #getDataDecryptEnabled()}.
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static void setDataDecryptEnable(final String value) {
		setDataDecryptEnabled(value);
	}

	/**
	 * Sets the raw bytes of the base encryption key (logical name {@code "default"}).
	 * @param value the key material (raw or Base64 symmetric key, or PEM asymmetric key), may be {@code null}.
	 */
	public static void setEncryptDefaultKey(final byte[] value) {
		checkNotLocked("encryptDefaultKey");
		encryptDefaultKey = value == null ? null : value.clone();
	}

	/**
	 * Sets the directory scanned for additional named encryption keys.
	 * @param value the directory path, may be {@code null}.
	 */
	public static void setEncryptKeysDir(final String value) {
		checkNotLocked("encryptKeysDir");
		encryptKeysDir = value;
	}

	/**
	 * Sets the origins allowed by {@code CORSFilter}, separated by commas.
	 * @param value the origin list (for example {@code "https://app.example.com,http://localhost:4200"}), may be
	 *              {@code null} to allow any origin without credentials.
	 */
	public static void setCorsAllowedOrigins(final String value) {
		checkNotLocked("corsAllowedOrigins");
		corsAllowedOrigins = value;
	}

	/**
	 * Enables or disables the API documentation endpoints (OpenAPI specification and Swagger UI).
	 * @param value {@code "true"} to enable them, anything else (or {@code null}) to answer 404.
	 */
	public static void setApiDocEnabled(final String value) {
		checkNotLocked("apiDocEnabled");
		apiDocEnabled = value;
	}

	/**
	 * Sets the age public keys the backup archives are encrypted for ({@code BACKUP_AGE_RECIPIENTS}).
	 * @param value the {@code age1...} recipients, separated by commas or blanks, may be {@code null}.
	 */
	public static void setBackupAgeRecipients(final String value) {
		checkNotLocked("backupAgeRecipients");
		backupAgeRecipients = value;
	}

	/**
	 * Sets the file holding the age public keys the backup archives are encrypted for
	 * ({@code BACKUP_AGE_RECIPIENTS_FILE}).
	 * @param value path of a recipients file (one {@code age1...} per line, {@code #} comments), may be {@code null}.
	 */
	public static void setBackupAgeRecipientsFile(final String value) {
		checkNotLocked("backupAgeRecipientsFile");
		backupAgeRecipientsFile = value;
	}

	/**
	 * Reloads all configuration values from environment variables and unlocks the configuration.
	 * Only works if reconfiguration is allowed. Primarily used for testing.
	 *
	 * <p>If reconfiguration is not allowed and the configuration is locked,
	 * this will trigger the same security violation as {@link #unlock()}.</p>
	 */
	public static void clearAllValue() {
		if (locked) {
			unlock();
		}
		tmpDataFolder = System.getenv("DATA_TMP_FOLDER");
		dataFolder = System.getenv("DATA_FOLDER");
		dbAbleToCreate = System.getenv("DB_ABLE_TO_CREATE");
		dbHost = System.getenv("DB_HOST");
		dbPort = System.getenv("DB_PORT");
		dbUser = System.getenv("DB_USER");
		dbKeepConnected = System.getenv("DB_KEEP_CONNECTED");
		dbTls = System.getenv("DB_TLS");
		dbAuthSource = System.getenv("DB_AUTH_SOURCE");
		dbPassword = readSecret("DB_PASSWORD");
		dbName = System.getenv("DB_DATABASE");
		apiAddress = System.getenv("API_ADDRESS");
		ssoAddress = System.getenv("SSO_ADDRESS");
		ssoToken = readSecret("SSO_TOKEN");
		ssoAllowInsecure = System.getenv("SSO_ALLOW_INSECURE");
		testMode = System.getenv("TEST_MODE");
		eMailFrom = System.getenv("EMAIL_FROM");
		eMailLogin = System.getenv("EMAIL_LOGIN");
		eMailPassword = readSecret("EMAIL_PASSWORD");
		thumbnailFormat = System.getenv("THUMBNAIL_FORMAT");
		thumbnailWidth = System.getenv("THUMBNAIL_WIDTH");
		dataDecryptEnable = System.getenv("DATA_DECRYPT_ENABLE");
		queryStatisticsFile = System.getenv("QUERY_STATISTICS_FILE");
		queryStatisticsPeriod = System.getenv("QUERY_STATISTICS_PERIOD");
		encryptDefaultKey = readSecretBytes("DATA_ENCRYPT_KEY");
		encryptKeysDir = System.getenv("DATA_ENCRYPT_KEYS_DIR");
		corsAllowedOrigins = System.getenv("CORS_ALLOWED_ORIGINS");
		apiDocEnabled = System.getenv("API_DOC_ENABLED");
		backupAgeRecipients = System.getenv("BACKUP_AGE_RECIPIENTS");
		backupAgeRecipientsFile = System.getenv("BACKUP_AGE_RECIPIENTS_FILE");
		dbInterfacesClasses = new Class<?>[0];
	}

	/**
	 * Reads a secret of the application, from {@code <name>_FILE} or from the variable {@code <name>}.
	 *
	 * @param name the base environment variable name.
	 * @return the secret, or {@code null} if neither variable is defined.
	 * @throws IllegalStateException if the file cannot be read or is empty, or if the secret is in the
	 *         environment while {@code SECRETS_FILE_ONLY=true}.
	 * @see SecretReader#read(String)
	 */
	public static String readSecret(final String name) {
		return SECRETS.read(name);
	}

	/**
	 * Reads a binary secret of the application, from {@code <name>_FILE} or from the variable {@code <name>}.
	 *
	 * @param name the base environment variable name.
	 * @return the secret bytes, or {@code null} if neither variable is defined.
	 * @throws IllegalStateException if the file cannot be read or is empty, or if the secret is in the
	 *         environment while {@code SECRETS_FILE_ONLY=true}.
	 * @see SecretReader#readBytes(String)
	 */
	public static byte[] readSecretBytes(final String name) {
		return SECRETS.readBytes(name);
	}

	static {
		clearAllValue();
	}

	// ========== Getters ==========

	/**
	 * Returns the temporary data folder path, defaulting to {@code "./data/tmp"}.
	 * @return The temporary data folder path.
	 */
	public static String getTmpDataFolder() {
		if (tmpDataFolder == null) {
			return "./data/tmp";
		}
		return tmpDataFolder;
	}

	/**
	 * Returns the media data folder path, defaulting to {@code "./data/media"}.
	 * @return The media data folder path.
	 */
	public static String getDataFolder() {
		if (dataFolder == null) {
			return "./data/media";
		}
		return dataFolder;
	}

	/**
	 * Returns the media data folder path, defaulting to {@code "./data/media"}.
	 * @return The media data folder path.
	 * @deprecated use {@link #getDataFolder()}, the counterpart of {@link #setDataFolder(String)}.
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static String getMediaDataFolder() {
		return getDataFolder();
	}

	/**
	 * Returns whether the database can be created automatically, defaulting to {@code true}.
	 * @return {@code true} if database creation is allowed.
	 */
	public static boolean getDBAbleToCreate() {
		if (dbAbleToCreate == null) {
			return true;
		}
		return Boolean.parseBoolean(dbAbleToCreate);
	}

	/**
	 * Returns the database host, defaulting to {@code "localhost"}.
	 * @return The database host address.
	 */
	public static String getDBHost() {
		if (dbHost == null) {
			return "localhost";
		}
		return dbHost;
	}

	/**
	 * Returns the database port, defaulting to {@code 27017}.
	 * @return The database port number (between 1 and 65535).
	 * @throws IllegalArgumentException if the configured value is not an integer between 1 and 65535.
	 */
	public static int getDBPort() {
		if (dbPort == null) {
			return 27017;
		}
		final int port;
		try {
			port = Integer.parseInt(dbPort.trim());
		} catch (final NumberFormatException ex) {
			throw new IllegalArgumentException("Invalid DB port '" + dbPort + "': not an integer", ex);
		}
		if (port < 1 || port > 65535) {
			throw new IllegalArgumentException("Invalid DB port '" + dbPort + "': must be between 1 and 65535");
		}
		return port;
	}

	/**
	 * Returns the database login user name, defaulting to {@code "root"}.
	 * @return The database login user name.
	 */
	public static String getDBUser() {
		if (dbUser == null) {
			return "root";
		}
		return dbUser;
	}

	/**
	 * Returns the database login user name, defaulting to {@code "root"}.
	 * @return The database login user name.
	 * @deprecated use {@link #getDBUser()}, the counterpart of {@link #setDbUser(String)} ({@code DB_USER}).
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static String getDBLogin() {
		return getDBUser();
	}

	/**
	 * Returns the database password.
	 * @return The database password.
	 * @throws IllegalStateException If the database password is not configured.
	 */
	public static String getDBPassword() {
		if (dbPassword == null) {
			throw new IllegalStateException(
					"DB_PASSWORD is not configured. Set DB_PASSWORD_FILE or DB_PASSWORD, or call setDbPassword().");
		}
		return dbPassword;
	}

	/**
	 * Returns the database name, or {@code null} if not configured.
	 * @return The database name.
	 */
	public static String getDBName() {
		return dbName;
	}

	/**
	 * Returns whether the database connection should be kept alive, defaulting to {@code false}.
	 * @return {@code true} if the connection should be kept alive.
	 */
	public static boolean getDBKeepConnected() {
		if (dbKeepConnected == null) {
			return false;
		}
		return Boolean.parseBoolean(dbKeepConnected);
	}

	/**
	 * Returns whether the database connection uses TLS ({@code DB_TLS}), defaulting to {@code false}.
	 * @return {@code true} if TLS is enabled
	 */
	public static boolean getDBTls() {
		return Boolean.parseBoolean(dbTls);
	}

	/**
	 * Returns the authentication database ({@code DB_AUTH_SOURCE}), or {@code null} when not configured (then
	 * {@code admin} for the {@code root} user, the driver default otherwise).
	 * @return the authentication database, or {@code null}
	 */
	public static String getDBAuthSource() {
		return dbAuthSource == null || dbAuthSource.isBlank() ? null : dbAuthSource;
	}

	/**
	 * Returns the local API address, defaulting to {@code "http://localhost:80/api/"}.
	 * @return The local API address.
	 */
	public static String getApiAddress() {
		if (apiAddress == null) {
			return "http://localhost:80/api/";
		}
		return apiAddress;
	}

	/**
	 * Returns the local API address, defaulting to {@code "http://localhost:80/api/"}.
	 * @return The local API address.
	 * @deprecated use {@link #getApiAddress()}, the counterpart of {@link #setApiAddress(String)} ({@code API_ADDRESS}).
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static String getLocalAddress() {
		return getApiAddress();
	}

	/**
	 * Returns the SSO server address, or {@code null} if not configured.
	 * @return The SSO server address.
	 */
	public static String getSSOAddress() {
		return ssoAddress;
	}

	/**
	 * Returns the SSO authentication token, or {@code null} if not configured.
	 * @return The SSO token.
	 */
	public static String getSSOToken() {
		return ssoToken;
	}

	/**
	 * Returns the SSO authentication token, or {@code null} if not configured.
	 * @return The SSO token.
	 * @deprecated use {@link #getSSOToken()}: the only getter of this class without the {@code get} prefix.
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static String ssoToken() {
		return getSSOToken();
	}

	/**
	 * Returns whether an {@code http://} {@code SSO_ADDRESS} to a host that is not a loopback one is accepted
	 * ({@code SSO_ALLOW_INSECURE}, for a trusted private network such as an internal Docker network).
	 * @return {@code true} when {@code SSO_ALLOW_INSECURE} is {@code true} (ignoring case); {@code false} by default.
	 */
	public static boolean getSsoAllowInsecure() {
		return Boolean.parseBoolean(ssoAllowInsecure);
	}

	/**
	 * Returns whether test mode is enabled, defaulting to {@code false}.
	 * @return {@code true} if test mode is enabled.
	 */
	public static boolean getTestMode() {
		if (testMode == null) {
			return false;
		}
		return Boolean.parseBoolean(testMode);
	}

	/**
	 * Record holding e-mail configuration (sender, login, password).
	 * @param from The sender e-mail address.
	 * @param login The login user name for the e-mail server.
	 * @param password The login password for the e-mail server.
	 */
	public record EMailConfig(
			String from,
			String login,
			String password) {}

	/**
	 * Returns the e-mail configuration, or {@code null} if any required field is missing.
	 * @return The e-mail configuration record, or {@code null}.
	 */
	public static EMailConfig getEMailConfig() {
		if (eMailFrom == null || eMailLogin == null || eMailPassword == null) {
			return null;
		}
		return new EMailConfig(eMailFrom, eMailLogin, eMailPassword);
	}

	/**
	 * Returns the database interface classes carried to {@link org.atriasoft.archidata.db.DbConfig}.
	 *
	 * <p>The list does not register any model: archidata only compares it in {@code DbConfig.equals}.</p>
	 * @return A copy of the array of database interface classes.
	 */
	public static Class<?>[] getDbInterfacesClasses() {
		return dbInterfacesClasses == null ? null : dbInterfacesClasses.clone();
	}

	/**
	 * Returns the database interface classes.
	 * @return A copy of the array of database interface classes.
	 * @deprecated misspelt name, use {@link #getDbInterfacesClasses()}.
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static Class<?>[] getBbInterfacesClasses() {
		return getDbInterfacesClasses();
	}

	/**
	 * Sets the database interface classes carried to {@link org.atriasoft.archidata.db.DbConfig}.
	 *
	 * <p>The list does not register any model: archidata only compares it in {@code DbConfig.equals}.</p>
	 * @param data The array of database interface classes, copied.
	 */
	public static void setDbInterfacesClasses(final Class<?>[] data) {
		checkNotLocked("dbInterfacesClasses");
		dbInterfacesClasses = data == null ? null : data.clone();
	}

	/**
	 * Sets the database interface classes.
	 * @param data The array of database interface classes, copied.
	 * @deprecated misspelt name, use {@link #setDbInterfacesClasses(Class[])}.
	 */
	@Deprecated(since = "0.55.0", forRemoval = true)
	public static void setBbInterfacesClasses(final Class<?>[] data) {
		setDbInterfacesClasses(data);
	}

	/**
	 * Returns the thumbnail image format, defaulting to {@code "png"}.
	 * @return The thumbnail format string (e.g. "png", "jpg").
	 */
	public static String getThumbnailFormat() {
		if (thumbnailFormat == null || thumbnailFormat.isEmpty()) {
			return "png";
		}
		return thumbnailFormat;
	}

	/**
	 * Returns the thumbnail width in pixels, defaulting to {@code 256}.
	 * @return The thumbnail width.
	 */
	public static int getThumbnailWidth() {
		if (thumbnailWidth == null || thumbnailWidth.isEmpty()) {
			return 256;
		}
		return Integer.parseInt(thumbnailWidth);
	}

	/**
	 * Returns the path of the JSON file where the query statistics are accumulated.
	 *
	 * <p>
	 * This is the switch of the whole query-statistics mode: when it is {@code null} or empty the
	 * collection is fully disabled and costs nothing at runtime. Set the environment variable
	 * {@code QUERY_STATISTICS_FILE} to a writable path to enable it.
	 * </p>
	 *
	 * @return The query-statistics file path, or {@code null} when the mode is disabled.
	 */
	public static String getQueryStatisticsFile() {
		if (queryStatisticsFile == null || queryStatisticsFile.isEmpty()) {
			return null;
		}
		return queryStatisticsFile;
	}

	/**
	 * Returns the cron expression driving the periodic flush of the query statistics to disk,
	 * defaulting to {@code "*&#47;10 * * * *"} (every 10 minutes).
	 *
	 * @return The flush period as a cron expression.
	 */
	public static String getQueryStatisticsPeriod() {
		if (queryStatisticsPeriod == null || queryStatisticsPeriod.isEmpty()) {
			return "*/10 * * * *";
		}
		return queryStatisticsPeriod;
	}

	/**
	 * Returns whether archidata is allowed to decrypt {@code @DataEncrypt} fields on read.
	 * Defaults to {@code false}: without explicit activation, encrypted fields are never decrypted.
	 * @return {@code true} if decryption is enabled.
	 */
	public static boolean getDataDecryptEnabled() {
		if (dataDecryptEnable == null) {
			return false;
		}
		return Boolean.parseBoolean(dataDecryptEnable);
	}

	/**
	 * Returns the raw bytes of the base encryption key, or {@code null} if not configured.
	 * @return The base key material.
	 */
	public static byte[] getEncryptDefaultKey() {
		return encryptDefaultKey == null ? null : encryptDefaultKey.clone();
	}

	/**
	 * Returns the directory scanned for additional named encryption keys, or {@code null}.
	 * @return The encryption keys directory path.
	 */
	public static String getEncryptKeysDir() {
		return encryptKeysDir;
	}

	/**
	 * Returns the origins allowed by {@code CORSFilter} ({@code CORS_ALLOWED_ORIGINS}, comma separated,
	 * blanks trimmed), or {@code null} when the variable is not set or blank.
	 * @return The allowed origins, or {@code null}.
	 */
	public static List<String> getCorsAllowedOrigins() {
		if (corsAllowedOrigins == null || corsAllowedOrigins.isBlank()) {
			return null;
		}
		return Arrays.stream(corsAllowedOrigins.split(",")).map(String::trim).filter(item -> !item.isEmpty()).toList();
	}

	/**
	 * Returns whether the API documentation endpoints ({@code openApiResource}, {@code SwaggerUiExternal}) answer
	 * ({@code API_DOC_ENABLED}). Defaults to {@code false}: they answer 404.
	 * @return {@code true} when {@code API_DOC_ENABLED} is {@code true} (ignoring case).
	 */
	public static boolean getApiDocEnabled() {
		return Boolean.parseBoolean(apiDocEnabled);
	}

	/**
	 * Returns the age public keys ({@code age1...}) the backup archives are encrypted for: those of
	 * {@code BACKUP_AGE_RECIPIENTS} (separated by commas or blanks) followed by those of the file named by
	 * {@code BACKUP_AGE_RECIPIENTS_FILE} (the format of {@code age -R}: one per line, blank lines and lines starting with
	 * {@code #} ignored), without duplicates. They are public keys, not secrets: the variable is accepted. The syntax of a
	 * key is checked by the backup engine.
	 * @return the recipients, empty when none is configured (the archives are then written in clear).
	 * @throws IllegalStateException if the file is named but can not be read or holds no recipient: a mistake there must
	 *         stop the startup, not leave the archives in clear.
	 */
	public static List<String> getBackupAgeRecipients() {
		final Set<String> out = new LinkedHashSet<>();
		if (backupAgeRecipients != null) {
			for (final String item : backupAgeRecipients.split("[,\\s]+")) {
				if (!item.isEmpty()) {
					out.add(item);
				}
			}
		}
		if (backupAgeRecipientsFile != null && !backupAgeRecipientsFile.isBlank()) {
			final List<String> lines;
			try {
				lines = Files.readAllLines(Path.of(backupAgeRecipientsFile.strip()), StandardCharsets.UTF_8);
			} catch (final IOException | UncheckedIOException | InvalidPathException ex) {
				throw new IllegalStateException("BACKUP_AGE_RECIPIENTS_FILE can not be read: " + ex.getMessage(), ex);
			}
			boolean found = false;
			for (final String line : lines) {
				final String item = line.strip();
				if (!item.isEmpty() && !item.startsWith("#")) {
					out.add(item);
					found = true;
				}
			}
			if (!found) {
				throw new IllegalStateException("BACKUP_AGE_RECIPIENTS_FILE holds no recipient");
			}
		}
		return List.copyOf(out);
	}
}
