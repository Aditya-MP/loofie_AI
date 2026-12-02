package com.loofie.core.address.app;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Seals delivery addresses (G-X1 decision 5): AES-256-GCM, a fresh 12-byte IV per value, the key id bound in as
 * associated data so a value cannot be moved under another key. Production refuses to start without
 * {@code LOOFIE_ADDRESS_KEY}; local and tests use a public dev key and say so.
 */
@Component
public class AddressCrypto {

    private static final Logger log = LoggerFactory.getLogger(AddressCrypto.class);
    /** Public on purpose: it only ever protects local and test data. */
    private static final String DEV_KEY = "ZGV2LW9ubHktYWRkcmVzcy1rZXktMzItYnl0ZXMhISE=";
    private static final int IV = 12;
    private static final int TAG_BITS = 128;

    public static final class SealedDataException extends RuntimeException {
        SealedDataException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final SecureRandom random = new SecureRandom();
    private final SecretKeySpec key;
    private final String keyId;

    public AddressCrypto(AddressProperties props, Environment env) {
        boolean missing = props.addressKey() == null || props.addressKey().isBlank();
        if (props.devSecrets() && env.acceptsProfiles(Profiles.of("prod"))) {
            throw new IllegalStateException("loofie.privacy.dev-secrets must never be on under the prod profile");
        }
        if (missing && !props.devSecrets()) {
            throw new IllegalStateException("LOOFIE_ADDRESS_KEY must be set (base64 of 32 bytes)");
        }
        if (missing) {
            log.warn("DEV ADDRESS KEY ACTIVE: delivery addresses are sealed with a public dev key. Local/tests only.");
        }
        byte[] k;
        try {
            k = Base64.getDecoder().decode((missing ? DEV_KEY : props.addressKey()).strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("LOOFIE_ADDRESS_KEY is not valid base64");
        }
        if (k.length != 32) {
            throw new IllegalStateException("LOOFIE_ADDRESS_KEY must be exactly 32 bytes (base64)");
        }
        this.key = new SecretKeySpec(k, "AES");
        this.keyId = missing ? "dev" : props.addressKeyId();
    }

    public String keyId() {
        return keyId;
    }

    public byte[] seal(byte[] plain) {
        try {
            byte[] iv = new byte[IV];
            random.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            c.updateAAD(keyId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            byte[] ct = c.doFinal(plain);
            return ByteBuffer.allocate(IV + ct.length).put(iv).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot seal an address", e);
        }
    }

    /** @param sealedKeyId the key id stored with the value; a value from another key is refused, never mis-read */
    public byte[] open(byte[] sealed, String sealedKeyId) {
        if (!keyId.equals(sealedKeyId)) {
            throw new SealedDataException("Address sealed with key '" + sealedKeyId + "', this instance has '" + keyId
                    + "'", null);
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, sealed, 0, IV));
            c.updateAAD(sealedKeyId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return c.doFinal(sealed, IV, sealed.length - IV);
        } catch (GeneralSecurityException e) {
            throw new SealedDataException("A sealed address failed its integrity check", e);
        }
    }
}
