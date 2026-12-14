package test.atriasoft.archidata.security;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.atriasoft.archidata.filter.PartRight;
import org.atriasoft.archidata.tools.JWTWrapper;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.MACSigner;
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

import test.atriasoft.archidata.apiExtern.Common;

/**
 * Signature algorithms of the tokens: RS256 (default) and ES256 (EC P-256). The algorithm of a token must be the one
 * of the known key: no confusion between RSA and EC, no {@code none}, no HMAC, no other curve.
 */
class TestJwtAlgorithms {
	private static final Logger LOGGER = LoggerFactory.getLogger(TestJwtAlgorithms.class);
	private static final String ISSUER = "Karso";
	private static final String APPLICATION = "karideo";
	/** A point of secp256k1 (its generator): a valid key on a curve that is not accepted. */
	private static final String SECP256K1_KEY = "{\"kty\":\"EC\",\"crv\":\"secp256k1\",\"x\":\""
			+ base64Url(hex("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798")) + "\",\"y\":\""
			+ base64Url(hex("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8")) + "\"}";

	/** The keys of the shared test tokens (Common), put back at the end: no public API returns the private key. */
	private static Object previousSigningKey;
	private static Object previousVerificationKey;

	private static Field field(final String name) throws Exception {
		final Field field = JWTWrapper.class.getDeclaredField(name);
		field.setAccessible(true);
		return field;
	}

	@BeforeAll
	static void saveKeys() throws Exception {
		Assertions.assertNotNull(Common.ADMIN_TOKEN);
		previousSigningKey = field("signingJWK").get(null);
		previousVerificationKey = field("verificationJWK").get(null);
	}

	@AfterAll
	static void restoreKeys() throws Exception {
		field("signingJWK").set(null, previousSigningKey);
		field("verificationJWK").set(null, previousVerificationKey);
	}

	@AfterEach
	void clearTrigger() {
		JWTWrapper.setRefreshTrigger(null);
	}

	private static byte[] hex(final String value) {
		final byte[] out = new byte[value.length() / 2];
		for (int iii = 0; iii < out.length; iii++) {
			out[iii] = (byte) Integer.parseInt(value.substring(2 * iii, 2 * iii + 2), 16);
		}
		return out;
	}

	private static String base64Url(final byte[] data) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(data);
	}

	/** A token of a user as karso writes it (roles on one application). */
	private static String userToken() {
		return JWTWrapper.generateJWToken(new ObjectId(), "test_user_login", ISSUER, APPLICATION,
				Map.of(APPLICATION, Map.of("USER", PartRight.READ_WRITE.getValue())), null, 60);
	}

	private static JWTClaimsSet claims() {
		return new JWTClaimsSet.Builder().subject(new ObjectId().toHexString()).issuer(ISSUER).audience(APPLICATION)
				.expirationTime(Date.from(Instant.now().plusSeconds(600))).build();
	}

	private static String signed(final JWSAlgorithm algorithm, final com.nimbusds.jose.JWSSigner signer)
			throws Exception {
		final SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(algorithm).type(JOSEObjectType.JWT).build(),
				claims());
		jwt.sign(signer);
		return jwt.serialize();
	}

	private static String algorithmOfToken(final String token) throws Exception {
		return SignedJWT.parse(token).getHeader().getAlgorithm().getName();
	}

	private static int signatureLength(final String token) {
		return token.length() - token.lastIndexOf('.') - 1;
	}

	@Test
	void es256TokenIsSignedAndAccepted() throws Exception {
		JWTWrapper.initLocalToken("kid-es256", JWSAlgorithm.ES256);
		final String token = userToken();
		Assertions.assertNotNull(token);
		final SignedJWT parsed = SignedJWT.parse(token);
		Assertions.assertEquals(JWSAlgorithm.ES256, parsed.getHeader().getAlgorithm());
		Assertions.assertEquals(JOSEObjectType.JWT, parsed.getHeader().getType());
		// 64 bytes (R || S) in base64url.
		Assertions.assertEquals(86, signatureLength(token));
		Assertions.assertNotNull(JWTWrapper.validateToken(token, ISSUER, APPLICATION));
		final ECKey publicKey = ECKey.parse(JWTWrapper.getPublicKeyJson());
		Assertions.assertEquals(Curve.P_256, publicKey.getCurve());
		Assertions.assertEquals("kid-es256", publicKey.getKeyID());
		Assertions.assertFalse(publicKey.isPrivate(), "only the public part is published");
		Assertions.assertInstanceOf(ECPublicKey.class, JWTWrapper.getPublicKeyJava());
	}

	@Test
	void rs256StaysTheDefaultAndIsAccepted() throws Exception {
		Assertions.assertEquals(JWSAlgorithm.RS256, JWTWrapper.DEFAULT_SIGNING_ALGORITHM);
		JWTWrapper.initLocalToken("kid-rs256");
		final String token = userToken();
		Assertions.assertEquals("RS256", algorithmOfToken(token));
		Assertions.assertEquals(342, signatureLength(token));
		Assertions.assertNotNull(JWTWrapper.validateToken(token, ISSUER, APPLICATION));
		final RSAKey publicKey = RSAKey.parse(JWTWrapper.getPublicKeyJson());
		Assertions.assertEquals("kid-rs256", publicKey.getKeyID());
		Assertions.assertFalse(publicKey.isPrivate(), "only the public part is published");
		Assertions.assertInstanceOf(RSAPublicKey.class, JWTWrapper.getPublicKeyJava());
	}

	@Test
	void sizeOfTheTokens() throws Exception {
		JWTWrapper.initLocalToken(null, JWSAlgorithm.RS256);
		final String rs256 = userToken();
		JWTWrapper.initLocalToken(null, JWSAlgorithm.ES256);
		final String es256 = userToken();
		LOGGER.info("Same claims: RS256 token {} characters, ES256 token {} characters ({} less)", rs256.length(),
				es256.length(), rs256.length() - es256.length());
		Assertions.assertEquals(342 - 86, rs256.length() - es256.length(), "only the signature differs");
	}

	@Test
	void unsupportedAlgorithmIsRefusedAndKeepsTheKeys() throws Exception {
		JWTWrapper.initLocalToken("kid-kept", JWSAlgorithm.ES256);
		final String before = JWTWrapper.getPublicKeyJson();
		for (final JWSAlgorithm algorithm : new JWSAlgorithm[] { JWSAlgorithm.HS256, JWSAlgorithm.ES384,
				JWSAlgorithm.RS512, JWSAlgorithm.PS256, JWSAlgorithm.EdDSA, null }) {
			Assertions.assertThrows(IllegalArgumentException.class, () -> JWTWrapper.initLocalToken("x", algorithm),
					String.valueOf(algorithm));
		}
		Assertions.assertEquals(before, JWTWrapper.getPublicKeyJson());
	}

	@Test
	void rs256TokenIsRefusedWhenTheKeyIsEcAndAsksForTheNewKey() throws Exception {
		JWTWrapper.initLocalToken(null, JWSAlgorithm.RS256);
		final String rs256 = userToken();
		JWTWrapper.initLocalToken(null, JWSAlgorithm.ES256);
		final AtomicInteger refreshes = new AtomicInteger();
		JWTWrapper.setRefreshTrigger(refreshes::incrementAndGet);
		Assertions.assertNull(JWTWrapper.validateToken(rs256, ISSUER, APPLICATION));
		// The SSO may have rotated to the other type of key: a refresh is asked.
		Assertions.assertEquals(1, refreshes.get());
	}

	@Test
	void es256TokenIsRefusedWhenTheKeyIsRsa() throws Exception {
		JWTWrapper.initLocalToken(null, JWSAlgorithm.ES256);
		final String es256 = userToken();
		JWTWrapper.initLocalToken(null, JWSAlgorithm.RS256);
		final AtomicInteger refreshes = new AtomicInteger();
		JWTWrapper.setRefreshTrigger(refreshes::incrementAndGet);
		Assertions.assertNull(JWTWrapper.validateToken(es256, ISSUER, APPLICATION));
		Assertions.assertEquals(1, refreshes.get());
	}

	@Test
	void otherRsaAlgorithmsAreRefused() throws Exception {
		final RSAKey rsa = new RSAKeyGenerator(2048).generate();
		JWTWrapper.initValidateToken(rsa.toPublicJWK().toJSONString());
		Assertions.assertNotNull(
				JWTWrapper.validateToken(signed(JWSAlgorithm.RS256, new RSASSASigner(rsa)), ISSUER, APPLICATION));
		for (final JWSAlgorithm algorithm : new JWSAlgorithm[] { JWSAlgorithm.RS384, JWSAlgorithm.RS512,
				JWSAlgorithm.PS256 }) {
			Assertions.assertNull(
					JWTWrapper.validateToken(signed(algorithm, new RSASSASigner(rsa)), ISSUER, APPLICATION),
					algorithm.getName());
		}
	}

	@Test
	void es256TokenOfAnotherKeyIsRefused() throws Exception {
		JWTWrapper.initLocalToken(null, JWSAlgorithm.ES256);
		final ECKey other = new ECKeyGenerator(Curve.P_256).generate();
		final AtomicInteger refreshes = new AtomicInteger();
		JWTWrapper.setRefreshTrigger(refreshes::incrementAndGet);
		Assertions.assertNull(
				JWTWrapper.validateToken(signed(JWSAlgorithm.ES256, new ECDSASigner(other)), ISSUER, APPLICATION));
		Assertions.assertEquals(1, refreshes.get());
	}

	/** {@code alg=none}: header and claims, no signature. */
	private static String unsigned() {
		final String header = base64Url("{\"alg\":\"none\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
		final String payload = base64Url(claims().toString().getBytes(StandardCharsets.UTF_8));
		return header + "." + payload + ".";
	}

	@Test
	void noneAndHmacTokensAreRefusedWhateverTheKey() throws Exception {
		for (final JWSAlgorithm keyAlgorithm : new JWSAlgorithm[] { JWSAlgorithm.RS256, JWSAlgorithm.ES256 }) {
			JWTWrapper.initLocalToken(null, keyAlgorithm);
			final AtomicInteger refreshes = new AtomicInteger();
			JWTWrapper.setRefreshTrigger(refreshes::incrementAndGet);
			Assertions.assertNull(JWTWrapper.validateToken(unsigned(), ISSUER, APPLICATION));
			// HMAC with the public key as the secret: the classic confusion attack.
			final byte[] publicKey = JWTWrapper.getPublicKeyJson().getBytes(StandardCharsets.UTF_8);
			Assertions.assertNull(JWTWrapper.validateToken(signed(JWSAlgorithm.HS256, new MACSigner(publicKey)), ISSUER,
					APPLICATION));
			Assertions.assertNull(JWTWrapper.validateToken(
					signed(JWSAlgorithm.HS512, new MACSigner(new OctetSequenceKeyGenerator(512).generate())), ISSUER,
					APPLICATION));
			// Not a supported algorithm: no refresh is asked.
			Assertions.assertEquals(0, refreshes.get(), keyAlgorithm.getName());
		}
	}

	@Test
	void keysOnOtherCurvesAndSymmetricKeysAreRefused() throws Exception {
		JWTWrapper.initLocalToken(null, JWSAlgorithm.ES256);
		final String before = JWTWrapper.getPublicKeyJson();
		final ECKey p384 = new ECKeyGenerator(Curve.P_384).generate();
		final OctetSequenceKey secret = new OctetSequenceKeyGenerator(256).generate();
		for (final String refused : new String[] { p384.toPublicJWK().toJSONString(), SECP256K1_KEY,
				secret.toJSONString(), new RSAKeyGenerator(1024, true).generate().toPublicJWK().toJSONString(),
				"{\"kty\":\"EC\",\"crv\":\"P-256\",\"alg\":\"ES384\",\"x\":\"" + ECKey.parse(before).getX()
						+ "\",\"y\":\"" + ECKey.parse(before).getY() + "\"}",
				"not a key" }) {
			JWTWrapper.initValidateToken(refused);
			Assertions.assertEquals(before, JWTWrapper.getPublicKeyJson(), refused);
		}
		// A token signed by the P-384 key in ES384 is refused (the key in place is P-256 anyway).
		Assertions.assertNull(
				JWTWrapper.validateToken(signed(JWSAlgorithm.ES384, new ECDSASigner(p384)), ISSUER, APPLICATION));
	}

	@Test
	void anEcPrivateKeyGivenAsPublicKeyOnlyKeepsItsPublicPart() throws Exception {
		final ECKey key = new ECKeyGenerator(Curve.P_256).generate();
		JWTWrapper.initValidateToken(key.toJSONString());
		Assertions.assertEquals(key.toPublicJWK().toJSONString(), JWTWrapper.getPublicKeyJson());
		Assertions.assertNotNull(
				JWTWrapper.validateToken(signed(JWSAlgorithm.ES256, new ECDSASigner(key)), ISSUER, APPLICATION));
	}
}
