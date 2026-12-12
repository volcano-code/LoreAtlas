import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/** Compiled with the build JDK; executable by the final JRE without curl/javac. */
public final class HttpHealthProbe {
    public static void main(String[] args) {
        if (args.length != 1) System.exit(1);
        int exitCode = 1;
        try (HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1))
                .followRedirects(HttpClient.Redirect.NEVER).build()) {
            URI target = URI.create(args[0]);
            if (!"http".equals(target.getScheme()) || !"127.0.0.1".equals(target.getHost())
                    || target.getUserInfo() != null || target.getFragment() != null) System.exit(1);
            var request = HttpRequest.newBuilder(target).timeout(Duration.ofSeconds(2)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            // Readiness is represented by its HTTP status. Closing immediately also
            // prevents a broken endpoint's body from keeping the healthcheck alive.
            try (var body = response.body()) {
                exitCode = response.statusCode() == 200 ? 0 : 1;
            }
        } catch (Exception ignored) {
            // URLs, exceptions and response bodies never enter the Docker health log.
            exitCode = 1;
        }
        System.exit(exitCode);
    }
}
