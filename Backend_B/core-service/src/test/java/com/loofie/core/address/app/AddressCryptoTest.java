package com.loofie.core.address.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AddressCryptoTest {

    static final String KEY = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());

    @Test
    void sealsAndOpensAndNeverRepeatsTheSameCiphertext() {
        AddressCrypto c = new AddressCrypto(new AddressProperties(KEY, "k7", false, null, null), new MockEnvironment());
        byte[] plain = "12, 4th Cross, Koramangala".getBytes(StandardCharsets.UTF_8);
        byte[] a = c.seal(plain);
        byte[] b = c.seal(plain);
        assertThat(a).isNotEqualTo(b);
        assertThat(new String(a, StandardCharsets.ISO_8859_1)).doesNotContain("Koramangala");
        assertThat(c.open(a, "k7")).isEqualTo(plain);
        assertThat(c.keyId()).isEqualTo("k7");
    }

    @Test
    void aChangedByteOrAnotherKeyIsRefusedNeverMisRead() {
        AddressCrypto c = new AddressCrypto(new AddressProperties(KEY, "k7", false, null, null), new MockEnvironment());
        byte[] sealed = c.seal("Baner Road".getBytes(StandardCharsets.UTF_8));
        sealed[sealed.length - 1] ^= 1;
        assertThatThrownBy(() -> c.open(sealed, "k7")).isInstanceOf(AddressCrypto.SealedDataException.class);
        byte[] ok = c.seal("Baner Road".getBytes(StandardCharsets.UTF_8));
        assertThatThrownBy(() -> c.open(ok, "k8")).isInstanceOf(AddressCrypto.SealedDataException.class);
        AddressCrypto other = new AddressCrypto(new AddressProperties(
                Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes()), "k7", false, null,
                null), new MockEnvironment());
        assertThatThrownBy(() -> other.open(ok, "k7")).isInstanceOf(AddressCrypto.SealedDataException.class);
    }

    @Test
    void productionNeedsARealKey() {
        assertThatThrownBy(() -> new AddressCrypto(new AddressProperties(null, null, false, null, null),
                new MockEnvironment())).hasMessageContaining("LOOFIE_ADDRESS_KEY");
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new AddressCrypto(new AddressProperties(null, null, true, null, null), prod))
                .hasMessageContaining("never be on under the prod profile");
        assertThatThrownBy(() -> new AddressCrypto(new AddressProperties("c2hvcnQ=", null, false, null, null),
                new MockEnvironment())).hasMessageContaining("32 bytes");
        AddressCrypto dev = new AddressCrypto(new AddressProperties(null, null, true, null, null), new MockEnvironment());
        assertThat(dev.keyId()).isEqualTo("dev");
    }
}
