package dev.blackmarlin.aws;

import dev.blackmarlin.core.config.ConfigException;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** {@link AwsCredentialsProvider#standard()}: picks a source on first use, then refreshes its credentials. */
final class CredentialsChain implements AwsCredentialsProvider {

    private static final System.Logger LOG = System.getLogger("dev.blackmarlin.aws");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration REFRESH_BEFORE = Duration.ofMinutes(5);
    private static final String CONTAINER_HOST = "http://169.254.170.2";
    private static final String IMDS = "http://169.254.169.254";

    private final Function<String, Optional<String>> env;
    private final Clock clock;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private Source source;
    private volatile AwsCredentials current;

    /** One place credentials come from. */
    private interface Source {
        AwsCredentials fetch();
    }

    CredentialsChain(Function<String, Optional<String>> env, Clock clock) {
        this.env = env;
        this.clock = clock;
    }

    @Override
    public AwsCredentials credentials() {
        AwsCredentials now = current;
        if (now != null && fresh(now)) {
            return now;
        }
        return refresh();
    }

    private boolean fresh(AwsCredentials credentials) {
        return credentials.expiration() == null || clock.instant().isBefore(credentials.expiration().minus(REFRESH_BEFORE));
    }

    private synchronized AwsCredentials refresh() {
        AwsCredentials now = current;
        if (now != null && fresh(now)) {
            return now;
        }
        try {
            if (source == null) {
                source = pick();
            }
            current = source.fetch();
            return current;
        } catch (RuntimeException e) {
            if (now != null && now.expiration() != null && clock.instant().isBefore(now.expiration())) {
                // Keep signing with credentials that still work, and try again on the next request.
                LOG.log(System.Logger.Level.WARNING, "Couldn't refresh AWS credentials; using the current ones until "
                    + now.expiration() + ": " + e.getMessage());
                return now;
            }
            throw e;
        }
    }

    private Source pick() {
        Optional<String> accessKey = env.apply("AWS_ACCESS_KEY_ID");
        if (accessKey.isPresent()) {
            String secret = env.apply("AWS_SECRET_ACCESS_KEY").orElseThrow(() -> new ConfigException("AWS_ACCESS_KEY_ID is set,"
                + " but AWS_SECRET_ACCESS_KEY isn't. Set both, or neither to use the instance's or pod's role."));
            AwsCredentials keys = new AwsCredentials(accessKey.get(), secret, env.apply("AWS_SESSION_TOKEN").orElse(null), null);
            return () -> keys;
        }
        Optional<String> tokenFile = env.apply("AWS_WEB_IDENTITY_TOKEN_FILE");
        if (tokenFile.isPresent()) {
            String role = env.apply("AWS_ROLE_ARN").orElseThrow(() -> new ConfigException("AWS_WEB_IDENTITY_TOKEN_FILE is set,"
                + " but AWS_ROLE_ARN isn't. Set the role to assume, as the EKS service account annotation"
                + " eks.amazonaws.com/role-arn does."));
            return () -> webIdentity(Path.of(tokenFile.get()), role);
        }
        Optional<AwsCredentials> profile = sharedFile();
        if (profile.isPresent()) {
            return profile::get;
        }
        Optional<String> relative = env.apply("AWS_CONTAINER_CREDENTIALS_RELATIVE_URI");
        Optional<String> full = env.apply("AWS_CONTAINER_CREDENTIALS_FULL_URI");
        if (relative.isPresent() || full.isPresent()) {
            String url = relative.map(r -> CONTAINER_HOST + r).orElseGet(full::get);
            return () -> container(url);
        }
        if (!env.apply("AWS_EC2_METADATA_DISABLED").map("true"::equalsIgnoreCase).orElse(false)) {
            String base = env.apply("AWS_EC2_METADATA_SERVICE_ENDPOINT").orElse(IMDS).replaceAll("/+$", "");
            String token = imdsToken(base);
            if (token != null) {
                return () -> instanceProfile(base, imdsToken(base));
            }
        }
        throw new ConfigException("No AWS credentials found. Set AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY, run"
            + " `aws configure` for ~/.aws/credentials, or run with an IAM role: an EKS service account"
            + " (AWS_WEB_IDENTITY_TOKEN_FILE), an ECS task role or an EC2 instance profile.");
    }

    // ---------------------------------------------------------------- sources

    private AwsCredentials webIdentity(Path tokenFile, String role) {
        String token;
        try {
            token = Files.readString(tokenFile).strip();
        } catch (IOException e) {
            throw new ConfigException("Cannot read the web identity token " + tokenFile + " (AWS_WEB_IDENTITY_TOKEN_FILE): "
                + e.getMessage() + ". Check the service account token is mounted.", e);
        }
        String region = env.apply("AWS_REGION").or(() -> env.apply("AWS_DEFAULT_REGION")).orElse(null);
        String endpoint = env.apply("AWS_ENDPOINT_URL_STS")
            .orElse(region == null ? "https://sts.amazonaws.com" : "https://sts." + region + ".amazonaws.com");
        String session = env.apply("AWS_ROLE_SESSION_NAME").orElse("marlin-" + clock.millis());
        String form = "Action=AssumeRoleWithWebIdentity&Version=2011-06-15&RoleArn=" + form(role) + "&RoleSessionName="
            + form(session) + "&WebIdentityToken=" + form(token);
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(endpoint.replaceAll("/+$", "") + "/"))
            .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/xml")
            .POST(HttpRequest.BodyPublishers.ofString(form)), "STS at " + endpoint);
        String body = response.body();
        if (response.statusCode() != 200) {
            throw new ConfigException("STS refused to let this pod assume " + role + " (" + xml(body, "Code").orElse(
                String.valueOf(response.statusCode())) + ": " + xml(body, "Message").orElse("no details") + "). Check the role's"
                + " trust policy allows the cluster's OIDC provider and this service account.");
        }
        return new AwsCredentials(required(xml(body, "AccessKeyId"), "STS"), required(xml(body, "SecretAccessKey"), "STS"),
            xml(body, "SessionToken").orElse(null), xml(body, "Expiration").map(Instant::parse).orElse(null));
    }

    private Optional<AwsCredentials> sharedFile() {
        Path file = env.apply("AWS_SHARED_CREDENTIALS_FILE").map(Path::of)
            .orElseGet(() -> Path.of(System.getProperty("user.home"), ".aws", "credentials"));
        if (!Files.isRegularFile(file)) {
            return Optional.empty();
        }
        String profile = env.apply("AWS_PROFILE").orElse("default");
        String section = null;
        String access = null;
        String secret = null;
        String token = null;
        try {
            for (String raw : Files.readAllLines(file)) {
                String line = raw.strip();
                if (line.startsWith("[") && line.endsWith("]")) {
                    section = line.substring(1, line.length() - 1).strip();
                } else if (profile.equals(section) && line.contains("=") && !line.startsWith("#") && !line.startsWith(";")) {
                    String name = line.substring(0, line.indexOf('=')).strip();
                    String value = line.substring(line.indexOf('=') + 1).strip();
                    switch (name) {
                        case "aws_access_key_id" -> access = value;
                        case "aws_secret_access_key" -> secret = value;
                        case "aws_session_token" -> token = value;
                        default -> { }
                    }
                }
            }
        } catch (IOException e) {
            throw new ConfigException("Cannot read " + file + ": " + e.getMessage() + ". Check the app's user can read it.", e);
        }
        if (access == null || secret == null) {
            return Optional.empty();
        }
        return Optional.of(new AwsCredentials(access, secret, token, null));
    }

    private AwsCredentials container(String url) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).GET();
        Optional<String> tokenFile = env.apply("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE");
        Optional<String> token = tokenFile.isPresent() ? Optional.of(read(Path.of(tokenFile.get())))
            : env.apply("AWS_CONTAINER_AUTHORIZATION_TOKEN");
        token.ifPresent(t -> request.header("Authorization", t.strip()));
        HttpResponse<String> response = send(request, "the container credentials endpoint " + url);
        if (response.statusCode() != 200) {
            throw new ConfigException("The container credentials endpoint answered " + response.statusCode() + ". Check the"
                + " task role (ECS) or the Pod Identity association (EKS) for this workload.");
        }
        return fromJson(response.body(), "the container credentials endpoint");
    }

    /** An IMDSv2 session token, or null when there's no instance metadata service (not on EC2). */
    private String imdsToken(String base) {
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(base + "/latest/api/token"))
                .timeout(Duration.ofSeconds(2)).header("X-aws-ec2-metadata-token-ttl-seconds", "21600")
                .PUT(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 ? response.body().strip() : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private AwsCredentials instanceProfile(String base, String token) {
        if (token == null) {
            throw new ConfigException("The EC2 instance metadata service stopped answering. Check the instance is healthy,"
                + " or set AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY.");
        }
        String roles = base + "/latest/meta-data/iam/security-credentials/";
        HttpResponse<String> list = send(HttpRequest.newBuilder(URI.create(roles)).header("X-aws-ec2-metadata-token", token).GET(),
            "the EC2 instance metadata service");
        String role = list.statusCode() == 200 ? list.body().strip().lines().findFirst().orElse("") : "";
        if (role.isEmpty()) {
            throw new ConfigException("This EC2 instance has no IAM role. Attach an instance profile, or set"
                + " AWS_ACCESS_KEY_ID and AWS_SECRET_ACCESS_KEY.");
        }
        HttpResponse<String> response = send(HttpRequest.newBuilder(URI.create(roles + role))
            .header("X-aws-ec2-metadata-token", token).GET(), "the EC2 instance metadata service");
        if (response.statusCode() != 200) {
            throw new ConfigException("The EC2 instance metadata service answered " + response.statusCode() + " for role "
                + role + ". Check the instance profile.");
        }
        return fromJson(response.body(), "the EC2 instance metadata service");
    }

    // ---------------------------------------------------------------- helpers

    private HttpResponse<String> send(HttpRequest.Builder request, String what) {
        try {
            return http.send(request.timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new ConfigException("Cannot reach " + what + " for AWS credentials: " + (e.getMessage() == null
                ? e.getClass().getSimpleName() : e.getMessage()) + ". Check the app can reach it.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConfigException("Interrupted while asking " + what + " for AWS credentials", e);
        }
    }

    private static AwsCredentials fromJson(String body, String what) {
        JsonNode json;
        try {
            json = JSON.readTree(body);
        } catch (RuntimeException e) {
            throw new ConfigException(what + " answered with something that isn't JSON. Check it's the AWS endpoint.", e);
        }
        String expiration = json.path("Expiration").asString("");
        return new AwsCredentials(required(text(json, "AccessKeyId"), what), required(text(json, "SecretAccessKey"), what),
            text(json, "Token").orElse(null), expiration.isEmpty() ? null : Instant.parse(expiration));
    }

    private static Optional<String> text(JsonNode json, String field) {
        return json.path(field).isString() ? Optional.of(json.path(field).asString()) : Optional.empty();
    }

    private static String required(Optional<String> value, String what) {
        return value.orElseThrow(() -> new ConfigException(what + " answered without credentials. Check the role it serves."));
    }

    private static Optional<String> xml(String body, String element) {
        Matcher m = Pattern.compile("<" + element + ">([^<]*)</" + element + ">").matcher(body);
        return m.find() ? Optional.of(m.group(1).strip().replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
            .replace("&apos;", "'").replace("&amp;", "&")) : Optional.empty();
    }

    private static String form(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new ConfigException("Cannot read " + file + " (AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE): " + e.getMessage()
                + ". Check the token is mounted.", e);
        }
    }
}
