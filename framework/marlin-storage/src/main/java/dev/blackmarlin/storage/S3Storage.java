package dev.blackmarlin.storage;

import dev.blackmarlin.aws.AwsCredentials;
import dev.blackmarlin.aws.AwsCredentialsProvider;
import dev.blackmarlin.aws.SigV4;
import dev.blackmarlin.core.config.Config;
import dev.blackmarlin.core.config.ConfigException;
import dev.blackmarlin.core.health.Health;
import dev.blackmarlin.core.health.HealthCheck;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * Files in an S3 bucket, or any service that speaks the S3 API: MinIO, RustFS, Cloudflare R2,
 * DigitalOcean Spaces, Backblaze B2, Wasabi. Uploads and downloads stream; files of unknown size,
 * or larger than 5 GB, go up in 8 MB parts.
 *
 * <p>Settings, under {@code marlin.storage.<name>}:
 * <ul>
 *   <li>{@code bucket}: required</li>
 *   <li>{@code region}: default {@code AWS_REGION}, then {@code us-east-1}</li>
 *   <li>{@code endpoint}: for services other than AWS, such as {@code http://localhost:9000}</li>
 *   <li>{@code path-style}: put the bucket in the path, not the host name; default true when an
 *       endpoint is set</li>
 *   <li>{@code access-key}, {@code secret-key}, {@code session-token}: when unset, the standard AWS
 *       chain ({@link dev.blackmarlin.aws.AwsCredentialsProvider#standard()}): the
 *       {@code AWS_ACCESS_KEY_ID} variables, an EKS service account's role, {@code ~/.aws/credentials},
 *       an ECS task role or the EC2 instance profile</li>
 * </ul>
 */
public final class S3Storage implements Storage, HealthCheck {

    /** The size of each part of a multipart upload. */
    static final int PART_SIZE = 8 << 20;
    private static final long MAX_SINGLE_PUT = 5L << 30;
    private static final int MAX_PARTS = 10_000;

    private final String name;
    private final String bucket;
    private final URI bucketUri;
    // Swapped when the keys in config rotate.
    private volatile SigV4 signer;
    private final HttpClient http;
    private final Clock clock;

    S3Storage(String name, String bucket, URI bucketUri, SigV4 signer, Clock clock) {
        this.name = name;
        this.bucket = bucket;
        this.bucketUri = bucketUri;
        this.signer = signer;
        this.clock = clock;
        this.http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** The storage configured under {@code marlin.storage.<name>}. */
    public static S3Storage fromConfig(Config config, String name) {
        String prefix = "marlin.storage." + name + ".";
        String bucket = config.get(prefix + "bucket").filter(b -> !b.isBlank()).orElseThrow(() -> new ConfigException(
            "Storage '" + name + "' is type s3 but has no bucket. Set " + prefix + "bucket, such as my-app-files."));
        String region = config.get(prefix + "region").filter(r -> !r.isBlank()).orElseGet(() -> env("AWS_REGION", "us-east-1"));
        Optional<String> endpoint = config.get(prefix + "endpoint").filter(e -> !e.isBlank());
        boolean pathStyle = config.getBoolean(prefix + "path-style", endpoint.isPresent());
        // Keys come from config or from the AWS chain, never one of each.
        Optional<String> configured = config.get(prefix + "access-key").filter(k -> !k.isBlank());
        AwsCredentialsProvider credentials;
        if (configured.isPresent()) {
            String secretKey = config.get(prefix + "secret-key").filter(k -> !k.isBlank()).orElseThrow(() -> new ConfigException(
                "Storage '" + name + "' has " + prefix + "access-key but no " + prefix + "secret-key. Set both."));
            credentials = AwsCredentialsProvider.of(new AwsCredentials(configured.get(), secretKey,
                config.get(prefix + "session-token").filter(k -> !k.isBlank()).orElse(null), null));
        } else {
            credentials = AwsCredentialsProvider.standard();
            try {
                credentials.credentials();
            } catch (ConfigException e) {
                throw new ConfigException("Storage '" + name + "' has no S3 credentials. Set " + prefix + "access-key and "
                    + prefix + "secret-key. " + e.getMessage(), e);
            }
        }
        URI base = URI.create(endpoint.orElse("https://s3." + region + ".amazonaws.com").replaceAll("/+$", ""));
        if (base.getScheme() == null || base.getHost() == null) {
            throw new ConfigException("Config key '" + prefix + "endpoint' is '" + endpoint.orElse("") + "', not a URL. Write it like"
                + " http://localhost:9000 or https://<account>.r2.cloudflarestorage.com.");
        }
        URI bucketUri = pathStyle
            ? URI.create(base + "/" + SigV4.encode(bucket, true))
            : URI.create(base.getScheme() + "://" + bucket + "." + base.getRawAuthority() + (base.getRawPath() == null ? "" : base.getRawPath()));
        S3Storage storage = new S3Storage(name, bucket, bucketUri, new SigV4(credentials, region, "s3"), Clock.systemUTC());
        if (configured.isPresent()) {
            // The chain refreshes its own credentials; keys in config rotate through a reload.
            config.watch(java.util.List.of(prefix + "access-key", prefix + "secret-key", prefix + "session-token"),
                storage.rotation(prefix, region));
        }
        return storage;
    }

    /**
     * Takes rotated keys: a reload first asks S3 for the bucket with them, and fails without
     * changing anything if S3 refuses. Requests and presigned URLs after that use them.
     */
    private dev.blackmarlin.core.config.ConfigChange rotation(String prefix, String region) {
        return new dev.blackmarlin.core.config.ConfigChange() {
            @Override
            public void check(Config fresh) {
                SigV4 next = next(fresh);
                Map<String, String> headers = new java.util.LinkedHashMap<>();
                HttpRequest.Builder request = HttpRequest.newBuilder(bucketUri).method("HEAD", BodyPublishers.noBody());
                next.sign("HEAD", bucketUri, headers, SigV4.EMPTY_SHA256).forEach(request::header);
                int status;
                try {
                    status = http.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
                } catch (IOException e) {
                    throw new StorageException("S3 couldn't be reached to try them (" + e.getMessage() + ")", e);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new StorageException("interrupted while trying them", e);
                }
                if (status == 401 || status == 403) {
                    throw new StorageException("S3 refused them for bucket '" + bucket + "' (" + status + "). Create the new key"
                        + " and give it access to the bucket first, then change " + prefix + "access-key and secret-key", null);
                }
            }

            @Override
            public void apply(Config fresh) {
                signer = next(fresh);
            }

            private SigV4 next(Config fresh) {
                String access = fresh.get(prefix + "access-key").filter(k -> !k.isBlank()).orElseThrow(() -> new StorageException(
                    prefix + "access-key is now empty. Set the new key, or restart to read keys from the environment", null));
                String secret = fresh.get(prefix + "secret-key").filter(k -> !k.isBlank()).orElseThrow(() -> new StorageException(
                    prefix + "secret-key is now empty. Set it with the new access key", null));
                return new SigV4(access, secret, fresh.get(prefix + "session-token").filter(k -> !k.isBlank()).orElse(null), region, "s3");
            }
        };
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    @Override
    public String name() {
        return name;
    }

    /** The bucket files are kept in. */
    public String bucket() {
        return bucket;
    }

    @Override
    public StoredObject put(String key, InputStream content, long length, String contentType) {
        Keys.check(key);
        String type = Streams.contentType(key, contentType);
        try {
            if (length >= 0 && length <= MAX_SINGLE_PUT) {
                return putStreamed(key, content, length, type);
            }
            int partSize = length < 0 ? PART_SIZE : (int) Math.max(PART_SIZE, Math.ceilDiv(length, MAX_PARTS - 1));
            byte[] first = content.readNBytes(partSize);
            if (first.length < partSize) {
                Streams.checkLength(name, key, length, first.length);
                return putBytes(key, first, type);
            }
            return multipart(key, type, first, content, partSize, length);
        } catch (IOException e) {
            throw new StorageException("Cannot read the content for '" + key + "' in storage '" + name + "': " + e.getMessage(), e);
        }
    }

    private StoredObject putStreamed(String key, InputStream content, long length, String type) throws IOException {
        if (length == 0) {
            return putBytes(key, new byte[0], type);
        }
        long[] read = {0};
        InputStream counted = new FilterInputStream(Streams.bounded(content, length)) {
            @Override
            public int read() throws IOException {
                int b = super.read();
                read[0] += b < 0 ? 0 : 1;
                return b;
            }

            @Override
            public int read(byte[] buffer, int offset, int count) throws IOException {
                int n = super.read(buffer, offset, count);
                read[0] += Math.max(n, 0);
                return n;
            }

            /** The HTTP client closes the body it sent, but the stream is the caller's. */
            @Override
            public void close() {
            }
        };
        BodyPublisher body = BodyPublishers.fromPublisher(BodyPublishers.ofInputStream(() -> counted), length);
        HttpResponse<InputStream> response;
        try {
            response = send("PUT", objectUri(key, null), Map.of("content-type", type), body, SigV4.UNSIGNED_PAYLOAD);
        } catch (StorageException e) {
            Streams.checkLength(name, key, length, read[0]);
            throw e;
        }
        succeeded(response, "PUT", key);
        if (content.read() >= 0) {
            delete(key);
            throw new StorageException("Storage '" + name + "' was told '" + key + "' has " + length + " bytes, but the stream had"
                + " more. Pass the stream's real length, or -1 when it isn't known.");
        }
        return new StoredObject(key, length, type, response.headers().firstValue("ETag").orElse(null), now());
    }

    private StoredObject putBytes(String key, byte[] bytes, String type) {
        HttpResponse<InputStream> response = send("PUT", objectUri(key, null), Map.of("content-type", type),
            BodyPublishers.ofByteArray(bytes), SigV4.sha256Hex(bytes));
        succeeded(response, "PUT", key);
        return new StoredObject(key, bytes.length, type, response.headers().firstValue("ETag").orElse(null), now());
    }

    private StoredObject multipart(String key, String type, byte[] first, InputStream rest, int partSize, long length)
        throws IOException {
        HttpResponse<InputStream> started = send("POST", objectUri(key, "uploads"), Map.of("content-type", type),
            BodyPublishers.noBody(), SigV4.EMPTY_SHA256);
        String uploadId = text(xml(check(started, "POST", key), "POST", key).getDocumentElement(), "UploadId");
        String upload = "uploadId=" + SigV4.encode(uploadId, true);
        try {
            List<String> etags = new ArrayList<>();
            long total = 0;
            byte[] part = first;
            while (part.length > 0) {
                if (etags.size() == MAX_PARTS) {
                    throw new StorageException("'" + key + "' is larger than " + MAX_PARTS + " parts of " + (partSize >> 20) + " MB, the"
                        + " most S3 takes. Pass its length to put(), so larger parts are used.");
                }
                int number = etags.size() + 1;
                HttpResponse<InputStream> response = send("PUT", objectUri(key, "partNumber=" + number + "&" + upload), Map.of(),
                    BodyPublishers.ofByteArray(part), SigV4.sha256Hex(part));
                succeeded(response, "PUT", key);
                etags.add(response.headers().firstValue("ETag").orElseThrow(() -> new StorageException(
                    "S3 sent no ETag for part " + number + " of '" + key + "' in storage '" + name + "'.")));
                total += part.length;
                part = rest.readNBytes(partSize);
            }
            Streams.checkLength(name, key, length, total);
            StringBuilder xml = new StringBuilder("<CompleteMultipartUpload>");
            for (int i = 0; i < etags.size(); i++) {
                xml.append("<Part><PartNumber>").append(i + 1).append("</PartNumber><ETag>").append(escape(etags.get(i)))
                    .append("</ETag></Part>");
            }
            byte[] body = xml.append("</CompleteMultipartUpload>").toString().getBytes(StandardCharsets.UTF_8);
            HttpResponse<InputStream> done = send("POST", objectUri(key, upload), Map.of("content-type", "application/xml"),
                BodyPublishers.ofByteArray(body), SigV4.sha256Hex(body));
            Element result = xml(check(done, "POST", key), "POST", key).getDocumentElement();
            return new StoredObject(key, total, type, text(result, "ETag"), now());
        } catch (RuntimeException | IOException e) {
            try {
                send("DELETE", objectUri(key, upload), Map.of(), BodyPublishers.noBody(), SigV4.EMPTY_SHA256).body().close();
            } catch (RuntimeException | IOException abort) {
                e.addSuppressed(abort);
            }
            throw e;
        }
    }

    @Override
    public Optional<StoredObject> stat(String key) {
        Keys.check(key);
        HttpResponse<InputStream> response = send("HEAD", objectUri(key, null), Map.of(), BodyPublishers.noBody(), SigV4.EMPTY_SHA256);
        if (response.statusCode() == 404) {
            close(response);
            return Optional.empty();
        }
        succeeded(response, "HEAD", key);
        var headers = response.headers();
        return Optional.of(new StoredObject(key, headers.firstValueAsLong("Content-Length").orElse(0),
            headers.firstValue("Content-Type").orElse(dev.blackmarlin.core.http.MediaTypes.OCTET_STREAM),
            headers.firstValue("ETag").orElse(null),
            headers.firstValue("Last-Modified").map(S3Storage::httpDate).orElse(null)));
    }

    @Override
    public InputStream open(String key, long offset, long length) {
        Keys.check(key);
        if (length == 0) {
            if (!exists(key)) {
                throw new ObjectNotFoundException(name, key);
            }
            return InputStream.nullInputStream();
        }
        Map<String, String> headers = offset > 0 || length > 0
            ? Map.of("range", "bytes=" + offset + "-" + (length > 0 ? String.valueOf(offset + length - 1) : ""))
            : Map.of();
        HttpResponse<InputStream> response = send("GET", objectUri(key, null), headers, BodyPublishers.noBody(), SigV4.EMPTY_SHA256);
        if (response.statusCode() == 416) {
            close(response);
            return InputStream.nullInputStream();
        }
        return check(response, "GET", key);
    }

    /** Deletes the file at {@code key}. S3 doesn't say whether there was one, so this asks first. */
    @Override
    public boolean delete(String key) {
        if (stat(key).isEmpty()) {
            return false;
        }
        succeeded(send("DELETE", objectUri(key, null), Map.of(), BodyPublishers.noBody(), SigV4.EMPTY_SHA256), "DELETE", key);
        return true;
    }

    /**
     * Every file whose key starts with {@code prefix}. S3's listing has no content types, so each
     * one here comes from the key's extension; {@link #stat(String)} has the stored one.
     */
    @Override
    public List<StoredObject> list(String prefix) {
        String start = prefix == null ? "" : prefix;
        List<StoredObject> out = new ArrayList<>();
        String token = null;
        do {
            String query = "list-type=2&prefix=" + SigV4.encode(start, true)
                + (token == null ? "" : "&continuation-token=" + SigV4.encode(token, true));
            HttpResponse<InputStream> response = send("GET", withQuery(bucketUri, query), Map.of(), BodyPublishers.noBody(),
                SigV4.EMPTY_SHA256);
            Element result = xml(check(response, "LIST", start), "LIST", start).getDocumentElement();
            for (Element item : children(result, "Contents")) {
                String key = text(item, "Key");
                out.add(new StoredObject(key, Long.parseLong(text(item, "Size")), dev.blackmarlin.core.http.MediaTypes.forFilename(key),
                    text(item, "ETag"), Instant.parse(text(item, "LastModified"))));
            }
            token = "true".equals(text(result, "IsTruncated")) ? text(result, "NextContinuationToken") : null;
        } while (token != null);
        return out;
    }

    @Override
    public StoredObject copy(String from, String to) {
        Keys.check(from);
        Keys.check(to);
        HttpResponse<InputStream> response = send("PUT", objectUri(to, null),
            Map.of("x-amz-copy-source", "/" + SigV4.encode(bucket, true) + "/" + SigV4.encode(from, false)), BodyPublishers.noBody(),
            SigV4.EMPTY_SHA256);
        xml(check(response, "COPY", from), "COPY", from);
        return stat(to).orElseThrow(() -> new ObjectNotFoundException(name, to));
    }

    @Override
    public URI url(String key, Duration ttl) {
        return signer.presign("GET", objectUri(Keys.check(key), null), Map.of(), ttl);
    }

    @Override
    public PresignedUpload uploadUrl(String key, String contentType, Duration ttl) {
        URI url = signer.presign("PUT", objectUri(Keys.check(key), null), Map.of("content-type", contentType), ttl);
        return new PresignedUpload(url, "PUT", Map.of("Content-Type", contentType), clock.instant().plus(ttl));
    }

    @Override
    public Health check() {
        HttpResponse<InputStream> response = send("HEAD", bucketUri, Map.of(), BodyPublishers.noBody(), SigV4.EMPTY_SHA256);
        close(response);
        return switch (response.statusCode()) {
            case 200 -> Health.up();
            case 404 -> Health.down("Bucket '" + bucket + "' doesn't exist. Create it, or fix marlin.storage." + name + ".bucket.");
            case 301 -> Health.down("Bucket '" + bucket + "' is in region " + response.headers().firstValue("x-amz-bucket-region")
                .orElse("another region") + ". Set marlin.storage." + name + ".region to it.");
            case 403 -> Health.down("S3 refused the credentials for bucket '" + bucket + "'. Check marlin.storage." + name
                + ".access-key and secret-key.");
            default -> Health.down("S3 answered " + response.statusCode() + " for bucket '" + bucket + "'.");
        };
    }

    private URI objectUri(String key, String query) {
        String base = bucketUri.toString();
        return withQuery(URI.create(base + (base.endsWith("/") ? "" : "/") + SigV4.encode(key, false)), query);
    }

    private static URI withQuery(URI uri, String query) {
        return query == null ? uri : URI.create(uri + "?" + query);
    }

    private HttpResponse<InputStream> send(String method, URI uri, Map<String, String> headers, BodyPublisher body, String payloadHash) {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).method(method, body);
        headers.forEach(request::header);
        signer.sign(method, uri, headers, payloadHash).forEach(request::header);
        try {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            throw new StorageException("Cannot reach S3 at " + uri.getScheme() + "://" + uri.getRawAuthority() + " for storage '" + name
                + "': " + e.getMessage() + ". Check marlin.storage." + name + ".endpoint and the network.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new StorageException("Interrupted while calling S3 for storage '" + name + "'", e);
        }
    }

    /** Fails with the error unless the response succeeded; reads nothing more from it. */
    private void succeeded(HttpResponse<InputStream> response, String action, String key) {
        try (InputStream body = check(response, action, key)) {
            body.transferTo(java.io.OutputStream.nullOutputStream());
        } catch (IOException ignored) {
            // The answer was a success; its empty body doesn't matter.
        }
    }

    /** The response's body when it succeeded; otherwise the error, with what to fix. */
    private InputStream check(HttpResponse<InputStream> response, String action, String key) {
        int status = response.statusCode();
        if (status >= 200 && status < 300) {
            return response.body();
        }
        String code = "";
        String message = "";
        try (InputStream in = response.body()) {
            byte[] body = in.readNBytes(64 * 1024);
            if (body.length > 0) {
                Element error = parse(body).getDocumentElement();
                code = text(error, "Code");
                message = text(error, "Message");
            }
        } catch (IOException | RuntimeException e) {
            // No readable error body: report the status alone.
        }
        throw error(status, code, message, response.headers().firstValue("x-amz-bucket-region").orElse(null), action, key);
    }

    private RuntimeException error(int status, String code, String message, String region, String action, String key) {
        if (code.equals("NoSuchBucket")) {
            return new StorageException("Bucket '" + bucket + "' doesn't exist. Create it, or fix marlin.storage." + name + ".bucket.");
        }
        if (status == 404 || code.equals("NoSuchKey")) {
            return new ObjectNotFoundException(name, key);
        }
        if (status == 301 || code.equals("PermanentRedirect") || code.equals("AuthorizationHeaderMalformed")) {
            return new StorageException("Bucket '" + bucket + "' is in " + (region == null ? "another region" : "region " + region)
                + ". Set marlin.storage." + name + ".region to it.");
        }
        if (code.equals("InvalidAccessKeyId") || code.equals("SignatureDoesNotMatch") || code.equals("ExpiredToken")
            || code.equals("InvalidToken")) {
            return new StorageException("S3 refused the credentials of storage '" + name + "' (" + code + "). Check marlin.storage."
                + name + ".access-key, secret-key and session-token.");
        }
        if (status == 403) {
            return new StorageException("S3 denied " + action + " '" + key + "' in bucket '" + bucket + "' (" + (code.isEmpty() ? "403" : code)
                + "). Give the credentials of storage '" + name + "' access to the bucket.");
        }
        return new StorageException("S3 answered " + status + (code.isEmpty() ? "" : " " + code) + (message.isEmpty() ? "" : ": " + message)
            + " to " + action + " '" + key + "' in storage '" + name + "'.");
    }

    /** Parses an XML response, failing on the errors S3 sends with a 200. */
    private Document xml(InputStream body, String action, String key) {
        byte[] bytes;
        try (InputStream in = body) {
            bytes = in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read S3's answer for storage '" + name + "'", e);
        }
        Document doc = parse(bytes);
        Element root = doc.getDocumentElement();
        if (root.getTagName().equals("Error")) {
            throw error(500, text(root, "Code"), text(root, "Message"), null, action, key);
        }
        return doc;
    }

    private static Document parse(byte[] bytes) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            throw new StorageException("S3 sent XML that can't be read: " + e.getMessage(), e);
        }
    }

    private static List<Element> children(Element parent, String tag) {
        List<Element> out = new ArrayList<>();
        NodeList nodes = parent.getChildNodes();
        for (int i = 0; i < nodes.getLength(); i++) {
            if (nodes.item(i) instanceof Element e && e.getTagName().equals(tag)) {
                out.add(e);
            }
        }
        return out;
    }

    private static String text(Element parent, String tag) {
        for (Element child : children(parent, tag)) {
            return child.getTextContent();
        }
        return "";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static Instant httpDate(String text) {
        try {
            return ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void close(HttpResponse<InputStream> response) {
        try {
            response.body().close();
        } catch (IOException ignored) {
            // Nothing left to read.
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.SECONDS);
    }
}
