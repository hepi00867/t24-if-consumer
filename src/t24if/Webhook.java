package t24if;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * The HTTP side of the adapter: one POST per outbox row (handover 9.3). Sender is an interface so the adapter logic can
 * be unit tested with a fake; Http is the real one, on the JDK's own java.net.http client (9.3: "no new library").
 */
final class Webhook {

    /** The listener's answer: HTTP status and the response body as text. */
    static final class Response {
        final int status;
        final String body;

        Response(int status, String body) {
            this.status = status;
            this.body = body == null ? "" : body;
        }
    }

    /** Sends one request. Transport problems (refused, reset, timeout) are thrown as IOException. */
    interface Sender {
        Response post(String url, Map<String, String> headers, String body, long timeoutMs) throws IOException, InterruptedException;
    }

    /**
     * java.net.http.HttpClient, shared by every adapter thread (it is thread safe). HTTP/1.1, redirects not followed.
     * HTTPS uses the JDK's default certificate checks, which are never switched off (handover 10, risks).
     */
    static final class Http implements Sender {
        private final HttpClient client;

        Http(long connectTimeoutMs) {
            this.client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(Math.max(1, connectTimeoutMs)))
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        @Override public Response post(String url, Map<String, String> headers, String body, long timeoutMs)
                throws IOException, InterruptedException {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofMillis(Math.max(1, timeoutMs)))
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            for (Map.Entry<String, String> h : headers.entrySet()) b.header(h.getKey(), h.getValue());
            HttpResponse<String> r = client.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return new Response(r.statusCode(), r.body());
        }
    }

    private Webhook() { }
}
