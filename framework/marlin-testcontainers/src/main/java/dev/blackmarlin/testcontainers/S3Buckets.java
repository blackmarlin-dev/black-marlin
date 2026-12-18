package dev.blackmarlin.testcontainers;

import dev.blackmarlin.storage.SigV4;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

/**
 * Creates buckets in the test S3 server. Kept apart from {@link S3TestResource} so that class loads
 * in apps without marlin-storage.
 */
final class S3Buckets {

    private S3Buckets() {
    }

    static void create(String endpoint, String accessKey, String secretKey, String bucket) {
        URI uri = URI.create(endpoint + "/" + bucket);
        SigV4 signer = new SigV4(accessKey, secretKey, null, "us-east-1", "s3");
        // The server reports healthy a moment before it takes requests: retry while it answers 503.
        long until = System.nanoTime() + java.time.Duration.ofSeconds(30).toNanos();
        try (HttpClient http = HttpClient.newHttpClient()) {
            while (true) {
                HttpRequest.Builder request = HttpRequest.newBuilder(uri).PUT(HttpRequest.BodyPublishers.noBody());
                signer.sign("PUT", uri, Map.of(), SigV4.EMPTY_SHA256).forEach(request::header);
                HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() == 200 || response.body().contains("BucketAlreadyOwnedByYou")) {
                    return;
                }
                if (response.statusCode() != 503 || System.nanoTime() > until) {
                    throw new IllegalStateException("The test S3 server didn't create bucket '" + bucket + "' (" + response.statusCode()
                        + "): " + response.body() + ". Check marlin.storage.<name>.bucket is a valid bucket name, such as my-app-files.");
                }
                Thread.sleep(200);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot reach the test S3 server at " + endpoint + ": " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while creating bucket '" + bucket + "'", e);
        }
    }
}
