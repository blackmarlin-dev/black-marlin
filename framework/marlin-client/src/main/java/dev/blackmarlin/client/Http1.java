package dev.blackmarlin.client;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Black Marlin's HTTP/1.1 client underneath {@link Http} (for {@code http://} calls) and
 * marlin-gateway: blocking, on the caller's virtual thread, with a pool of connections per
 * instance. It isn't an API for apps, and it may change: call services with {@link Http} or an
 * {@link HttpClient} interface.
 *
 * <p>The JDK's {@code java.net.http.HttpClient} hands each request to its selector thread and
 * back; on virtual threads, those hand-offs cost more CPU than the call itself (ADR 0066).
 *
 * <p>The request target goes out exactly as given, so a query keeps its order and its
 * encoding. Responses are read strictly (RFC 9112): a response whose framing is ambiguous, such as
 * one with both {@code Content-Length} and {@code Transfer-Encoding}, is refused rather than
 * guessed at, since a gateway that guesses differently from the service can be made to mix up
 * two responses.
 */
public final class Http1 {

    /** The connection couldn't be made: nothing listening, a host that doesn't resolve, or no answer in time. */
    public static final class ConnectFailed extends IOException {
        ConnectFailed(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The upstream's answer isn't valid HTTP/1.1, or is too large to read. */
    public static final class InvalidResponse extends IOException {
        InvalidResponse(String message) {
            super(message);
        }
    }

    /**
     * A request: the method, the instance ({@code http://host:port} or {@code https://...}), the
     * target (path and query, as sent), headers, and an optional body of {@code length} bytes, or
     * -1 to send it chunked. {@code timeout} bounds each wait for the answer's bytes;
     * {@code deadline}, a {@link System#nanoTime()} or 0 for none, bounds the whole call.
     */
    public record Request(String method, URI instance, String target, Map<String, List<String>> headers, InputStream body,
                          long length, Duration timeout, long deadline) {

        /** A request with no deadline for the whole call. */
        public Request(String method, URI instance, String target, Map<String, List<String>> headers, InputStream body,
                       long length, Duration timeout) {
            this(method, instance, target, headers, body, length, timeout, 0);
        }
    }

    /** One header as the upstream sent it. */
    public record Header(String name, String value) {
    }

    static final int MAX_LINE = 8 * 1024;
    static final int MAX_HEADERS = 64 * 1024;
    private static final byte[] CRLF = {'\r', '\n'};
    private static final int BUFFER = 16 * 1024;

    private final Duration connectTimeout;
    private final Duration idleTimeout;
    private final int maxIdle;
    private final Map<String, Pool> pools = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public Http1(Duration connectTimeout, Duration idleTimeout, int maxIdle) {
        this.connectTimeout = connectTimeout;
        this.idleTimeout = idleTimeout;
        this.maxIdle = maxIdle;
    }

    /** Closes the idle connections. Calls in flight finish, and their connections close after them. */
    public void close() {
        closed = true;
        for (Pool pool : pools.values()) {
            for (Connection c; (c = pool.take(Duration.ofDays(365))) != null; ) {
                c.close();
            }
        }
    }

    /**
     * Sends the request and reads the response's head. The caller reads the body and closes the
     * response; a body read to its end gives the connection back to the pool.
     */
    public Response send(Request request) throws IOException {
        byte[] head = head(request);
        Pool pool = pools.computeIfAbsent(key(request.instance()), k -> new Pool());
        Connection reused = pool.take(idleTimeout);
        // A request that isn't sent twice goes only on a connection the other side hasn't closed.
        while (reused != null && !safeToRepeat(request) && !reused.open()) {
            reused.close();
            reused = pool.take(idleTimeout);
        }
        if (reused != null) {
            try {
                return exchange(pool, reused, head, request);
            } catch (Retry retry) {
                // The service closed an idle connection as we reused it, and the request is safe to send again.
                reused.close();
            }
        }
        Connection fresh = connect(request.instance());
        try {
            return exchange(pool, fresh, head, request);
        } catch (Retry retry) {
            fresh.close();
            throw (IOException) retry.getCause();
        }
    }

    /**
     * Thrown when a reused connection failed before any answer came, for a request that is safe to
     * send again: one without a body, whose method is GET, HEAD or OPTIONS or that has an
     * {@code Idempotency-Key} (ADR 0066, GW3). Another request could have reached the service
     * before the connection failed, so it isn't sent twice.
     */
    private static final class Retry extends Exception {
        Retry(IOException cause) {
            super(cause);
        }
    }

    private Response exchange(Pool pool, Connection connection, byte[] head, Request request) throws IOException, Retry {
        boolean answered = false;
        try {
            connection.socket.setSoTimeout(timeoutMillis(request.timeout()));
            connection.in.limits(timeoutMillis(request.timeout()), request.deadline());
            OutputStream out = connection.out;
            out.write(head);
            if (request.body() != null) {
                if (request.length() >= 0) {
                    copy(request.body(), out, request.length());
                } else {
                    chunked(request.body(), out);
                }
            }
            out.flush();
            Response response = read(connection.in, request.method(), () -> {
                if (closed) {
                    connection.close();
                } else {
                    pool.give(connection, maxIdle, idleTimeout);
                }
            }, connection::close);
            answered = true;
            return response;
        } catch (IOException e) {
            if (connection.reused && !answered && safeToRepeat(request)
                && !(e instanceof SocketTimeoutException || e instanceof InvalidResponse)) {
                throw new Retry(e);
            }
            connection.close();
            throw e;
        } catch (RuntimeException | Error e) {
            connection.close();
            throw e;
        }
    }

    private static boolean safeToRepeat(Request request) {
        if (request.body() != null) {
            return false;
        }
        String method = request.method();
        return method.equals("GET") || method.equals("HEAD") || method.equals("OPTIONS")
            || request.headers().containsKey("idempotency-key");
    }

    private static int timeoutMillis(Duration timeout) {
        long millis = timeout.toMillis();
        return millis <= 0 ? 0 : (int) Math.min(millis, Integer.MAX_VALUE);
    }

    private Connection connect(URI instance) throws IOException {
        String scheme = instance.getScheme() == null ? "http" : instance.getScheme().toLowerCase(Locale.ROOT);
        boolean tls = scheme.equals("https");
        int port = instance.getPort() != -1 ? instance.getPort() : tls ? 443 : 80;
        String host = instance.getHost();
        // Through a channel, so that an idle connection can be checked without blocking (Connection.open).
        Socket socket = SocketChannel.open().socket();
        try {
            socket.setTcpNoDelay(true);
            socket.connect(new InetSocketAddress(host, port), timeoutMillis(connectTimeout));
        } catch (SocketTimeoutException e) {
            socket.close();
            throw new ConnectFailed("the connection wasn't accepted within marlin.gateway.connect-timeout", e);
        } catch (ConnectException | UnknownHostException e) {
            socket.close();
            throw new ConnectFailed(e instanceof UnknownHostException ? "the host " + host + " doesn't resolve"
                : "nothing accepted the connection", e);
        } catch (IOException e) {
            socket.close();
            throw new ConnectFailed("the connection failed: " + e.getMessage(), e);
        }
        if (tls) {
            SSLSocket secure = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                .createSocket(socket, host, port, true);
            SSLParameters parameters = secure.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            secure.setSSLParameters(parameters);
            try {
                secure.setSoTimeout(timeoutMillis(connectTimeout));
                secure.startHandshake();
            } catch (IOException e) {
                secure.close();
                throw new ConnectFailed("the TLS handshake failed: " + e.getMessage(), e);
            }
            socket = secure;
        }
        return new Connection(socket, false);
    }

    private static String key(URI instance) {
        return (instance.getScheme() == null ? "http" : instance.getScheme().toLowerCase(Locale.ROOT)) + "://"
            + authority(instance);
    }

    /** Host and port, without any user info: what the Host header carries. */
    private static String authority(URI instance) {
        return instance.getPort() == -1 ? instance.getHost() : instance.getHost() + ":" + instance.getPort();
    }

    // ---- the request

    /** The request line and headers, checked: nothing a filter set can split the request. */
    static byte[] head(Request request) {
        StringBuilder head = new StringBuilder(256);
        if (!isToken(request.method())) {
            throw new IllegalArgumentException("The method " + request.method() + " isn't a valid HTTP method.");
        }
        String target = request.target();
        for (int i = 0; i < target.length(); i++) {
            char c = target.charAt(i);
            if (c <= ' ' || c >= 0x7f) {
                throw new IllegalArgumentException("The path " + printable(target) + " has a character a request line can't"
                    + " carry (" + (int) c + "). Percent-encode it, as Http's {placeholders} and .query(...) do.");
            }
        }
        head.append(request.method()).append(' ').append(target.isEmpty() ? "/" : target).append(" HTTP/1.1\r\n");
        head.append("Host: ").append(authority(request.instance())).append("\r\n");
        for (Map.Entry<String, List<String>> header : request.headers().entrySet()) {
            String name = header.getKey();
            if (!isToken(name)) {
                throw new IllegalArgumentException("The header name \"" + printable(name) + "\" isn't valid. Use letters,"
                    + " digits and - in header names.");
            }
            for (String value : header.getValue()) {
                for (int i = 0; i < value.length(); i++) {
                    char c = value.charAt(i);
                    if (c == '\r' || c == '\n' || c == 0 || c > 0xff) {
                        throw new IllegalArgumentException("The header " + name + " has a line break or a character outside"
                            + " Latin-1 in its value. Remove it, or percent-encode the value.");
                    }
                }
                head.append(name).append(": ").append(value).append("\r\n");
            }
        }
        if (request.body() != null) {
            head.append(request.length() >= 0 ? "Content-Length: " + request.length() : "Transfer-Encoding: chunked")
                .append("\r\n");
        }
        head.append("\r\n");
        return head.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static void copy(InputStream in, OutputStream out, long length) throws IOException {
        byte[] buffer = new byte[(int) Math.min(BUFFER, Math.max(length, 1))];
        long left = length;
        while (left > 0) {
            int read = in.read(buffer, 0, (int) Math.min(buffer.length, left));
            if (read < 0) {
                throw new EOFException("the caller's body ended " + left + " bytes before its Content-Length");
            }
            out.write(buffer, 0, read);
            left -= read;
        }
    }

    private static void chunked(InputStream in, OutputStream out) throws IOException {
        byte[] buffer = new byte[BUFFER];
        int read;
        while ((read = in.read(buffer)) >= 0) {
            if (read == 0) {
                continue;
            }
            out.write(Integer.toHexString(read).getBytes(StandardCharsets.ISO_8859_1));
            out.write(CRLF);
            out.write(buffer, 0, read);
            out.write(CRLF);
        }
        out.write(new byte[] {'0', '\r', '\n', '\r', '\n'});
    }

    // ---- the response

    /** The status line and headers of a final response. */
    record Head(int status, boolean http10, List<Header> headers) {
    }

    /**
     * Reads a response head, skipping interim (1xx) responses. {@code onInterim} exists for tests.
     */
    static Head readHead(InputStream in, Runnable onInterim, String method) throws IOException {
        int total = 0;
        while (true) {
            String status = line(in, true);
            if (status == null) {
                throw new EOFException("the connection closed before an answer came");
            }
            total += status.length();
            if (status.length() < 12 || !status.startsWith("HTTP/1.") || status.charAt(8) != ' '
                || (status.length() > 12 && status.charAt(12) != ' ')) {
                throw new InvalidResponse("its status line isn't HTTP/1.x: " + printable(status));
            }
            char minor = status.charAt(7);
            if (minor != '0' && minor != '1') {
                throw new InvalidResponse("its status line isn't HTTP/1.0 or HTTP/1.1: " + printable(status));
            }
            int code = 0;
            for (int i = 9; i < 12; i++) {
                char c = status.charAt(i);
                if (c < '0' || c > '9') {
                    throw new InvalidResponse("its status code isn't three digits: " + printable(status));
                }
                code = code * 10 + (c - '0');
            }
            if (code < 100) {
                throw new InvalidResponse("its status code " + code + " is below 100");
            }
            List<Header> headers = new ArrayList<>();
            while (true) {
                String line = line(in, false);
                if (line == null) {
                    throw new EOFException("the connection closed in the middle of the response's headers");
                }
                if (line.isEmpty()) {
                    break;
                }
                total += line.length() + 2;
                if (total > MAX_HEADERS) {
                    throw new InvalidResponse("its headers are larger than " + MAX_HEADERS / 1024 + " KB");
                }
                char first = line.charAt(0);
                if (first == ' ' || first == '\t') {
                    throw new InvalidResponse("it folds a header over two lines, which HTTP/1.1 no longer allows");
                }
                int colon = line.indexOf(':');
                if (colon <= 0 || !isToken(line.substring(0, colon))) {
                    throw new InvalidResponse("it has a header line that isn't \"name: value\": " + printable(line));
                }
                headers.add(new Header(line.substring(0, colon), line.substring(colon + 1).strip()));
            }
            if (code == 101) {
                throw new InvalidResponse("it switched protocols (101), which the gateway doesn't proxy yet");
            }
            if (code < 200) {
                onInterim.run();
                continue;   // 100 Continue, 103 Early Hints: the final answer follows
            }
            return new Head(code, minor == '0', List.copyOf(headers));
        }
    }

    /**
     * A line ending in CRLF, without it, or null at the end of the stream before any byte. A line
     * found whole in the buffer becomes a string at once, rather than a character at a time.
     */
    private static String line(InputStream in, boolean first) throws IOException {
        if (in instanceof Buffered buffered) {
            return buffered.line();
        }
        StringBuilder line = new StringBuilder(64);
        while (true) {
            int b = in.read();
            if (b < 0) {
                if (line.isEmpty()) {
                    return null;
                }
                throw new EOFException("the connection closed in the middle of a line");
            }
            if (b == '\r') {
                if (in.read() != '\n') {
                    throw new InvalidResponse("it has a carriage return that doesn't end a line");
                }
                return line.toString();
            }
            checkHeadByte(b);
            if (line.length() >= MAX_LINE) {
                throw new InvalidResponse("it has a line longer than " + MAX_LINE / 1024 + " KB");
            }
            line.append((char) b);
        }
    }

    private static void checkHeadByte(int b) throws InvalidResponse {
        if (b == '\n') {
            throw new InvalidResponse("it ends a line with a bare line feed instead of CRLF");
        }
        if ((b < 0x20 && b != '\t') || b == 0x7f) {
            throw new InvalidResponse("it has a control character (" + b + ") in its head");
        }
    }

    /**
     * A buffered stream that a single virtual thread reads, without the lock
     * {@link java.io.BufferedInputStream} takes on every call, and that finds lines in its buffer.
     */
    static final class Buffered extends InputStream {
        private final Socket socket;
        private final InputStream in;
        private final byte[] buffer;
        private int position;
        private int limit;
        private long deadline;
        private int readMillis;

        /** {@code socket} is the one {@code in} reads, for the deadline; null for none. */
        Buffered(Socket socket, InputStream in, int size) {
            this.socket = socket;
            this.in = in;
            this.buffer = new byte[size];
        }

        /**
         * How long one read may wait (0 for ever), and a {@link System#nanoTime()} that every read
         * must finish by, or 0.
         */
        void limits(int readMillis, long deadline) {
            this.readMillis = readMillis;
            this.deadline = deadline;
        }

        void unbounded() throws IOException {
            limits(0, 0);
            if (socket != null) {
                socket.setSoTimeout(0);
            }
        }

        private boolean fill() throws IOException {
            if (position < limit) {
                return true;
            }
            int n = read0(buffer, 0, buffer.length);
            if (n <= 0) {
                return false;
            }
            position = 0;
            limit = n;
            return true;
        }

        @Override
        public int read() throws IOException {
            return fill() ? buffer[position++] & 0xff : -1;
        }

        int buffered() {
            return limit - position;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (position < limit) {
                int n = Math.min(len, limit - position);
                System.arraycopy(buffer, position, b, off, n);
                position += n;
                return n;
            }
            if (len >= buffer.length) {
                return read0(b, off, len);   // a large read skips the buffer
            }
            return fill() ? read(b, off, len) : -1;
        }

        /** Reads from the socket, waiting no longer than the deadline allows. */
        private int read0(byte[] b, int off, int len) throws IOException {
            if (deadline != 0 && socket != null) {
                long left = deadline - System.nanoTime();
                if (left <= 0) {
                    throw new SocketTimeoutException("the call took longer than its timeout");
                }
                long millis = Math.max(1, left / 1_000_000);
                socket.setSoTimeout((int) (readMillis == 0 ? Math.min(millis, Integer.MAX_VALUE) : Math.min(millis, readMillis)));
            }
            return in.read(b, off, len);
        }

        String line() throws IOException {
            StringBuilder partial = null;
            while (true) {
                if (!fill()) {
                    if (partial == null || partial.isEmpty()) {
                        return null;
                    }
                    throw new EOFException("the connection closed in the middle of a line");
                }
                int start = position;
                for (int i = start; i < limit; i++) {
                    int b = buffer[i] & 0xff;
                    if (b == '\r') {
                        String piece = new String(buffer, start, i - start, StandardCharsets.ISO_8859_1);
                        position = i + 1;
                        if (read() != '\n') {
                            throw new InvalidResponse("it has a carriage return that doesn't end a line");
                        }
                        return partial == null ? piece : partial.append(piece).toString();
                    }
                    checkHeadByte(b);
                    if ((partial == null ? 0 : partial.length()) + i - start >= MAX_LINE) {
                        throw new InvalidResponse("it has a line longer than " + MAX_LINE / 1024 + " KB");
                    }
                }
                // The line goes on past the buffer: keep what's here and read on.
                if (partial == null) {
                    partial = new StringBuilder(128);
                }
                partial.append(new String(buffer, start, limit - start, StandardCharsets.ISO_8859_1));
                position = limit;
            }
        }
    }

    /**
     * Reads an answer from {@code in}: its head now, its body as the caller reads it. {@code reuse}
     * runs when the body has been read to its end and the connection may carry another request;
     * {@code discard} runs when it may not.
     */
    static Response read(InputStream in, String method, Runnable reuse, Runnable discard) throws IOException {
        Head head = readHead(in, () -> {}, method);
        long length = -1;
        boolean chunked = false;
        boolean close = head.http10();
        boolean transferEncoding = false;
        for (Header header : head.headers()) {
            String name = header.name();
            if (name.equalsIgnoreCase("content-length")) {
                long value = contentLength(header.value());
                if (length != -1 && length != value) {
                    throw new InvalidResponse("it has two different Content-Length headers");
                }
                length = value;
            } else if (name.equalsIgnoreCase("transfer-encoding")) {
                transferEncoding = true;
                // The last coding of the last header says whether it's chunked; empty list items don't count.
                String last = null;
                for (String coding : header.value().split(",")) {
                    if (!coding.isBlank()) {
                        last = coding.strip();
                    }
                }
                if (last == null) {
                    throw new InvalidResponse("its Transfer-Encoding header names no coding");
                }
                chunked = last.equalsIgnoreCase("chunked");
            } else if (name.equalsIgnoreCase("connection")) {
                for (String token : header.value().split(",")) {
                    String t = token.strip();
                    if (t.equalsIgnoreCase("close")) {
                        close = true;
                    } else if (t.equalsIgnoreCase("keep-alive") && head.http10()) {
                        close = false;
                    }
                }
            }
        }
        if (transferEncoding && length != -1) {
            throw new InvalidResponse("it has both Content-Length and Transfer-Encoding, so where it ends is ambiguous");
        }
        int status = head.status();
        boolean empty = method.equals("HEAD") || status == 204 || status == 304;
        Body body;
        if (empty) {
            body = new Body(in, close ? discard : reuse, discard, 0, false);
        } else if (transferEncoding) {
            // A coding other than chunked last: the body runs to the end of the connection (RFC 9112, 6.3).
            body = chunked ? new Body(in, close ? discard : reuse, discard, -1, true) : new Body(in, discard, discard, -1, false);
        } else if (length >= 0) {
            body = new Body(in, close ? discard : reuse, discard, length, false);
        } else {
            body = new Body(in, discard, discard, -1, false);
        }
        return new Response(status, head.headers(), empty ? -1 : length, body);
    }

    private static long contentLength(String value) throws InvalidResponse {
        if (value.isEmpty() || value.length() > 18) {
            throw new InvalidResponse("its Content-Length isn't a number: " + printable(value));
        }
        long length = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') {
                throw new InvalidResponse("its Content-Length isn't a number: " + printable(value));
            }
            length = length * 10 + (c - '0');
        }
        return length;
    }

    /** A response: its status, its headers as sent, and its body, which the caller closes. */
    public record Response(int status, List<Header> headers, long length, InputStream body) implements Closeable {

        /**
         * Lets the body be read without the request's timeout or deadline, for a download whose
         * timeout covered only the wait for it to begin.
         */
        public void withoutTimeout() throws IOException {
            if (body instanceof Body b && b.in instanceof Buffered buffered) {
                buffered.unbounded();
            }
        }

        @Override
        public void close() throws IOException {
            body.close();
        }
    }

    /**
     * The body: of a known length, chunked, or to the end of the connection. Read to its end, it
     * gives the connection back to the pool; closed earlier, it closes the connection.
     */
    private static final class Body extends InputStream {
        private final InputStream in;
        private final Runnable done;
        private final Runnable abort;
        private final boolean chunked;
        private long left;            // bytes left: of the body, or of the current chunk
        private boolean finished;
        private boolean released;

        Body(InputStream in, Runnable done, Runnable abort, long length, boolean chunked) {
            this.in = in;
            this.done = done;
            this.abort = abort;
            this.chunked = chunked;
            this.left = chunked ? 0 : length;
            if (!chunked && length == 0) {
                finish();
            }
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : one[0] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (finished) {
                return -1;
            }
            if (len == 0) {
                return 0;
            }
            if (chunked && left == 0) {
                left = chunkSize(in);
                if (left == 0) {
                    trailers(in);
                    finish();
                    return -1;
                }
            }
            if (left < 0) {
                int n = in.read(b, off, len);   // to the end of the connection
                if (n < 0) {
                    finish();
                }
                return n;
            }
            int n = in.read(b, off, (int) Math.min(len, left));
            if (n < 0) {
                throw new EOFException("the connection closed " + left + " bytes before the end of the answer");
            }
            left -= n;
            if (left == 0) {
                if (chunked) {
                    if (in.read() != '\r' || in.read() != '\n') {
                        throw new InvalidResponse("a chunk of its body doesn't end with CRLF");
                    }
                } else {
                    finish();
                }
            }
            return n;
        }

        private void finish() {
            finished = true;
            if (!released) {
                released = true;
                done.run();
            }
        }

        @Override
        public void close() {
            if (!released) {
                released = true;
                finished = true;
                abort.run();   // not read to its end: the rest of the answer is still on the connection
            }
        }
    }

    private static long chunkSize(InputStream in) throws IOException {
        String line = line(in, false);
        if (line == null) {
            throw new EOFException("the connection closed before the next chunk of the answer");
        }
        int end = line.indexOf(';');
        String hex = (end < 0 ? line : line.substring(0, end)).strip();
        if (hex.isEmpty() || hex.length() > 15) {
            throw new InvalidResponse("it has a chunk size that isn't hexadecimal: " + printable(line));
        }
        long size = 0;
        for (int i = 0; i < hex.length(); i++) {
            int digit = Character.digit(hex.charAt(i), 16);
            if (digit < 0) {
                throw new InvalidResponse("it has a chunk size that isn't hexadecimal: " + printable(line));
            }
            size = size * 16 + digit;
        }
        return size;
    }

    private static void trailers(InputStream in) throws IOException {
        int total = 0;
        while (true) {
            String line = line(in, false);
            if (line == null) {
                throw new EOFException("the connection closed in the middle of the answer's trailers");
            }
            if (line.isEmpty()) {
                return;
            }
            total += line.length();
            if (total > MAX_HEADERS) {
                throw new InvalidResponse("its trailers are larger than " + MAX_HEADERS / 1024 + " KB");
            }
        }
    }

    // ---- connections

    private static final class Connection {
        final Socket socket;
        final Buffered in;
        final OutputStream out;
        final boolean reused;
        long idleSince;

        Connection(Socket socket, boolean reused) throws IOException {
            this(socket, new Buffered(socket, socket.getInputStream(), BUFFER),
                new BufferedOutputStream(socket.getOutputStream(), BUFFER), reused);
        }

        private Connection(Socket socket, Buffered in, OutputStream out, boolean reused) {
            this.socket = socket;
            this.in = in;
            this.out = out;
            this.reused = reused;
        }

        Connection reuse() {
            return new Connection(socket, in, out, true);
        }

        /**
         * Whether the other side still has the connection open, read without blocking: an idle
         * connection has nothing to read, one the service closed reads its end. TLS connections
         * aren't checked, since a peek would read into the TLS records.
         */
        boolean open() {
            SocketChannel channel = socket.getChannel();
            if (channel == null) {
                return true;
            }
            try {
                channel.configureBlocking(false);
                try {
                    return channel.read(ByteBuffer.allocate(1)) == 0;   // -1: closed; a byte: an answer nobody asked for
                } finally {
                    channel.configureBlocking(true);
                }
            } catch (IOException e) {
                return false;
            }
        }

        void close() {
            try {
                socket.close();
            } catch (IOException ignored) {
                // closing anyway
            }
        }
    }

    /** Idle connections to one instance, newest first, so the oldest ones age out at the tail. */
    private static final class Pool {
        private final ConcurrentLinkedDeque<Connection> idle = new ConcurrentLinkedDeque<>();
        private final AtomicInteger size = new AtomicInteger();

        Connection take(Duration idleTimeout) {
            long now = System.nanoTime();
            Connection c;
            while ((c = idle.pollFirst()) != null) {
                size.decrementAndGet();
                if (now - c.idleSince < idleTimeout.toNanos() && !c.socket.isClosed()) {
                    return c.reuse();
                }
                c.close();
            }
            return null;
        }

        void give(Connection connection, int maxIdle, Duration idleTimeout) {
            if (connection.in.buffered() > 0) {
                // More bytes than the answer said it had: they'd be read as the start of the next answer.
                connection.close();
                return;
            }
            long now = System.nanoTime();
            Connection oldest;
            while ((oldest = idle.peekLast()) != null && now - oldest.idleSince >= idleTimeout.toNanos()) {
                if (idle.removeLastOccurrence(oldest)) {
                    size.decrementAndGet();
                    oldest.close();
                }
            }
            if (size.incrementAndGet() > maxIdle) {
                size.decrementAndGet();
                connection.close();
                return;
            }
            connection.idleSince = now;
            idle.addFirst(connection);
        }
    }

    // ---- helpers

    private static boolean isToken(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String printable(String s) {
        String cut = s.length() > 80 ? s.substring(0, 80) + "..." : s;
        StringBuilder out = new StringBuilder(cut.length());
        for (int i = 0; i < cut.length(); i++) {
            char c = cut.charAt(i);
            out.append(c < 0x20 || c >= 0x7f ? '?' : c);
        }
        return out.toString();
    }
}
