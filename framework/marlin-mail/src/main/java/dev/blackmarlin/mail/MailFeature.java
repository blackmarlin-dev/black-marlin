package dev.blackmarlin.mail;

import dev.blackmarlin.core.MarlinApp;
import dev.blackmarlin.core.http.Context;
import dev.blackmarlin.core.http.HttpMethod;
import dev.blackmarlin.core.http.HttpStatusException;
import dev.blackmarlin.core.spi.Feature;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Logs where the app's emails go, and in dev mode serves the Dev UI's Mail section: the emails
 * {@link MemoryTransport} kept, each one's HTML in a sandboxed preview, its text, headers and
 * attachments.
 */
public final class MailFeature implements Feature {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.mail");
    /** The Dev UI sends this header with its buttons, so another site's page can't press them. */
    static final String DEV_HEADER = "X-Marlin-Dev";
    /** The previewed email runs no scripts, submits no forms and can only be framed by the Dev UI. */
    static final String PREVIEW_POLICY = "sandbox; default-src 'none'; img-src 'self' data: https: http:; style-src 'unsafe-inline'"
        + " https:; font-src https: data:; frame-ancestors 'self'";
    static final String FILE_POLICY = "sandbox; default-src 'none'; img-src 'self' data:; style-src 'unsafe-inline'";
    private static final Pattern CID = Pattern.compile("(?i)(\\b(?:src|background)\\s*=\\s*[\"']?)cid:([^\"'\\s>]+)");

    @Override
    public String name() {
        return "mail";
    }

    @Override
    public void install(MarlinApp app) {
        Optional<Mailer> found = app.container().find(Mailer.class);
        if (found.isEmpty()) {
            return;
        }
        Mailer mailer = found.get();
        String queue = mailer.queueName().map(q -> "; mailer.queue(...) sends from queue " + q).orElse("");
        String redirect = mailer.redirectTo().isEmpty() ? ""
            : "; every email goes to " + String.join(", ", mailer.redirectTo().stream().map(Address::email).toList())
              + " instead (marlin.mail.redirect-to)";
        LOG.log(System.Logger.Level.INFO, "Emails go to " + mailer.transport().describe() + queue + redirect);
        if (!mailer.redirectTo().isEmpty() && app.config().hasProfile("prod")) {
            LOG.log(System.Logger.Level.WARNING, "marlin.mail.redirect-to is set in the prod profile: no email reaches its"
                + " recipients. Remove it in production.");
        }

        if (!app.config().getBoolean("marlin.dev.enabled", app.config().hasProfile("dev"))) {
            return;
        }
        app.internalRoute(HttpMethod.GET, "/_marlin/api/mail", ctx -> {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("transport", mailer.transport().describe());
            body.put("kept", mailer.transport() instanceof MemoryTransport);
            body.put("from", mailer.from().map(MailFeature::display).orElse(null));
            body.put("queue", mailer.queueName().orElse(null));
            body.put("redirectTo", addresses(mailer.redirectTo()));
            List<Map<String, Object>> messages = new ArrayList<>();
            if (mailer.transport() instanceof MemoryTransport memory) {
                for (MailMessage m : memory.messages().reversed()) {
                    messages.add(summary(m));
                }
            }
            body.put("messages", messages);
            ctx.json(body);
        }, "marlin-mail#list");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/mail/message", ctx -> {
            MailMessage m = message(ctx, mailer);
            Map<String, Object> body = summary(m);
            body.put("replyTo", addresses(m.replyTo()));
            body.put("text", m.text());
            body.put("hasHtml", m.html() != null);
            body.put("headers", m.headers());
            body.put("links", m.links());
            ctx.json(body);
        }, "marlin-mail#message");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/mail/html", ctx -> {
            MailMessage m = message(ctx, mailer);
            if (m.html() == null) {
                throw HttpStatusException.notFound("Email " + m.id() + " has no HTML body.");
            }
            String base = "/_marlin/api/mail/file?id=" + URLEncoder.encode(m.id(), StandardCharsets.UTF_8) + "&cid=";
            Matcher cid = CID.matcher(m.html());
            String html = cid.replaceAll(r -> Matcher.quoteReplacement(r.group(1) + base
                + URLEncoder.encode(r.group(2), StandardCharsets.UTF_8)));
            ctx.header("Content-Security-Policy", PREVIEW_POLICY);
            ctx.header("X-Frame-Options", "SAMEORIGIN");
            ctx.header("X-Content-Type-Options", "nosniff");
            ctx.html(html);
        }, "marlin-mail#html");
        app.internalRoute(HttpMethod.GET, "/_marlin/api/mail/file", ctx -> {
            MailMessage m = message(ctx, mailer);
            Attachment file = ctx.query("cid")
                .flatMap(cid -> m.attachments().stream().filter(a -> cid.equals(a.contentId())).findFirst())
                .or(() -> ctx.query("index").flatMap(i -> {
                    try {
                        int n = Integer.parseInt(i);
                        return n >= 0 && n < m.attachments().size() ? Optional.of(m.attachments().get(n)) : Optional.empty();
                    } catch (NumberFormatException e) {
                        return Optional.empty();
                    }
                }))
                .orElseThrow(() -> HttpStatusException.notFound("Email " + m.id() + " has no such file. Name it with ?index=n or ?cid=..."));
            boolean shown = file.inline() && file.contentType().startsWith("image/");
            ctx.header("Content-Security-Policy", FILE_POLICY);
            ctx.header("X-Content-Type-Options", "nosniff");
            ctx.header("Content-Disposition", (shown ? "inline" : "attachment") + "; filename=\"" + ascii(file.filename())
                + "\"; filename*=UTF-8''" + URLEncoder.encode(file.filename(), StandardCharsets.UTF_8).replace("+", "%20"));
            ctx.bytes(file.content(), file.contentType());
        }, "marlin-mail#file");
        app.internalRoute(HttpMethod.POST, "/_marlin/api/mail/clear", ctx -> {
            if (ctx.header(DEV_HEADER).isEmpty()) {
                throw new HttpStatusException(403, "Send the " + DEV_HEADER + " header to clear emails; the Dev UI does.");
            }
            mailer.memory().clear();
            ctx.noContent();
        }, "marlin-mail#clear");
    }

    private static MailMessage message(Context ctx, Mailer mailer) {
        String id = ctx.query("id").orElseThrow(() -> HttpStatusException.badRequest("Name the email: ?id=..."));
        if (!(mailer.transport() instanceof MemoryTransport memory)) {
            throw HttpStatusException.notFound("Emails go to " + mailer.transport().describe() + ", so none are kept here.");
        }
        return memory.find(id).orElseThrow(() -> HttpStatusException.notFound("No kept email has id " + id + "; only the last"
            + " marlin.mail.memory.keep are kept."));
    }

    private static Map<String, Object> summary(MailMessage m) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", m.id());
        out.put("from", display(m.from()));
        out.put("to", addresses(m.to()));
        out.put("cc", addresses(m.cc()));
        out.put("bcc", addresses(m.bcc()));
        out.put("subject", m.subject());
        out.put("createdAt", m.createdAt().toString());
        out.put("size", m.size());
        out.put("hasHtml", m.html() != null);
        List<Map<String, Object>> files = new ArrayList<>();
        for (int i = 0; i < m.attachments().size(); i++) {
            Attachment a = m.attachments().get(i);
            Map<String, Object> file = new LinkedHashMap<>();
            file.put("index", i);
            file.put("filename", a.filename());
            file.put("contentType", a.contentType());
            file.put("size", a.size());
            file.put("inline", a.inline());
            files.add(file);
        }
        out.put("attachments", files);
        return out;
    }

    private static List<String> addresses(List<Address> list) {
        return list.stream().map(MailFeature::display).toList();
    }

    /** An address as people read it: {@code Ada Lovelace <ada@example.com>}, without the header's quotes. */
    private static String display(Address a) {
        return a.name() == null ? a.email() : a.name() + " <" + a.email() + ">";
    }

    private static String ascii(String name) {
        return name.replaceAll("[^\\x20-\\x7e]", "_").replace("\"", "_").replace("\\", "_");
    }
}
