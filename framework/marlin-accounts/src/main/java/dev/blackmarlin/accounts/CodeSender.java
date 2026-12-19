package dev.blackmarlin.accounts;

import java.time.Duration;

/**
 * Sends sign-in codes by email or SMS. The app implements it with its own mailer and SMS
 * provider; a channel it doesn't send on isn't offered at sign-in.
 *
 * <pre>{@code
 * @Provides
 * static CodeSender codes(Mailer mailer) {
 *     return CodeSender.email((account, code, validFor) -> mailer.send(Email.to(account.email())
 *         .subject("Your sign-in code").text("Your code is " + code + ". It works for " + validFor.toMinutes() + " minutes.")));
 * }
 * }</pre>
 */
public interface CodeSender {

    /** Where a code goes. */
    enum Channel {
        /** The account's email. */
        EMAIL,
        /** The account's verified phone, or the phone being verified. */
        SMS
    }

    /** Sends one code. {@code to} is the email address or phone number. */
    void send(Account account, Channel channel, String to, String code, Duration validFor);

    /** Whether this sender sends on {@code channel}. */
    default boolean sends(Channel channel) {
        return true;
    }

    /** Sends by email only. */
    interface ByEmail {
        void send(Account account, String code, Duration validFor);
    }

    /** Sends by SMS only. */
    interface BySms {
        void send(Account account, String phone, String code, Duration validFor);
    }

    /** A sender for email only. */
    static CodeSender email(ByEmail email) {
        return of(email, null);
    }

    /** A sender for SMS only. */
    static CodeSender sms(BySms sms) {
        return of(null, sms);
    }

    /** A sender for both; either may be null. */
    static CodeSender of(ByEmail email, BySms sms) {
        return new CodeSender() {
            @Override
            public void send(Account account, Channel channel, String to, String code, Duration validFor) {
                switch (channel) {
                    case EMAIL -> email.send(account, code, validFor);
                    case SMS -> sms.send(account, to, code, validFor);
                }
            }

            @Override
            public boolean sends(Channel channel) {
                return channel == Channel.EMAIL ? email != null : sms != null;
            }
        };
    }
}
