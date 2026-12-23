package dev.blackmarlin.devices.app;

import dev.blackmarlin.accounts.Account;
import dev.blackmarlin.accounts.CodeSender;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Keeps the sign-in codes the app emails, for the tests to read. */
public final class SentCodes implements CodeSender {

    private final List<String> sent = new CopyOnWriteArrayList<>();

    @Override
    public void send(Account account, Channel channel, String to, String code, Duration validFor) {
        sent.add(code);
    }

    @Override
    public boolean sends(Channel channel) {
        return channel == Channel.EMAIL;
    }

    public String last() {
        return sent.getLast();
    }
}
