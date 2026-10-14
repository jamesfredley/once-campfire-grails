package campfire.bench;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sixteen keep-alive clients, two seconds of warmup and eight seconds of measurement.
 * Reads are a steady cache-hit load. Posts are a separate run so they do not invalidate those reads.
 */
public final class LoadMain {
    public static void main(String[] args) throws Exception {
        String base = args.length > 0 ? args[0] : "http://127.0.0.1:8080";
        int clients = args.length > 1 ? Integer.parseInt(args[1]) : 16;
        int warmupSeconds = args.length > 2 ? Integer.parseInt(args[2]) : 2;
        int measureSeconds = args.length > 3 ? Integer.parseInt(args[3]) : 8;
        String cookie = "session_token=bench";
        check(base, cookie);
        System.out.println("clients=" + clients + " warmup=" + warmupSeconds + "s measure=" + measureSeconds + "s");
        System.out.printf("%-16s %12s%n", "route", "requests/sec");
        if (args.length > 4) {
            report(args[4], run(base, clients, warmupSeconds, measureSeconds, "GET", args[4], cookie, null));
            return;
        }
        report("room page", run(base, clients, warmupSeconds, measureSeconds, "GET", "/rooms/1", cookie, null));
        report("messages page", run(base, clients, warmupSeconds, measureSeconds, "GET", "/rooms/1/messages?before=2000", cookie, null));
        report("sidebar", run(base, clients, warmupSeconds, measureSeconds, "GET", "/users/me/sidebar", cookie, null));
        report("search", run(base, clients, warmupSeconds, measureSeconds, "GET", "/searches?q=coffee", cookie, null));
        report("post a message", run(base, clients, warmupSeconds, measureSeconds, "POST", "/rooms/2/messages", cookie, "message[body]=bench+write&message[client_message_id]=bench"));
    }

    private static void check(String base, String cookie) throws Exception {
        HttpClient client = client();
        HttpResponse<byte[]> room = client.send(request(base, "GET", "/rooms/1", cookie, null), HttpResponse.BodyHandlers.ofByteArray());
        if (room.statusCode() != 200) {
            throw new IllegalStateException("room page returned " + room.statusCode() + ". Is bootRun up, and was the database seeded?");
        }
        HttpResponse<byte[]> health = client.send(request(base, "GET", "/up", null, null), HttpResponse.BodyHandlers.ofByteArray());
        if (health.statusCode() != 200 || !new String(health.body()).contains("background-color: green")) {
            throw new IllegalStateException("health check failed");
        }
    }

    private static void report(String name, double rate) {
        System.out.printf("%-16s %12.0f%n", name, rate);
    }

    private static double run(String base, int clients, int warmupSeconds, int measureSeconds, String method, String path, String cookie, String body) throws Exception {
        AtomicLong ok = new AtomicLong();
        AtomicInteger errors = new AtomicInteger();
        Thread[] threads = new Thread[clients];
        long warmupEnd = System.nanoTime() + warmupSeconds * 1_000_000_000L;
        long measureEnd = warmupEnd + measureSeconds * 1_000_000_000L;
        AtomicInteger reported = new AtomicInteger();
        for (int i = 0; i < clients; i++) {
            int worker = i;
            threads[i] = new Thread(() -> {
                try (HttpClient client = client()) {
                    while (System.nanoTime() < measureEnd) {
                        boolean measuring = System.nanoTime() >= warmupEnd;
                        try {
                            String entity = body == null ? null : body + worker + System.nanoTime();
                            HttpResponse<byte[]> response = client.send(
                                    request(base, method, path, cookie, entity),
                                    HttpResponse.BodyHandlers.ofByteArray());
                            if (response.statusCode() == 200 && response.body().length > 0) {
                                if (measuring) {
                                    ok.incrementAndGet();
                                }
                            } else if (measuring) {
                                errors.incrementAndGet();
                            }
                        } catch (Exception e) {
                            if (measuring && reported.getAndIncrement() < 3) {
                                System.out.println(path + " " + e.getClass().getSimpleName() + ": " + e.getMessage());
                                errors.incrementAndGet();
                            } else if (measuring) {
                                errors.incrementAndGet();
                            }
                        }
                    }
                }
            });
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        if (errors.get() > 0) {
            System.out.println(path + " errors=" + errors.get());
        }
        return ok.get() / (double) measureSeconds;
    }

    private static HttpClient client() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    private static HttpRequest request(String base, String method, String path, String cookie, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(5))
                .header("Accept-Encoding", "gzip");
        if (cookie != null) {
            builder.header("Cookie", cookie);
        }
        if ("POST".equals(method)) {
            builder.header("Content-Type", "application/x-www-form-urlencoded");
            builder.header("Accept", "text/vnd.turbo-stream.html, text/html");
            builder.header("Sec-Fetch-Site", "same-origin");
            builder.POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : body));
        } else {
            builder.GET();
        }
        return builder.build();
    }
}
