package dev.blackmarlin.accounts;

import dev.blackmarlin.core.audit.Audit;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.json.Mask;
import dev.blackmarlin.core.validation.Violations;
import dev.blackmarlin.security.ApiKeys;
import dev.blackmarlin.security.OneTimeCodes;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Setting up and turning off an account's second factors: an authenticator app (TOTP), codes by
 * email, codes by SMS, and recovery codes. Get it from {@link Accounts#mfa()}.
 *
 * <p>Turning a factor off should need a recent second factor: put those routes behind
 * {@code @SecondFactor(within = "PT10M")}, as the generated {@code AccountsController} does.
 */
public final class Mfa {

    private static final SecureRandom RANDOM = new SecureRandom();
    // 32 letters and digits without 0, 1, l and o, which people misread.
    private static final String RECOVERY_ALPHABET = "abcdefghijkmnpqrstuvwxyz23456789";
    private static final int RECOVERY_CODES = 10;
    static final String SIGN_IN = "sign-in";
    private static final String VERIFY_PHONE = "verify-phone";

    /**
     * A new authenticator app secret: show {@code uri} as a QR code, and {@code secret} for typing
     * in. {@code toString} leaves both out.
     */
    public record TotpSetup(String secret, String uri) {

        @Override
        public String toString() {
            return "TotpSetup[...]";
        }
    }

    /**
     * Which factors an account has. The phone is masked in JSON responses, so the screen can say
     * "ending in 23".
     */
    public record Status(boolean totp, boolean emailCodes, boolean sms, @Mask(style = Mask.Style.PHONE) String phone,
                         int recoveryCodesLeft) {
    }

    private final SecondFactorStore store;
    private final OneTimeCodes codes;
    private final CodeSender sender;
    private final AccountStore accounts;
    private final String issuer;
    private final Clock clock;

    Mfa(SecondFactorStore store, OneTimeCodes codes, CodeSender sender, AccountStore accounts, String issuer, Clock clock) {
        this.store = store;
        this.codes = codes;
        this.sender = sender;
        this.accounts = accounts;
        this.issuer = issuer;
        this.clock = clock;
    }

    /** Which factors the account has. */
    public Status status(String accountId) {
        SecondFactors f = factors(accountId);
        return new Status(f.totp(), f.emailCodes(), f.sms(), f.sms() ? f.phone() : null,
            f.any() ? store.recoveryCodesLeft(accountId) : 0);
    }

    /**
     * Starts setting up an authenticator app with a new secret, which signs nothing in until
     * {@link #confirmTotp} sees a right code. 409 when the account already has one.
     */
    public TotpSetup startTotp(String accountId) {
        Account account = account(accountId);
        SecondFactors f = factors(accountId);
        if (f.totp()) {
            throw HttpStatusException.conflict("This account already has an authenticator app. Turn it off first to set up"
                + " another.");
        }
        byte[] secret = Totp.newSecret();
        store.save(f.withTotp(secret, null));
        return new TotpSetup(Totp.base32(secret), Totp.uri(issuer, account.email(), secret));
    }

    /**
     * Turns the authenticator app on once it shows a right code. Returns new recovery codes when
     * this is the account's first factor, to show once; otherwise an empty list, and the
     * account's recovery codes stay.
     */
    public List<String> confirmTotp(String accountId, String code) {
        SecondFactors f = factors(accountId);
        if (f.totpSecret() == null || f.totp()) {
            throw HttpStatusException.conflict(f.totp() ? "The authenticator app is already on."
                : "No authenticator app is being set up for this account. Start setting one up first.");
        }
        long step = Totp.matchingStep(f.totpSecret(), code, clock.instant(), 0);
        if (step < 0) {
            throw new HttpStatusException(400, "That code isn't right. Enter the code the app shows now; if it still fails,"
                + " check that the phone's clock is set automatically.");
        }
        boolean first = !f.any();
        store.save(new SecondFactors(accountId, f.totpSecret(), clock.instant(), step, f.emailCodes(), f.phone(),
            f.phoneVerifiedAt()));
        Audit.success("account.second-factor-added", accountId, Map.of("method", "totp"));
        return first ? newRecoveryCodes(accountId) : List.of();
    }

    /** Turns the authenticator app off. */
    public void disableTotp(String accountId) {
        save(factors(accountId).withTotp(null, null), "totp");
    }

    /**
     * Lets sign-in send codes to the account's email. Returns new recovery codes when this is the
     * account's first factor. 409 when the app has no {@link CodeSender} for email.
     */
    public List<String> enableEmailCodes(String accountId) {
        requireSender(CodeSender.Channel.EMAIL);
        SecondFactors f = factors(accountId);
        boolean first = !f.any();
        store.save(f.withEmailCodes(true));
        Audit.success("account.second-factor-added", accountId, Map.of("method", "email"));
        return first ? newRecoveryCodes(accountId) : List.of();
    }

    public void disableEmailCodes(String accountId) {
        save(factors(accountId).withEmailCodes(false), "email");
    }

    /**
     * Sends a code to {@code phone}, in international format such as {@code +447700900123}, and
     * returns when it expires. {@link #confirmSms} with the code turns SMS codes on.
     */
    public Instant startSms(String accountId, String phone) {
        requireSender(CodeSender.Channel.SMS);
        String normalized = phone == null ? "" : phone.replaceAll("[\\s()-]", "");
        if (!normalized.matches("\\+[1-9]\\d{6,14}")) {
            Violations violations = new Violations();
            violations.add("phone", "must be a phone number in international format, such as +447700900123");
            violations.throwIfAny();
        }
        Account account = account(accountId);
        SecondFactors f = factors(accountId);
        // Not in use until confirmed: a verified phone stays until then.
        if (!f.sms()) {
            store.save(f.withPhone(normalized, null));
        }
        OneTimeCodes.Issued issued = codes.issue(VERIFY_PHONE + ":" + normalized, accountId);
        sender.send(account, CodeSender.Channel.SMS, normalized, issued.code(), codes.ttl());
        return issued.expiresAt();
    }

    /**
     * Turns SMS codes on with the code {@link #startSms} sent. Returns new recovery codes when this
     * is the account's first factor.
     */
    public List<String> confirmSms(String accountId, String phone, String code) {
        String normalized = phone == null ? "" : phone.replaceAll("[\\s()-]", "");
        if (!codes.verify(VERIFY_PHONE + ":" + normalized, accountId, code)) {
            throw new HttpStatusException(400, "That code isn't right, or it expired. Ask for a new one.");
        }
        SecondFactors f = factors(accountId);
        boolean first = !f.any();
        store.save(f.withPhone(normalized, clock.instant()));
        Audit.success("account.second-factor-added", accountId, Map.of("method", "sms"));
        return first ? newRecoveryCodes(accountId) : List.of();
    }

    public void disableSms(String accountId) {
        save(factors(accountId).withPhone(null, null), "sms");
    }

    /** Replaces the account's recovery codes with ten new ones, to show once. 409 without a second factor. */
    public List<String> newRecoveryCodes(String accountId) {
        if (!factors(accountId).any()) {
            throw HttpStatusException.conflict("Recovery codes are for accounts with a second factor. Set one up first.");
        }
        List<String> shown = new ArrayList<>();
        List<String> hashes = new ArrayList<>();
        for (int i = 0; i < RECOVERY_CODES; i++) {
            StringBuilder code = new StringBuilder();
            for (int c = 0; c < 10; c++) {
                code.append(RECOVERY_ALPHABET.charAt(RANDOM.nextInt(RECOVERY_ALPHABET.length())));
            }
            shown.add(code.substring(0, 5) + "-" + code.substring(5));
            hashes.add(ApiKeys.hash(code.toString()));
        }
        store.replaceRecoveryCodes(accountId, hashes);
        Audit.success("account.recovery-codes", accountId, Map.of("count", RECOVERY_CODES));
        return List.copyOf(shown);
    }

    /** The account's factors, when it has at least one in use. */
    Optional<SecondFactors> active(String accountId) {
        return store.find(accountId).filter(SecondFactors::any);
    }

    /** The methods sign-in offers the account. */
    List<String> methods(SecondFactors f) {
        return f.methods(sends(CodeSender.Channel.EMAIL), sends(CodeSender.Channel.SMS));
    }

    /** Sends a sign-in code by {@code method} ({@code email} or {@code sms}) and returns when it expires. */
    Instant send(Account account, String method) {
        return send(account, method, false);
    }

    /**
     * {@link #send(Account, String)}, where {@code emailOnly} means a new device asked for a second
     * factor the account doesn't have, so an emailed code stands in for one.
     */
    Instant send(Account account, String method, boolean emailOnly) {
        SecondFactors f = factorsFor(account.id(), emailOnly, "This account has no second factor to send a code for.");
        CodeSender.Channel channel = switch (method == null ? "" : method) {
            case "email" -> CodeSender.Channel.EMAIL;
            case "sms" -> CodeSender.Channel.SMS;
            default -> throw new HttpStatusException(400, "Codes are sent by email or sms, not " + method + ". The account"
                + " offers " + String.join(", ", methods(f)) + ".");
        };
        if (!methods(f).contains(method)) {
            throw new HttpStatusException(400, "This account doesn't get codes by " + method + ". It offers "
                + String.join(", ", methods(f)) + ".");
        }
        OneTimeCodes.Issued issued = codes.issue(SIGN_IN, account.id());
        sender.send(account, channel, channel == CodeSender.Channel.EMAIL ? account.email() : f.phone(), issued.code(),
            codes.ttl());
        return issued.expiresAt();
    }

    /**
     * Checks a second factor and returns the {@code amr} it signs in with, or empty when the code
     * is wrong or used.
     */
    Optional<List<String>> verify(Account account, String method, String code) {
        return verify(account, method, code, false);
    }

    /** {@link #verify(Account, String, String)}, with an emailed code standing in for a missing factor when {@code emailOnly}. */
    Optional<List<String>> verify(Account account, String method, String code, boolean emailOnly) {
        SecondFactors f = factorsFor(account.id(), emailOnly, "This account has no second factor. Sign in with the password alone.");
        List<String> offered = methods(f);
        if (method == null || !offered.contains(method)) {
            throw new HttpStatusException(400, "method must be one of " + String.join(", ", offered) + " for this account,"
                + " not " + method + ".");
        }
        boolean right = switch (method) {
            case "totp" -> {
                long step = Totp.matchingStep(f.totpSecret(), code, clock.instant(), f.totpLastStep());
                yield step >= 0 && store.useTotpStep(account.id(), step);
            }
            case "recovery" -> {
                String typed = code == null ? "" : code.strip().toLowerCase(Locale.ROOT).replace("-", "").replace(" ", "");
                boolean used = !typed.isEmpty() && store.useRecoveryCode(account.id(), ApiKeys.hash(typed));
                if (used) {
                    Audit.success("account.recovery-code-used", account.id(),
                        Map.of("left", store.recoveryCodesLeft(account.id())));
                }
                yield used;
            }
            default -> codes.verify(SIGN_IN, account.id(), code);
        };
        return right ? Optional.of(List.of("pwd", method.equals("sms") ? "sms" : "otp", "mfa")) : Optional.empty();
    }

    /** Whether sign-in codes can be emailed, so a new device can ask for one from an account without a second factor. */
    boolean sendsEmail() {
        return sends(CodeSender.Channel.EMAIL);
    }

    /** The account's factors, or for {@code emailOnly}, emailed codes alone when it has none. */
    private SecondFactors factorsFor(String accountId, boolean emailOnly, String none) {
        Optional<SecondFactors> active = active(accountId);
        if (active.isPresent()) {
            return active.get();
        }
        if (emailOnly && sendsEmail()) {
            return new SecondFactors(accountId, null, null, 0, true, null, null);
        }
        throw HttpStatusException.conflict(none);
    }

    private boolean sends(CodeSender.Channel channel) {
        return sender != null && codes != null && sender.sends(channel);
    }

    private void requireSender(CodeSender.Channel channel) {
        if (!sends(channel)) {
            String word = channel == CodeSender.Channel.EMAIL ? "email" : "SMS";
            throw HttpStatusException.conflict("Codes by " + word + " aren't available: the app has no CodeSender for "
                + word + ". Build Accounts with .codeSender(...).");
        }
    }

    /** Saves the factors after turning {@code method} off; with none left, recovery codes go too. */
    private void save(SecondFactors updated, String method) {
        if (updated.any()) {
            store.save(updated);
        } else {
            store.delete(updated.accountId());
        }
        Audit.success("account.second-factor-removed", updated.accountId(), Map.of("method", method));
    }

    private SecondFactors factors(String accountId) {
        return store.find(accountId).orElseGet(() -> SecondFactors.none(accountId));
    }

    private Account account(String accountId) {
        return accounts.findById(accountId).orElseThrow(() -> HttpStatusException.notFound("No account " + accountId + "."));
    }
}
