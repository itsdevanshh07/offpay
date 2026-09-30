package com.demo.upimesh.benchmark;

import com.demo.upimesh.UpiMeshApplication;
import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.service.DemoService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Double Spend Benchmark:
 * Measures offline double-spending prevention via local balance locking.
 *
 * For K in {2, 5, 10}:
 * - Resets a test account to ₹500.00.
 * - Attempts to compose K offline payments of ₹500.00 each in sequence before settlement.
 * - Evaluates both 'locked' mode (standard DemoService with balance reservation) and
 *   'baseline' mode (NoLockBaselineComposer with checks omitted).
 *
 * Output: benchmark-results/doublespend_results.csv
 * Columns: K,trial,mode(locked/baseline),composed_count,rejected_count
 */
public class DoubleSpendBenchmark {

    private static final int[] K_VALUES = {2, 5, 10};
    private static final int TRIALS_PER_K = 30;
    private static final int WARMUP_ITERATIONS = 5;
    private static final BigDecimal INITIAL_BALANCE = new BigDecimal("500.00");
    private static final BigDecimal PAYMENT_AMOUNT = new BigDecimal("500.00");

    public static void main(String[] args) throws Exception {
        SpringApplication app = new SpringApplication(UpiMeshApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        ConfigurableApplicationContext ctx = app.run("--spring.main.banner-mode=off");

        try {
            DemoService demo = ctx.getBean(DemoService.class);
            AccountRepository accounts = ctx.getBean(AccountRepository.class);
            HybridCryptoService crypto = ctx.getBean(HybridCryptoService.class);
            ServerKeyHolder serverKey = ctx.getBean(ServerKeyHolder.class);
            NoLockBaselineComposer baseline = new NoLockBaselineComposer(crypto, serverKey);

            Path outDir = Paths.get("benchmark-results");
            Files.createDirectories(outDir);
            Path csvPath = outDir.resolve("doublespend_results.csv");

            // JIT warmup (5 iterations each)
            System.out.println("Running JIT warmup (5 iterations)...");
            for (int w = 0; w < WARMUP_ITERATIONS; w++) {
                runPass(5, "locked", demo, baseline, accounts);
                runPass(5, "baseline", demo, baseline, accounts);
            }
            System.out.println("Warmup complete. Starting measured runs...");

            try (BufferedWriter writer = Files.newBufferedWriter(csvPath)) {
                writer.write("K,trial,mode(locked/baseline),composed_count,rejected_count");
                writer.newLine();

                for (int K : K_VALUES) {
                    System.out.println("Running locked mode for K = " + K + " (" + TRIALS_PER_K + " trials)...");
                    for (int trial = 1; trial <= TRIALS_PER_K; trial++) {
                        TrialResult result = runPass(K, "locked", demo, baseline, accounts);
                        writer.write(String.format("%d,%d,locked,%d,%d",
                                K, trial, result.composedCount, result.rejectedCount));
                        writer.newLine();
                        writer.flush();
                    }

                    System.out.println("Running baseline mode for K = " + K + " (" + TRIALS_PER_K + " trials)...");
                    for (int trial = 1; trial <= TRIALS_PER_K; trial++) {
                        TrialResult result = runPass(K, "baseline", demo, baseline, accounts);
                        writer.write(String.format("%d,%d,baseline,%d,%d",
                                K, trial, result.composedCount, result.rejectedCount));
                        writer.newLine();
                        writer.flush();
                    }
                }
            }

            System.out.println("DoubleSpendBenchmark finished. Results saved to " + csvPath.toAbsolutePath());
        } finally {
            ctx.close();
        }
    }

    private static TrialResult runPass(int k, String mode, DemoService demo,
                                       NoLockBaselineComposer baseline,
                                       AccountRepository accounts) throws Exception {
        // Reset test account dave@demo to exactly ₹500.00 with 0 locked
        Account dave = accounts.findById("dave@demo").orElseThrow();
        dave.setBalance(INITIAL_BALANCE);
        dave.setLockedAmount(BigDecimal.ZERO);
        accounts.save(dave);

        int composedCount = 0;
        int rejectedCount = 0;

        for (int i = 0; i < k; i++) {
            try {
                if ("locked".equals(mode)) {
                    demo.createPacket("dave@demo", "bob@demo", PAYMENT_AMOUNT, "1234", 5);
                } else {
                    baseline.createPacket("dave@demo", "bob@demo", PAYMENT_AMOUNT, "1234", 5);
                }
                composedCount++;
            } catch (IllegalStateException e) {
                rejectedCount++;
            }
        }

        return new TrialResult(composedCount, rejectedCount);
    }

    private record TrialResult(int composedCount, int rejectedCount) {}
}
