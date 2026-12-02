package com.loofie.core.address.domain;

import com.loofie.core.calendar.domain.StateCodes;
import com.loofie.core.job.domain.JobExceptions.TransitionGuardException;

/**
 * Where the brand posts the product (G-X1), with the name and phone the courier needs (decision 6). Built only
 * through {@link #of}, so every stored address passed the same checks as the brand's billing address.
 *
 * @param phone +91 and 10 digits
 */
public record DeliveryAddress(String recipientName, String phone, String line1, String line2, String city,
                              String stateCode, String pincode) {

    /** What the brand sees outside the shipping window, and what the delivery screen always shows. */
    public record Masked(String city, String stateCode, String pincode) {
    }

    public static DeliveryAddress of(String recipientName, String phone, String line1, String line2, String city,
                                     String state, String pincode) {
        String name = text(recipientName, 2, 100, "Name for the courier");
        String l2 = line2 == null || line2.isBlank() ? null : text(line2, 1, 200, "Address line 2");
        String pin = pincode == null ? "" : pincode.replaceAll("\\s", "");
        if (!pin.matches("[1-9]\\d{5}")) {
            throw new TransitionGuardException("PIN code must be 6 digits");
        }
        String code;
        try {
            code = StateCodes.normalise(state);
        } catch (StateCodes.InvalidStateCodeException e) {
            throw new TransitionGuardException("State must be a valid Indian state or union territory code");
        }
        return new DeliveryAddress(name, phone(phone), text(line1, 3, 200, "Address line 1"), l2,
                text(city, 2, 80, "City"), code, pin);
    }

    public Masked masked() {
        return new Masked(city, stateCode, pincode);
    }

    /** An Indian mobile number as +91 and 10 digits (couriers call or text it). */
    static String phone(String raw) {
        String d = raw == null ? "" : raw.replaceAll("[\\s()-]", "");
        if (d.startsWith("+91")) {
            d = d.substring(3);
        } else if (d.length() == 12 && d.startsWith("91")) {
            d = d.substring(2);
        } else if (d.length() == 11 && d.startsWith("0")) {
            d = d.substring(1);
        }
        if (!d.matches("[6-9]\\d{9}")) {
            throw new TransitionGuardException("Phone for the courier must be an Indian mobile number (10 digits)");
        }
        return "+91" + d;
    }

    private static String text(String s, int min, int max, String field) {
        String t = s == null ? "" : s.strip();
        if (t.length() < min || t.length() > max) {
            throw new TransitionGuardException(field + " must be " + min + "-" + max + " characters");
        }
        return t;
    }
}
