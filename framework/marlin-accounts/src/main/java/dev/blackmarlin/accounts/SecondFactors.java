package dev.blackmarlin.accounts;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * An account's second factors, as {@link SecondFactorStore} keeps them.
 *
 * @param totpSecret      the authenticator app's secret, or null; set but not yet in use until {@code totpEnabledAt}
 * @param totpEnabledAt   when the app was confirmed, or null
 * @param totpLastStep    the last TOTP step that signed in, so a code works once
 * @param emailCodes      whether sign-in codes may go to the account's email
 * @param phone           the phone for SMS codes, or null; not yet in use until {@code phoneVerifiedAt}
 * @param phoneVerifiedAt when a code sent to the phone was confirmed, or null
 */
public record SecondFactors(String accountId, byte[] totpSecret, Instant totpEnabledAt, long totpLastStep, boolean emailCodes,
                            String phone, Instant phoneVerifiedAt) {

    static SecondFactors none(String accountId) {
        return new SecondFactors(accountId, null, null, 0, false, null, null);
    }

    public boolean totp() {
        return totpSecret != null && totpEnabledAt != null;
    }

    public boolean sms() {
        return phone != null && phoneVerifiedAt != null;
    }

    /** Whether sign-in asks for a second factor. Email codes alone count, as the account turned them on. */
    public boolean any() {
        return totp() || sms() || emailCodes;
    }

    /** The methods sign-in offers, given which senders the app has. */
    List<String> methods(boolean canEmail, boolean canSms) {
        List<String> methods = new ArrayList<>();
        if (totp()) {
            methods.add("totp");
        }
        if (emailCodes && canEmail) {
            methods.add("email");
        }
        if (sms() && canSms) {
            methods.add("sms");
        }
        if (any()) {
            methods.add("recovery");
        }
        return methods;
    }

    SecondFactors withTotp(byte[] secret, Instant enabledAt) {
        return new SecondFactors(accountId, secret, enabledAt, secret == null ? 0 : totpLastStep, emailCodes, phone, phoneVerifiedAt);
    }

    SecondFactors withEmailCodes(boolean on) {
        return new SecondFactors(accountId, totpSecret, totpEnabledAt, totpLastStep, on, phone, phoneVerifiedAt);
    }

    SecondFactors withPhone(String phone, Instant verifiedAt) {
        return new SecondFactors(accountId, totpSecret, totpEnabledAt, totpLastStep, emailCodes, phone, verifiedAt);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof SecondFactors f && accountId.equals(f.accountId) && java.util.Arrays.equals(totpSecret, f.totpSecret)
            && java.util.Objects.equals(totpEnabledAt, f.totpEnabledAt) && totpLastStep == f.totpLastStep
            && emailCodes == f.emailCodes && java.util.Objects.equals(phone, f.phone)
            && java.util.Objects.equals(phoneVerifiedAt, f.phoneVerifiedAt);
    }

    @Override
    public int hashCode() {
        return accountId.hashCode();
    }

    @Override
    public String toString() {
        return "SecondFactors[accountId=" + accountId + ", totp=" + totp() + ", email=" + emailCodes + ", sms=" + sms() + "]";
    }
}
