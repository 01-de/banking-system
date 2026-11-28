package com.banking.authcommon.security;

import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PemKeyUtilsTest {

    private static String pemFor(PublicKey publicKey) {
        String base64 = Base64.getEncoder().encodeToString(publicKey.getEncoded());
        return "-----BEGIN PUBLIC KEY-----\n" + base64 + "\n-----END PUBLIC KEY-----";
    }

    private static PublicKey generateRsaPublicKey() throws NoSuchAlgorithmException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keyPair = generator.generateKeyPair();
        return keyPair.getPublic();
    }

    @Test
    void parsePublicKey_parsesValidPemIntoMatchingRsaPublicKey() throws Exception {
        PublicKey originalKey = generateRsaPublicKey();
        String pem = pemFor(originalKey);

        PublicKey parsedKey = PemKeyUtils.parsePublicKey(pem);

        assertThat(parsedKey.getAlgorithm()).isEqualTo("RSA");
        assertThat(parsedKey.getEncoded()).isEqualTo(originalKey.getEncoded());
    }

    @Test
    void parsePublicKey_toleratesSurroundingWhitespaceAndNewlines() throws Exception {
        PublicKey originalKey = generateRsaPublicKey();
        String base64 = Base64.getEncoder().encodeToString(originalKey.getEncoded());
        String pemWithExtraWhitespace = "  -----BEGIN PUBLIC KEY-----  \n" + base64 + "\n  -----END PUBLIC KEY-----  \n";

        PublicKey parsedKey = PemKeyUtils.parsePublicKey(pemWithExtraWhitespace);

        assertThat(parsedKey.getEncoded()).isEqualTo(originalKey.getEncoded());
    }

    @Test
    void parsePublicKey_throwsOnMalformedBase64() {
        String invalidPem = "-----BEGIN PUBLIC KEY-----\nnot-valid-base64!!!\n-----END PUBLIC KEY-----";

        assertThatThrownBy(() -> PemKeyUtils.parsePublicKey(invalidPem))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsePublicKey_throwsIllegalStateWhenKeySpecIsNotAValidRsaKey() {
        String garbageButValidBase64Pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString("not-a-real-key".getBytes()) + "\n-----END PUBLIC KEY-----";

        assertThatThrownBy(() -> PemKeyUtils.parsePublicKey(garbageButValidBase64Pem))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Unable to parse RSA public key");
    }
}
