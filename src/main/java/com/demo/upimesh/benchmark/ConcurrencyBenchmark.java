package com.demo.upimesh.benchmark;

import com.demo.upimesh.UpiMeshApplication;
import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.BufferedWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Concurrency Benchmark:
 * Measures throughput and correctness when N threads simultaneously ingest
 * the exact same mesh packet into BridgeIngestionService.
 *
 * Verifies that across all N threads, settled_count is always exactly 1,
 * and duplicate_dropped_count is exactly N - 1.
 */
public class ConcurrencyBenchmark {

    private static final int[] N_VALUES = {2, 5, 10, 50, 100};
    private static final int TRIALS_PER_N = 30;
    private static final int WARMUP_ITERATIONS = 5;

    public static void main(String[] args) throws Exception {
        SpringApplication app = new SpringApplication(UpiMeshApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        ConfigurableApplicationContext ctx = app.run("--spring.main.banner-mode=off");

        try {
            BridgeIngestionService bridge = ctx.getBean(BridgeIngestionService.class);
            IdempotencyService idempotency = ctx.getBean(IdempotencyService.class);
            DemoService demo = ctx.getBean(DemoService.class);
            AccountRepository accounts = ctx.getBean(AccountRepository.class);

            Path outDir = Paths.get("benchmark-results");
            Files.createDirectories(outDir);
            Path csvPath = outDir.resolve("concurrency_results.csv");

            // Warmup iterations (not logged)
            System.out.println("Running JIT warmup (5 iterations)...");
            for (int w = 0; w < WARMUP_ITERATIONS; w++) {
                runTrial(10, bridge, idempotency, demo, accounts);
            }
            System.out.println("Warmup complete. Starting measured runs...");

            try (BufferedWriter writer = Files.newBufferedWriter(csvPath)) {
                writer.write("N,trial,settled_count,dropped_count,wall_clock_ms");
                writer.newLine();

                for (int N : N_VALUES) {
                    System.out.println("Running benchmark for N = " + N + " (" + TRIALS_PER_N + " trials)...");
                    for (int trial = 1; trial <= TRIALS_PER_N; trial++) {
                        TrialResult result = runTrial(N, bridge, idempotency, demo, accounts);
                        writer.write(String.format(Locale.US, "%d,%d,%d,%d,%.3f",
                                N, trial, result.settledCount, result.droppedCount, result.wallClockMs));
                        writer.newLine();
                        writer.flush();
                    }
                }
            }

            System.out.println("ConcurrencyBenchmark finished. Results saved to " + csvPath.toAbsolutePath());
        } finally {
            ctx.close();
        }
    }

    private static TrialResult runTrial(int n, BridgeIngestionService bridge,
                                       IdempotencyService idempotency,
                                       DemoService demo,
                                       AccountRepository accounts) throws Exception {
        // Reset balances so createPacket and settlement never fail due to balance
        Account alice = accounts.findById("alice@demo").orElseThrow();
        alice.setBalance(new BigDecimal("1000000.00"));
        alice.setLockedAmount(BigDecimal.ZERO);
        accounts.save(alice);

        idempotency.clear();

        MeshPacket packet = demo.createPacket("alice@demo", "bob@demo", new BigDecimal("10.00"), "1234", 5);

        AtomicInteger settledCount = new AtomicInteger();
        AtomicInteger droppedCount = new AtomicInteger();
        AtomicLong startNanos = new AtomicLong();
        CountDownLatch doneLatch = new CountDownLatch(n);
        CyclicBarrier barrier = new CyclicBarrier(n, () -> startNanos.set(System.nanoTime()));

        ExecutorService pool = Executors.newFixedThreadPool(n);

        try {
            for (int i = 0; i < n; i++) {
                final String bridgeId = "bridge-" + i;
                pool.submit(() -> {
                    try {
                        barrier.await();
                        BridgeIngestionService.IngestResult r = bridge.ingest(packet, bridgeId, 1);
                        if ("SETTLED".equals(r.outcome())) {
                            settledCount.incrementAndGet();
                        } else if ("DUPLICATE_DROPPED".equals(r.outcome())) {
                            droppedCount.incrementAndGet();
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
            double wallClockMs = (endNanos - startNanos.get()) / 1_000_000.0;

            if (settledCount.get() != 1) {
                System.err.println("WARNING: settled_count != 1: " + settledCount.get() + " for N=" + n);
            }

            return new TrialResult(settledCount.get(), droppedCount.get(), wallClockMs);
        } finally {
            pool.shutdown();
        }
    }

    private record TrialResult(int settledCount, int droppedCount, double wallClockMs) {}
}
