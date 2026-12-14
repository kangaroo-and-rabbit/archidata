package test.atriasoft.archidata.tools;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.atriasoft.archidata.tools.ConfigBaseVariable;
import org.atriasoft.archidata.tools.JWTWrapper;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.OctetSequenceKey;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jose.jwk.gen.OctetSequenceKeyGenerator;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import test.atriasoft.archidata.apiExtern.Common;

/** Fetching the SSO public key (https only, bounded, no redirection) and the rate of the refreshes. */
class TestJwtSsoKey {
	private static HttpServer server;
	private static String baseUrl;
	private static String currentKey;
	private static String weakKey;
	private static final AtomicReference<String> RECEIVED_API_KEY = new AtomicReference<>();
	private static final AtomicInteger TARGET_CALLS = new AtomicInteger();
	/** Key of an SSO that switched to ES256 (rotation at its restart). */
	private static ECKey ecKey;
	private static ECKey p384Key;
	private static OctetSequenceKey octKey;

	private static void reply(final HttpExchange exchange, final String publicKey) throws IOException {
		final byte[] data = ("{\"key\":"
				+ com.fasterxml.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(publicKey) + "}")
						.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().add("Content-Type", "application/json");
		exchange.sendResponseHeaders(200, data.length);
		try (OutputStream os = exchange.getResponseBody()) {
			os.write(data);
		}
	}

	@BeforeAll
	static void startServer() throws Exception {
		Assertions.assertNotNull(Common.ADMIN_TOKEN);
		currentKey = JWTWrapper.getPublicKeyJson();
		weakKey = new RSAKeyGenerator(1024, true).generate().toPublicJWK().toJSONString();
		ecKey = new ECKeyGenerator(Curve.P_256).keyID("sso-es256").generate();
		p384Key = new ECKeyGenerator(Curve.P_384).generate();
		octKey = new OctetSequenceKeyGenerator(256).generate();
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/good/public_key", exchange -> {
			RECEIVED_API_KEY.set(exchange.getRequestHeaders().getFirst("ApiKey"));
			reply(exchange, currentKey);
		});
		server.createContext("/weak/public_key", exchange -> reply(exchange, weakKey));
		server.createContext("/ec/public_key", exchange -> reply(exchange, ecKey.toPublicJWK().toJSONString()));
		server.createContext("/p384/public_key", exchange -> reply(exchange, p384Key.toPublicJWK().toJSONString()));
		server.createContext("/oct/public_key", exchange -> reply(exchange, octKey.toJSONString()));
		server.createContext("/nokey/public_key", exchange -> reply(exchange, null));
		server.createContext("/redirect/public_key", exchange -> {
			exchange.getResponseHeaders().add("Location", baseUrl + "/target/public_key");
			exchange.sendResponseHeaders(302, -1);
			exchange.close();
		});
		server.createContext("/target/public_key", exchange -> {
			TARGET_CALLS.incrementAndGet();
			reply(exchange, weakKey);
		});
		server.start();
		baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@AfterAll
	static void stopServer() {
		server.stop(0);
		JWTWrapper.initValidateToken(currentKey);
		JWTWrapper.setRefreshTrigger(null);
		ConfigBaseVariable.setSsoToken(null);
	}

	@Test
	void plainHttpToAnotherHostIsRefused() {
		Assertions.assertThrows(IOException.class,
				() -> JWTWrapper.initLocalTokenRemote("http://sso.example.com/karso/api/", "test"));
		Assertions.assertThrows(IOException.class,
				() -> JWTWrapper.initLocalTokenRemote("ftp://sso.example.com/karso/api/", "test"));
	}

	/** Whether the address is refused before any connection (and not because nothing listens there). */
	private static boolean refusedAddress(final String address) {
		try {
			JWTWrapper.initLocalTokenRemote(address, "test");
			return false;
		} catch (final IOException ex) {
			return ex.getMessage() != null && ex.getMessage().startsWith("The SSO address must use https");
		} catch (final Exception ex) {
			return false;
		}
	}

	@Test
	void onlyRealLoopbackHostsAreAcceptedOverHttp() {
		// Port 1: nothing listens, an accepted address fails on the connection, not on the check.
		for (final String host : new String[] { "127.0.0.1", "127.8.9.10", "localhost", "LocalHost", "[::1]",
				"[0:0:0:0:0:0:0:1]" }) {
			Assertions.assertFalse(refusedAddress("http://" + host + ":1/sso/"), host);
		}
		for (final String host : new String[] { "127.evil.example", "127.0.0.1.evil.example", "127.0.0.1.nip.io",
				"localhost.evil.example", "127.1", "0177.0.0.1", "127.0.0.256", "2130706433", "[::2]",
				"[::ffff:8.8.8.8]", "10.0.0.1" }) {
			Assertions.assertTrue(refusedAddress("http://" + host + ":1/sso/"), host);
		}
	}

	@Test
	void plainHttpDockerAddressFailsLoudlyUnlessAllowed() {
		final String docker = "http://karso_back_service:80/karso/api/";
		final IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class,
				() -> JWTWrapper.checkSsoAddress(docker));
		Assertions.assertTrue(ex.getMessage().contains("SSO_ALLOW_INSECURE=true"), ex.getMessage());
		Assertions.assertTrue(ex.getMessage().contains("karso_back_service:80"), ex.getMessage());
		Assertions.assertDoesNotThrow(() -> JWTWrapper.checkSsoAddress("https://sso.example.com/karso/api/"));
		Assertions.assertDoesNotThrow(() -> JWTWrapper.checkSsoAddress("http://127.0.0.1:1/karso/api/"));
		// The startup (creation of the refresh thread) stops on the refused address.
		ConfigBaseVariable.setSsoAddress(docker);
		try {
			final IllegalStateException atStartup = Assertions.assertThrows(IllegalStateException.class,
					org.atriasoft.archidata.UpdateJwtPublicKey::new);
			Assertions.assertTrue(atStartup.getMessage().contains("SSO_ALLOW_INSECURE"), atStartup.getMessage());
			JWTWrapper.setAllowInsecureSsoAddress(true);
			Assertions.assertDoesNotThrow(() -> JWTWrapper.checkSsoAddress(docker));
			Assertions.assertDoesNotThrow(org.atriasoft.archidata.UpdateJwtPublicKey::new);
		} finally {
			JWTWrapper.setAllowInsecureSsoAddress(false);
			ConfigBaseVariable.setSsoAddress(null);
		}
		Assertions.assertDoesNotThrow(org.atriasoft.archidata.UpdateJwtPublicKey::new);
	}

	@Test
	void loopbackHttpIsAcceptedAndSendsTheToken() throws Exception {
		ConfigBaseVariable.setSsoToken("sso-secret");
		try {
			JWTWrapper.initLocalTokenRemote(baseUrl + "/good/", "test");
		} finally {
			ConfigBaseVariable.setSsoToken(null);
		}
		Assertions.assertEquals("sso-secret", RECEIVED_API_KEY.get());
		Assertions.assertEquals(currentKey, JWTWrapper.getPublicKeyJson());
	}

	@Test
	void weakKeyIsRefused() {
		Assertions.assertThrows(IOException.class, () -> JWTWrapper.initLocalTokenRemote(baseUrl + "/weak/", "test"));
		Assertions.assertEquals(currentKey, JWTWrapper.getPublicKeyJson());
	}

	@Test
	void redirectionIsNotFollowed() throws Exception {
		JWTWrapper.initLocalTokenRemote(baseUrl + "/redirect/", "test");
		Assertions.assertEquals(0, TARGET_CALLS.get());
		Assertions.assertEquals(currentKey, JWTWrapper.getPublicKeyJson());
	}

	@Test
	void unknownSignatureRefreshesTheKeyOncePerInterval() throws Exception {
		final RSAKey otherKey = new RSAKeyGenerator(2048).generate();
		final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).build(),
				new JWTClaimsSet.Builder().subject(new ObjectId().toHexString()).issuer("Karso")
						.expirationTime(Date.from(Instant.now().plusSeconds(60))).build());
		jwt.sign(new RSASSASigner(otherKey));
		final String token = jwt.serialize();
		final AtomicInteger refreshes = new AtomicInteger();
		JWTWrapper.setRefreshTrigger(refreshes::incrementAndGet);
		try {
			for (int iii = 0; iii < 5; iii++) {
				Assertions.assertNull(JWTWrapper.validateToken(token, "Karso", null));
			}
		} finally {
			JWTWrapper.setRefreshTrigger(null);
		}
		Assertions.assertEquals(1, refreshes.get());
	}

	@Test
	void rotationOfTheSsoFromRsaToEcIsFollowed() throws Exception {
		// The SSO restarted with an ES256 key: its new tokens reach a server that still knows the RSA key.
		final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).type(JOSEObjectType.JWT).build(),
				new JWTClaimsSet.Builder().subject(new ObjectId().toHexString()).issuer("Karso")
						.expirationTime(Date.from(Instant.now().plusSeconds(60))).build());
		jwt.sign(new ECDSASigner(ecKey));
		final String token = jwt.serialize();
		final AtomicInteger refreshes = new AtomicInteger();
		JWTWrapper.setRefreshTrigger(() -> {
			refreshes.incrementAndGet();
			try {
				// What the refresh thread of UpdateJwtPublicKey does.
				JWTWrapper.initLocalTokenRemote(baseUrl + "/ec/", "test");
			} catch (final Exception ex) {
				throw new IllegalStateException(ex);
			}
		});
		try {
			Assertions.assertNull(JWTWrapper.validateToken(token, "Karso", null), "the RSA key is still known");
			Assertions.assertEquals(1, refreshes.get());
			Assertions.assertEquals(ecKey.toPublicJWK().toJSONString(), JWTWrapper.getPublicKeyJson());
			Assertions.assertNotNull(JWTWrapper.validateToken(token, "Karso", null));
			// The tokens of the old RSA key are refused from now on.
			Assertions.assertNull(JWTWrapper.validateToken(Common.ADMIN_TOKEN, "Karso", null));
		} finally {
			JWTWrapper.setRefreshTrigger(null);
			JWTWrapper.initValidateToken(currentKey);
		}
		Assertions.assertNotNull(JWTWrapper.validateToken(Common.ADMIN_TOKEN, "Karso", null));
	}

	@Test
	void otherCurvesSymmetricKeysAndMissingKeysAreRefused() {
		for (final String path : new String[] { "/p384/", "/oct/", "/nokey/" }) {
			final IOException ex = Assertions.assertThrows(IOException.class,
					() -> JWTWrapper.initLocalTokenRemote(baseUrl + path, "test"), path);
			Assertions.assertFalse(ex.getMessage().contains(octKey.getKeyValue().toString()), "no key material");
			Assertions.assertEquals(currentKey, JWTWrapper.getPublicKeyJson(), path);
		}
	}
}
