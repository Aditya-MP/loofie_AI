package com.loofie.core.address.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;

class DeliveryAddressTest {

    @Test
    void aGoodAddressIsTidiedAndMasksToCityStateAndPin() {
        DeliveryAddress a = DeliveryAddress.of(" Asha Rao ", "098765 43210", " 12, 4th Cross ", "  ", " Bengaluru ", "ka",
                "560 034");
        assertThat(a.recipientName()).isEqualTo("Asha Rao");
        assertThat(a.phone()).isEqualTo("+919876543210");
        assertThat(a.line2()).isNull();
        assertThat(a.stateCode()).isEqualTo("KA");
        assertThat(a.pincode()).isEqualTo("560034");
        assertThat(a.masked()).isEqualTo(new DeliveryAddress.Masked("Bengaluru", "KA", "560034"));
    }

    @Test
    void phonesAreIndianMobilesInAnyCommonForm() {
        assertThat(DeliveryAddress.phone("+91 98765-43210")).isEqualTo("+919876543210");
        assertThat(DeliveryAddress.phone("919876543210")).isEqualTo("+919876543210");
        assertThat(DeliveryAddress.phone("(987) 654 3210")).isEqualTo("+919876543210");
        assertThatThrownBy(() -> DeliveryAddress.phone("5876543210")).as("not a mobile").isInstanceOf(
                TransitionGuardException.class);
        assertThatThrownBy(() -> DeliveryAddress.phone("98765")).isInstanceOf(TransitionGuardException.class);
        assertThatThrownBy(() -> DeliveryAddress.phone(null)).isInstanceOf(TransitionGuardException.class);
    }

    @Test
    void everyFieldIsChecked() {
        assertThatThrownBy(() -> DeliveryAddress.of("A", "9876543210", "12 Road", null, "Pune", "MH", "411001"))
                .hasMessageContaining("Name");
        assertThatThrownBy(() -> DeliveryAddress.of("Asha", "9876543210", "12", null, "Pune", "MH", "411001"))
                .hasMessageContaining("line 1");
        assertThatThrownBy(() -> DeliveryAddress.of("Asha", "9876543210", "12 Road", null, "P", "MH", "411001"))
                .hasMessageContaining("City");
        assertThatThrownBy(() -> DeliveryAddress.of("Asha", "9876543210", "12 Road", null, "Pune", "XX", "411001"))
                .hasMessageContaining("State");
        assertThatThrownBy(() -> DeliveryAddress.of("Asha", "9876543210", "12 Road", null, "Pune", "MH", "011001"))
                .hasMessageContaining("PIN");
        assertThatThrownBy(() -> DeliveryAddress.of("Asha", "9876543210", "x".repeat(201), null, "Pune", "MH",
                "411001")).hasMessageContaining("line 1");
    }
}
