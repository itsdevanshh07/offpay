package com.demo.upimesh.benchmark;

import com.demo.upimesh.UpiMeshApplication;
import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.PaymentInstruction;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.IdempotencyService;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.UUID;

/**
 * Freshness Boundary Benchmark:
 * Deterministic evaluation of the 24-hour freshness TTL boundary for offline replay protection.
 *
 * Evaluates packets signed at:
 * 1. 23h59m59s old (86399 seconds) -> expected: ACCEPTED
 * 2. 24h00m01s old (86401 seconds) -> expected: REJECTED
 * 3. 24h00m00s old (86400 seconds, the exact boundary) -> expected: ACCEPTED
 *
 * Output: benchmark-results/freshness_boundary_results.csv
 * Columns: age_description,age_seconds,outcome
 */
public class FreshnessBoundaryBenchmark {

    private static final int WARMUP_ITERATIONS = 5;

    public static void main(String[] args) throws Exception {
        SpringApplication app = new SpringApplication(UpiMeshApplication.class);
        app.setWebApplicationType(WebApplicationType.NONE);
        ConfigurableApplicationContext ctx = app.run("--spring.main.banner-mode=off");

        try {
            BridgeIngestionService bridge = ctx.getBean(BridgeIngestionService.class);
            IdempotencyService idempotency = ctx.getBean(IdempotencyService.class);
            AccountRepository accounts = ctx.getBean(AccountRepository.class);
            HybridCryptoService crypto = ctx.getBean(HybridCryptoService.class);
            ServerKeyHolder serverKey = ctx.getBean(ServerKeyHolder.class);

            Path outDir = Paths.get("benchmark-results");
            Files.createDirectories(outDir);
            Path csvPath = outDir.resolve("freshness_boundary_results.csv");

            // Reset balance
            Account alice = accounts.findById("alice@demo").orElseThrow();
            alice.setBalance(new BigDecimal("1000000.00"));
            alice.setLockedAmount(BigDecimal.ZERO);
            accounts.save(alice);

            // JIT warmup (5 iterations)
            System.out.println("Running JIT warmup (5 iterations)...");
            for (int w = 0; w < WARMUP_ITERATIONS; w++) {
                idempotency.clear();
                testAge(10, bridge, crypto, serverKey);
            }
            System.out.println("Warmup complete. Starting deterministic boundary measurements...");

            BoundaryCase[] cases = new BoundaryCase[] {
                    new BoundaryCase("23h59m59s old", 86399L),
                    new BoundaryCase("24h00m01s old", 86401L),
                    new BoundaryCase("24h00m00s old", 86400L)
            };

            try (BufferedWriter writer = Files.newBufferedWriter(csvPath)) {
                writer.write("age_description,age_seconds,outcome");
                writer.newLine();

                for (BoundaryCase bc : cases) {
                    idempotency.clear();
                    String outcome = testAge(bc.ageSeconds, bridge, crypto, serverKey);
                    System.out.println("Tested [" + bc.description + "] (" + bc.ageSeconds + "s) -> " + outcome);
                    writer.write(String.format("%s,%d,%s", bc.description, bc.ageSeconds, outcome));
                    writer.newLine();
                    writer.flush();
                }
            }

            System.out.println("FreshnessBoundaryBenchmark finished. Results saved to " + csvPath.toAbsolutePath());
        } finally {
            ctx.close();
        }
    }

    private static String testAge(long ageSeconds, BridgeIngestionService bridge,
                                  HybridCryptoService crypto, ServerKeyHolder serverKey) throws Exception {
        long now = Instant.now().toEpochMilli();
        long signedAt = now - (ageSeconds * 1000L);

        PaymentInstruction instruction = new PaymentInstruction(
                "alice@demo",
                "bob@demo",
                new BigDecimal("1.00"),
                "1234",
                UUID.randomUUID().toString(),
                signedAt
        );

        String ciphertext = crypto.encrypt(instruction, serverKey.getPublicKey());

        MeshPacket packet = new MeshPacket();
        packet.setPacketId(UUID.randomUUID().toString());
        packet.setTtl(5);
        packet.setCreatedAt(signedAt);
        packet.setCiphertext(ciphertext);

        BridgeIngestionService.IngestResult result = bridge.ingest(packet, "bridge-boundary-test", 1);
        if ("SETTLED".equals(result.outcome())) {
            return "ACCEPTED";
        } else {
            return "REJECTED";
        }
    }

    private record BoundaryCase(String description, long ageSeconds) {}
}
