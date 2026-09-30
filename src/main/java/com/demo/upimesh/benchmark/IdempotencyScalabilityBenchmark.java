package com.demo.upimesh.benchmark;

import com.demo.upimesh.UpiMeshApplication;
import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import com.redis.testcontainers.RedisContainer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;
import org.testcontainers.utility.DockerImageName;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.io.BufferedWriter;
import java.io.File;
import java.lang.reflect.Field;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Idempotency Scalability Benchmark:
 * Compares in-memory ConcurrentHashMap vs. real Redis backend under high concurrency
 * (N=50 threads ingesting the exact same packet simultaneously).
 *
 * Parameters:
 * - N = 50 concurrent threads per trial
 * - 30 trials per backend (hashmap vs redis)
 * - 5 warmup iterations per backend
 *
 * Output: benchmark-results/idempotency_scalability_results.csv
 * Columns: backend,trial,claim_latency_ms,settled_count
 */
public class IdempotencyScalabilityBenchmark {

    private static final int N_THREADS = 50;
    private static final int TRIALS = 30;
    private static final int WARMUP_ITERATIONS = 5;

    public static void main(String[] args) throws Exception {
        SpringApplication app = new SpringApplication(UpiMeshApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        ConfigurableApplicationContext ctx = app.run("--spring.main.banner-mode=off");

        RedisContainer redisContainer = null;
        Process nativeRedisProcess = null;
        JedisPool jedisPool = null;

        try {
            BridgeIngestionService bridge = ctx.getBean(BridgeIngestionService.class);
            IdempotencyService hashmapService = ctx.getBean(IdempotencyService.class);
            DemoService demo = ctx.getBean(DemoService.class);
            AccountRepository accounts = ctx.getBean(AccountRepository.class);

            Field idempotencyField = BridgeIngestionService.class.getDeclaredField("idempotency");
            idempotencyField.setAccessible(true);

            // Attempt spinning up Redis via Testcontainers first
            try {
                System.out.println("Initializing Testcontainers RedisContainer...");
                redisContainer = new RedisContainer(DockerImageName.parse("redis:7-alpine"));
                redisContainer.start();
                String host = redisContainer.getHost();
                int port = redisContainer.getFirstMappedPort();
                System.out.println("Testcontainers Redis running on " + host + ":" + port);
                jedisPool = new JedisPool(host, port);
            } catch (Throwable t) {
                System.out.println("Testcontainers could not connect to Docker (" + t.getMessage() + ").");
                System.out.println("Falling back to real native Redis server...");
                String redisExe = findNativeRedisExe();
                System.out.println("Starting native Redis from: " + redisExe);
                ProcessBuilder pb = new ProcessBuilder(redisExe, "--port", "6379", "--save", "", "--appendonly", "no");
                nativeRedisProcess = pb.start();
                waitForRedis("localhost", 6379, 10000);
                System.out.println("Native Redis server ready on localhost:6379");
                jedisPool = new JedisPool("localhost", 6379);
            }

            RedisIdempotencyService redisService = new RedisIdempotencyService(jedisPool, 86400);

            Path outDir = Paths.get("benchmark-results");
            Files.createDirectories(outDir);
            Path csvPath = outDir.resolve("idempotency_scalability_results.csv");

            try (BufferedWriter writer = Files.newBufferedWriter(csvPath)) {
                writer.write("backend,trial,claim_latency_ms,settled_count");
                writer.newLine();

                // 1. ConcurrentHashMap Backend
                System.out.println("\n--- Testing ConcurrentHashMap Idempotency Backend ---");
                idempotencyField.set(bridge, hashmapService);

                // Warmup
                System.out.println("Running JIT warmup for hashmap backend (5 iterations)...");
                for (int w = 0; w < WARMUP_ITERATIONS; w++) {
                    runConcurrentTrial(bridge, hashmapService, demo, accounts);
                }

                // Measured trials
                System.out.println("Running " + TRIALS + " measured trials for hashmap backend...");
                for (int trial = 1; trial <= TRIALS; trial++) {
                    TrialResult r = runConcurrentTrial(bridge, hashmapService, demo, accounts);
                    writer.write(String.format(Locale.US, "hashmap,%d,%.3f,%d", trial, r.latencyMs, r.settledCount));
                    writer.newLine();
                    writer.flush();
                }

                // 2. Redis Backend
                System.out.println("\n--- Testing Redis Idempotency Backend ---");
                idempotencyField.set(bridge, redisService);

                // Warmup
                System.out.println("Running JIT warmup for redis backend (5 iterations)...");
                for (int w = 0; w < WARMUP_ITERATIONS; w++) {
                    runConcurrentTrial(bridge, redisService, demo, accounts);
                }

                // Measured trials
                System.out.println("Running " + TRIALS + " measured trials for redis backend...");
                for (int trial = 1; trial <= TRIALS; trial++) {
                    TrialResult r = runConcurrentTrial(bridge, redisService, demo, accounts);
                    writer.write(String.format(Locale.US, "redis,%d,%.3f,%d", trial, r.latencyMs, r.settledCount));
                    writer.newLine();
                    writer.flush();
                }
            }

            // Restore original service in bridge
            idempotencyField.set(bridge, hashmapService);
            redisService.close();

            System.out.println("\nIdempotencyScalabilityBenchmark finished. Results saved to " + csvPath.toAbsolutePath());
        } finally {
            if (jedisPool != null && !jedisPool.isClosed()) {
                jedisPool.close();
            }
            if (redisContainer != null) {
                try { redisContainer.stop(); } catch (Exception ignored) {}
            }
            if (nativeRedisProcess != null && nativeRedisProcess.isAlive()) {
                nativeRedisProcess.destroyForcibly();
            }
            ctx.close();
        }
    }

    private static TrialResult runConcurrentTrial(BridgeIngestionService bridge,
                                                  IdempotencyService store,
                                                  DemoService demo,
                                                  AccountRepository accounts) throws Exception {
        Account alice = accounts.findById("alice@demo").orElseThrow();
        alice.setBalance(new BigDecimal("1000000.00"));
        alice.setLockedAmount(BigDecimal.ZERO);
        accounts.save(alice);

        store.clear();

        MeshPacket packet = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("5.00"), "1234", 5);

        AtomicInteger settledCount = new AtomicInteger();
        AtomicLong startNanos = new AtomicLong();
        CountDownLatch doneLatch = new CountDownLatch(N_THREADS);
        CyclicBarrier barrier = new CyclicBarrier(N_THREADS, () -> startNanos.set(System.nanoTime()));

        ExecutorService pool = Executors.newFixedThreadPool(N_THREADS);

        try {
            for (int i = 0; i < N_THREADS; i++) {
                final String bridgeId = "bridge-" + i;
                pool.submit(() -> {
                    try {
                        barrier.await();
                        BridgeIngestionService.IngestResult r = bridge.ingest(packet, bridgeId, 1);
                        if ("SETTLED".equals(r.outcome())) {
                            settledCount.incrementAndGet();
                        }
                    } catch (Exception e) {
                        e.printStackTrace();
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            doneLatch.await();
            long endNanos = System.nanoTime();
            double latencyMs = (endNanos - startNanos.get()) / 1_000_000.0;

            if (settledCount.get() != 1) {
                System.err.println("WARNING: settled_count != 1: " + settledCount.get());
            }

            return new TrialResult(latencyMs, settledCount.get());
        } finally {
            pool.shutdown();
        }
    }

    private static void waitForRedis(String host, int port, long timeoutMs) throws InterruptedException {
        long start = System.currentTimeMillis();
        while (System.currentTimeMillis() - start < timeoutMs) {
            try (Jedis j = new Jedis(host, port)) {
                if ("PONG".equalsIgnoreCase(j.ping())) {
                    return;
                }
            } catch (Exception ignored) {
                Thread.sleep(100);
            }
        }
        throw new IllegalStateException("Redis on " + host + ":" + port + " did not become ready within " + timeoutMs + "ms");
    }

    private static String findNativeRedisExe() {
        String userHome = System.getProperty("user.home");
        File wingetBase = new File(userHome, "AppData/Local/Microsoft/WinGet/Packages");
        if (wingetBase.exists()) {
            File[] matches = wingetBase.listFiles((dir, name) -> name.contains("redis"));
            if (matches != null) {
                for (File match : matches) {
                    File found = findFileRecursive(match, "redis-server.exe");
                    if (found != null) {
                        return found.getAbsolutePath();
                    }
                }
            }
        }
        return "redis-server.exe";
    }

    private static File findFileRecursive(File dir, String filename) {
        if (!dir.isDirectory()) return null;
        File[] files = dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isDirectory()) {
                File sub = findFileRecursive(f, filename);
                if (sub != null) return sub;
            } else if (f.getName().equalsIgnoreCase(filename)) {
                return f;
            }
        }
        return null;
    }

    private record TrialResult(double latencyMs, int settledCount) {}
}
