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
 * F13 ad rights under load, against a running core-service (local profile, dev headers) on load-data.sql +
 * adrights-seed.sql (1M jobs, 500k licences). Open loop at {rps}, {n} calls per phase after {warm} warm-up calls per
 * phase. Reads: creator licence, creator list, brand view, ops missing-code queue (gate p95 <= 50 ms). Writes: code
 * paste, audited reveal, extension request with Idempotency-Key (gate p95 <= 300 ms). No errors allowed. Exit 1 on any
 * failure.
 *
 * The licences file holds running licences, one per line: job_id,creator_id,brand_org_id. Extensions need a fresh
 * licence per call (one open request per job), so the file must have at least warm + n lines.
 *
 * Usage: java AdRightsLoadTest.java <rps> <n> <warm> <licences.csv>
 */
public class AdRightsLoadTest {

    static final String BASE = "http://localhost:8081";
    static final String OPS = UUID.randomUUID().toString();

    record Licence(String job, String creator, String brand) {
    }

    interface Req {
        HttpRequest build(int i);
    }

    public static void main(String[] args) throws Exception {
        int rps = Integer.parseInt(args[0]);
        int n = Integer.parseInt(args[1]);
        int warm = Integer.parseInt(args[2]);
        List<Licence> lic = Files.readAllLines(Path.of(args[3])).stream().filter(s -> !s.isBlank())
                .map(l -> l.split(",")).map(p -> new Licence(p[0], p[1], p[2])).toList();
        if (lic.size() < warm + n) {
            throw new IllegalArgumentException("need at least warm + n licences, have " + lic.size());
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
        String run = Long.toString(System.currentTimeMillis(), 36);

        Req creatorView = i -> creator(lic.get(i % lic.size()), "/api/core/creator/jobs/" + lic.get(i % lic.size()).job()
                + "/ad-rights").GET().build();
        Req creatorList = i -> creator(lic.get(i % lic.size()), "/api/core/creator/ad-rights").GET().build();
        Req brandView = i -> member(lic.get(i % lic.size()), "/api/core/brand/jobs/" + lic.get(i % lic.size()).job()
                + "/ad-rights").GET().build();
        Req missing = i -> HttpRequest.newBuilder(URI.create(BASE + "/api/core/ops/ad-rights/missing-codes?size=50"))
                .header("X-Dev-Role", "OPS").header("X-Dev-User-Id", OPS).timeout(Duration.ofSeconds(10)).GET().build();
        Req saveCode = i -> creator(lic.get(i % lic.size()), "/api/core/creator/jobs/" + lic.get(i % lic.size()).job()
                + "/ad-rights/code").header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString("{\"code\":\"PAC-LOAD-" + run + "-" + i + "\"}")).build();
        Req reveal = i -> member(lic.get(i % lic.size()), "/api/core/brand/jobs/" + lic.get(i % lic.size()).job()
                + "/ad-rights/code/reveal").POST(HttpRequest.BodyPublishers.noBody()).build();
        // Extensions: warm-up uses lines [0, warm), the measured phase [warm, warm + n): never the same job twice.
        Req extendWarm = i -> extend(lic.get(i));
        Req extend = i -> extend(lic.get(warm + i));

        // Codes first (reveal needs one), then everything once to warm up.
        run("warm-up", 200, rps, Math.max(warm, Math.min(lic.size(), warm + n)), http, saveCode, Long.MAX_VALUE);
        for (Req r : List.of(creatorView, creatorList, brandView, missing, reveal)) {
            run("warm-up", 200, rps, warm, http, r, Long.MAX_VALUE);
        }
        run("warm-up", 201, rps, warm, http, extendWarm, Long.MAX_VALUE);

        boolean ok = run("CREATOR_VIEW", 200, rps, n, http, creatorView, 50);
        ok &= run("CREATOR_LIST", 200, rps, n, http, creatorList, 50);
        ok &= run("BRAND_VIEW", 200, rps, n, http, brandView, 50);
        ok &= run("MISSING_Q", 200, rps, n, http, missing, 50);
        ok &= run("SAVE_CODE", 200, rps, n, http, i -> saveCode.build(n + warm + i), 300);
        ok &= run("REVEAL", 200, rps, n, http, reveal, 300);
        ok &= run("EXTEND", 201, rps, n, http, extend, 300);
        run("CREATOR_VIEW-2", 200, rps, n, http, creatorView, Long.MAX_VALUE); // after the writes, not gated
        System.exit(ok ? 0 : 1);
    }

    static HttpRequest.Builder creator(Licence l, String path) {
        return HttpRequest.newBuilder(URI.create(BASE + path)).header("X-Dev-Role", "CREATOR")
                .header("X-Dev-User-Id", l.creator()).timeout(Duration.ofSeconds(10));
    }

    static HttpRequest.Builder member(Licence l, String path) {
        return HttpRequest.newBuilder(URI.create(BASE + path)).header("X-Dev-Role", "BRAND_MEMBER")
                .header("X-Dev-User-Id", UUID.nameUUIDFromBytes(l.brand().getBytes()).toString())
                .header("X-Dev-Org-Id", l.brand()).timeout(Duration.ofSeconds(10));
    }

    static HttpRequest extend(Licence l) {
        return HttpRequest.newBuilder(URI.create(BASE + "/api/core/brand/jobs/" + l.job() + "/ad-rights/extensions"))
                .header("X-Dev-Role", "BRAND_ADMIN").header("X-Dev-User-Id", UUID.nameUUIDFromBytes(l.brand()
                        .getBytes()).toString()).header("X-Dev-Org-Id", l.brand())
                .header("Idempotency-Key", UUID.randomUUID().toString()).header("Content-Type", "application/json")
                .timeout(Duration.ofSeconds(10)).POST(HttpRequest.BodyPublishers.ofString("{\"days\":30}")).build();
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
        System.out.printf("%-14s n=%5d at %d rps  p50=%3dms p95=%3dms p99=%3dms max=%4dms  %s  %s%n", name, s.size(), rps,
                pct(s, 50), p95, pct(s, 99), s.getLast(), statuses,
                gateMs == Long.MAX_VALUE ? "(not gated)" : "GATE p95<=" + gateMs + "ms " + (pass ? "PASS" : "FAIL"));
        return pass;
    }

    static long pct(List<Long> sorted, int p) {
        return sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(p / 100.0 * sorted.size()) - 1));
    }
}
