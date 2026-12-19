package dev.blackmarlin.accounts.app;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.CodeSender;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps the codes the app sends, by email and SMS, for the tests to read. */
public final class SentCodes implements CodeSender {

    public record Sent(Channel channel, String to, String code) {
    }

    private final List<Sent> sent = new CopyOnWriteArrayList<>();

    @Override
    public void send(Account account, Channel channel, String to, String code, Duration validFor) {
        sent.add(new Sent(channel, to, code));
    }

    public Sent last() {
        return sent.getLast();
    }
}
