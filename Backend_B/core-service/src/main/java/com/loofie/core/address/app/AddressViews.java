package com.loofie.core.address.app;

import java.time.Instant;
import java.util.UUID;

import com.loofie.core.address.domain.DeliveryAddress;

/** G-X1 responses. A full address appears only to its creator, in an audited brand reveal, or in an audited ops view. */
public final class AddressViews {

    private AddressViews() {
    }

    /** What the creator types (and the brand / ops read back). */
    public record AddressForm(String recipientName, String phone, String line1, String line2, String city, String state,
                              String pincode) {
        DeliveryAddress valid() {
            return DeliveryAddress.of(recipientName, phone, line1, line2, city, state, pincode);
        }

        static AddressForm of(DeliveryAddress a) {
            return new AddressForm(a.recipientName(), a.phone(), a.line1(), a.line2(), a.city(), a.stateCode(),
                    a.pincode());
        }
    }

    /**
     * The creator's job screen: the consent line to show (naming the brand), her current address for this job, and her
     * saved address to pre-fill.
     *
     * @param canChange the brand has nothing shipped yet (or a reship is pending): she may give or correct it
     */
    public record CreatorJobAddress(UUID jobId, String brandName, String consentText, String consentVersion,
                                    boolean confirmed, AddressForm address, Instant consentedAt, boolean canChange,
                                    AddressForm saved) {
    }

    /** The brand's audited reveal, while it has something to ship. */
    public record BrandAddress(UUID jobId, AddressForm address, Instant confirmedAt) {
    }

    /** Ops, audited with a reason. */
    public record OpsAddress(UUID jobId, UUID creatorId, AddressForm address, Instant consentedAt, Instant wipeAfter) {
    }
}
