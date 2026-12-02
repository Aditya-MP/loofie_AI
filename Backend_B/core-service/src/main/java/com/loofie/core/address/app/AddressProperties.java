package com.loofie.core.address.app;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code loofie.privacy}: G-X1 settings.
 *
 * @param addressKey     base64 of 32 bytes (AES-256). Production refuses to start without it
 * @param addressKeyId   stored with each sealed address so the key can be rotated
 * @param devSecrets     a public dev key when {@code addressKey} is empty; local and tests only, refused under prod
 * @param keepAfterReceipt the job copy is wiped this long after the product arrives (decision 4: 30 days)
 * @param batchSize      rows per wipe run
 */
@ConfigurationProperties("loofie.privacy")
public record AddressProperties(String addressKey, String addressKeyId, boolean devSecrets, Duration keepAfterReceipt,
                                Integer batchSize) {

    public AddressProperties {
        addressKeyId = addressKeyId == null || addressKeyId.isBlank() ? "k1" : addressKeyId.strip();
        keepAfterReceipt = keepAfterReceipt == null ? Duration.ofDays(30) : keepAfterReceipt;
        batchSize = batchSize == null ? 500 : batchSize;
        if (addressKeyId.length() > 16) {
            throw new IllegalArgumentException("loofie.privacy.address-key-id is at most 16 characters");
        }
        if (batchSize < 1 || batchSize > 5000) {
            throw new IllegalArgumentException("loofie.privacy.batch-size must be 1-5000");
        }
    }
}
