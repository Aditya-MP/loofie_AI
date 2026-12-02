import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.LongAdder;

/**
 * G-X1 delivery address under load, against a running core-service (local profile, dev headers, started with
 * --loofie.creators.require-bookable-to-accept=false: the perf creators have no passports) on load-data.sql +
 * address-seed.sql. Open loop at {rps}; each invited job is used once: confirm the address, then accept.
 * Writes: confirm (seal + consent + audit), accept (engine with the address guard), brand reveal (open + audit),
 * gate p95 <= 300 ms. Reads: delivery screen with the masked address, the creator's address screen, gate p95 <= 50 ms.
 * No errors allowed. Exit 1 on any failure.
 *
 * The jobs file holds invited physical jobs, one per line: job_id,creator_id,brand_org_id (warm + n lines at least).
 *
 * Usage: java AddressLoadTest.java <rps> <n> <warm> <invited.csv>
 */
public class AddressLoadTest {

    static final String BASE = "http://localhost:8081";
    static final String ADDRESS = "{\"address\":{\"recipientName\":\"Load Creator\",\"phone\":\"9811122233\","
            + "\"line1\":\"42, Load Test Road, Aundh\",\"line2\":\"Flat 7\",\"city\":\"Pune\",\"state\":\"MH\","
            + "\"pincode\":\"411007\"},\"consent\":true}";

    record Job(String id, String creator, String brand) {
    }

    interface Req {
        HttpRequest build(int i);
    }

    public static void main(String[] args) throws Exception {
        int rps = Integer.parseInt(args[0]);
        int n = Integer.parseInt(args[1]);
        int warm = Integer.parseInt(args[2]);
        List<Job> jobs = Files.readAllLines(Path.of(args[3])).stream().filter(s -> !s.isBlank())
                .map(l -> l.split(",")).map(p -> new Job(p[0], p[1], p[2])).toList();
        if (jobs.size() < warm + n) {
            throw new IllegalArgumentException("need at least warm + n invited jobs, have " + jobs.size());
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
        List<Job> warmJobs = jobs.subList(0, warm);
        List<Job> measured = jobs.subList(warm, warm + n);

        run("warm-up", 200, rps, warm, http, i -> confirm(warmJobs.get(i)), Long.MAX_VALUE);
        run("warm-up", 200, rps, warm, http, i -> accept(warmJobs.get(i)), Long.MAX_VALUE);
        run("warm-up", 200, rps, warm, http, i -> reveal(warmJobs.get(i)), Long.MAX_VALUE);
        run("warm-up", 200, rps, warm, http, i -> delivery(warmJobs.get(i)), Long.MAX_VALUE);
        run("warm-up", 200, rps, warm, http, i -> creatorScreen(warmJobs.get(i)), Long.MAX_VALUE);

        boolean ok = run("CONFIRM", 200, rps, n, http, i -> confirm(measured.get(i)), 300);
        ok &= run("ACCEPT", 200, rps, n, http, i -> accept(measured.get(i)), 300);
        ok &= run("REVEAL", 200, rps, n, http, i -> reveal(measured.get(i)), 300);
        ok &= run("DELIVERY_SCREEN", 200, rps, n, http, i -> delivery(measured.get(i)), 50);
        ok &= run("CREATOR_SCREEN", 200, rps, n, http, i -> creatorScreen(measured.get(i)), 50);
        System.exit(ok ? 0 : 1);
    }

    static HttpRequest confirm(Job j) {
        return creator(j, "/api/core/creator/jobs/" + j.id() + "/delivery-address").header("Content-Type",
                "application/json").PUT(HttpRequest.BodyPublishers.ofString(ADDRESS)).build();
    }

    static HttpRequest accept(Job j) {
        return creator(j, "/api/core/jobs/" + j.id() + "/transitions").header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"action\":\"ACCEPT\"}")).build();
    }

    static HttpRequest creatorScreen(Job j) {
        return creator(j, "/api/core/creator/jobs/" + j.id() + "/delivery-address").GET().build();
    }

    static HttpRequest reveal(Job j) {
        return member(j, "/api/core/brand/jobs/" + j.id() + "/delivery-address/reveal")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
    }

    static HttpRequest delivery(Job j) {
        return member(j, "/api/core/jobs/" + j.id() + "/delivery").GET().build();
    }

    static HttpRequest.Builder creator(Job j, String path) {
        return HttpRequest.newBuilder(URI.create(BASE + path)).header("X-Dev-Role", "CREATOR")
                .header("X-Dev-User-Id", j.creator()).timeout(Duration.ofSeconds(10));
    }

    static HttpRequest.Builder member(Job j, String path) {
        return HttpRequest.newBuilder(URI.create(BASE + path)).header("X-Dev-Role", "BRAND_MEMBER")
                .header("X-Dev-User-Id", UUID.nameUUIDFromBytes(j.brand().getBytes()).toString())
                .header("X-Dev-Org-Id", j.brand()).timeout(Duration.ofSeconds(10));
    }

    static boolean run(String name, int okStatus, int rps, int n, HttpClient http, Req req, long gateMs)
            throws Exception {
        List<Long> lat = Collections.synchronizedList(new ArrayList<>());
        Map<String, LongAdder> statuses = new ConcurrentHashMap<>();
        long interval = 1_000_000_000L / rps;
        long start = System.nanoTime();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < n; i++) {
                long wait = start + i * interval - System.nanoTime();
                if (wait > 0) {
                    Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
                }
                int k = i;
                pool.submit(() -> {
                    long t0 = System.nanoTime();
                    String status;
                    try {
                        status = String.valueOf(http.send(req.build(k), HttpResponse.BodyHandlers.discarding())
                                .statusCode());
                    } catch (Exception e) {
                        status = e.getClass().getSimpleName();
                    }
                    lat.add((System.nanoTime() - t0) / 1_000_000);
                    statuses.computeIfAbsent(status, x -> new LongAdder()).increment();
                });
            }
        }
        List<Long> s = new ArrayList<>(lat);
        Collections.sort(s);
        long failed = statuses.entrySet().stream().filter(e -> !e.getKey().equals(String.valueOf(okStatus)))
                .mapToLong(e -> e.getValue().sum()).sum();
        long p95 = pct(s, 95);
        boolean pass = p95 <= gateMs && failed == 0;
        System.out.printf("%-15s n=%5d at %d rps  p50=%3dms p95=%3dms p99=%3dms max=%4dms  %s  %s%n", name, s.size(), rps,
                pct(s, 50), p95, pct(s, 99), s.getLast(), statuses,
                gateMs == Long.MAX_VALUE ? "(not gated)" : "GATE p95<=" + gateMs + "ms " + (pass ? "PASS" : "FAIL"));
        return pass;
    }

    static long pct(List<Long> sorted, int p) {
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(p / 100.0 * sorted.size()) - 1));
    }
}
