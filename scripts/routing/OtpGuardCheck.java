import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory;
import org.glassfish.jersey.server.ResourceConfig;

// 실제 OTP jar의 Grizzly와 Jersey에서 검사하되 대형 그래프는 적재하지 않는다.
public class OtpGuardCheck {
    static final CountDownLatch running = new CountDownLatch(1);
    static final AtomicInteger starts = new AtomicInteger();
    static final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    static URI uri;

    @Path("gtfs/v1")
    public static class Probe {
        @POST public String run(String body) {
            starts.incrementAndGet();
            if (!body.equals("hold")) return "ok";
            running.countDown();
            try {
                Thread.sleep(5000);
                return "late";
            } catch (InterruptedException cancelled) {
                return "stopped";
            }
        }
    }

    static HttpRequest.Builder post(String body) {
        return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(3))
                .POST(HttpRequest.BodyPublishers.ofString(body));
    }

    static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    public static void main(String[] args) throws Exception {
        var config = new ResourceConfig(Probe.class).property("jersey.config.disableAutoDiscovery", true);
        var server = GrizzlyHttpServerFactory.createHttpServer(URI.create("http://127.0.0.1:0/otp/"), config);
        try {
            int port = server.getListeners().iterator().next().getPort();
            uri = URI.create("http://127.0.0.1:" + port + "/otp/gtfs/v1");
            var expired = send(post("skip").header("X-SHG-Deadline-Ms", "0"));
            assert expired.statusCode() == 503;
            assert expired.headers().firstValue("X-SHG-Guard").orElseThrow().equals("expired");
            var active = http.sendAsync(post("hold").header("X-SHG-Call", "one").build(),
                    HttpResponse.BodyHandlers.ofString());
            assert running.await(2, TimeUnit.SECONDS);
            assert send(post("dup").header("X-SHG-Call", "one")).statusCode() == 409;
            assert send(post("wait").header("X-SHG-Deadline-Ms",
                    Long.toString(System.currentTimeMillis() + 150))).statusCode() == 503;
            assert starts.get() == 1;
            assert send(post("").header("X-SHG-Cancel", "one")).statusCode() == 204;
            assert active.get(2, TimeUnit.SECONDS).body().equals("stopped");
            assert send(post("").header("X-SHG-Cancel", "one")).statusCode() == 204;
            assert send(post("hold").header("X-SHG-Deadline-Ms",
                    Long.toString(System.currentTimeMillis() + 300))).body().equals("stopped");
            for (int i = 0; i < 6; i++) assert send(post("next")).body().equals("ok");
            assert starts.get() == 8;
        } finally {
            server.shutdownNow();
        }
    }
}
