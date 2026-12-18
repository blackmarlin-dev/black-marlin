package dev.blackmarlin.aws;

import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** Where AWS credentials come from. Implementations are thread-safe and refresh temporary credentials. */
@FunctionalInterface
public interface AwsCredentialsProvider {

    /**
     * The credentials to sign the next request with.
     *
     * @return current credentials
     * @throws dev.blackmarlin.core.config.ConfigException when there are none; the message names
     *         the settings that provide them
     */
    AwsCredentials credentials();

    /**
     * Always the same credentials.
     *
     * @param credentials the credentials
     * @return the provider
     */
    static AwsCredentialsProvider of(AwsCredentials credentials) {
        return () -> credentials;
    }

    /**
     * The chain the AWS SDKs use, first match wins:
     * <ol>
     *   <li>{@code AWS_ACCESS_KEY_ID}, {@code AWS_SECRET_ACCESS_KEY} and {@code AWS_SESSION_TOKEN}</li>
     *   <li>web identity: {@code AWS_WEB_IDENTITY_TOKEN_FILE} and {@code AWS_ROLE_ARN}, as EKS sets
     *       for IAM roles for service accounts, exchanged with STS</li>
     *   <li>{@code ~/.aws/credentials} ({@code AWS_SHARED_CREDENTIALS_FILE}), profile
     *       {@code AWS_PROFILE} or {@code default}, keys only</li>
     *   <li>the container endpoint ({@code AWS_CONTAINER_CREDENTIALS_RELATIVE_URI} or
     *       {@code _FULL_URI}), as ECS and EKS Pod Identity set</li>
     *   <li>the EC2 instance profile, through IMDSv2, unless {@code AWS_EC2_METADATA_DISABLED} is
     *       {@code true}</li>
     * </ol>
     * Temporary credentials are refreshed five minutes before they expire.
     *
     * @return the provider, reading the process environment
     */
    static AwsCredentialsProvider standard() {
        return standard(name -> Optional.ofNullable(System.getenv(name)));
    }

    /**
     * The standard chain over other variables, such as config's, for tests and settings files.
     *
     * @param env reads a variable such as {@code AWS_ROLE_ARN}
     * @return the provider
     */
    static AwsCredentialsProvider standard(Function<String, Optional<String>> env) {
        return new CredentialsChain(name -> env.apply(name).filter(v -> !v.isBlank()), java.time.Clock.systemUTC());
    }

    /**
     * The standard chain over a fixed map of variables.
     *
     * @param env the variables
     * @return the provider
     */
    static AwsCredentialsProvider standard(Map<String, String> env) {
        return standard(name -> Optional.ofNullable(env.get(name)));
    }
}
