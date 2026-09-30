package com.demo.upimesh.benchmark;

import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.model.PaymentInstruction;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.security.interfaces.RSAKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.*;

/**
 * Crypto Overhead Benchmark:
 * Measures execution latency of hybrid encryption (AES-256-GCM + RSA-OAEP) and
 * decryption across varying payload sizes and RSA key lengths.
 *
 * Parameters:
 * - payload_size_bytes in {256, 512, 1024, 2048}
 * - rsa_key_bits in {2048, 3072}
 * - 1000 trials per combination (8,000 total measured trials)
 * - 1000 warmup iterations per configuration BEFORE any measurement begins
 * - Randomized execution order across configurations to eliminate JIT compilation ordering bias
 *
 * Output: benchmark-results/crypto_overhead_results.csv
 * Columns: payload_size_bytes,rsa_key_bits,trial,encrypt_ms,decrypt_ms
 */
public class CryptoOverheadBenchmark {

    private static final int[] PAYLOAD_SIZES = {256, 512, 1024, 2048};
    private static final int[] RSA_KEY_BITS = {2048, 3072};
    private static final int TRIALS = 1000;
    private static final int WARMUP_ITERATIONS = 1000;

    public record Config(int payloadSize, int keyBits) {}

    public record TrialResult(int payloadSize, int keyBits, int trial, double encryptMs, double decryptMs) {}

    public static void main(String[] args) throws Exception {
        Path outDir = Paths.get("benchmark-results");
        Files.createDirectories(outDir);
        Path csvPath = outDir.resolve("crypto_overhead_results.csv");

        ObjectMapper mapper = new ObjectMapper();

        System.out.println("Generating RSA key pairs (2048-bit and 3072-bit)...");
        KeyPair kp2048 = generateRsaKeyPair(2048);
        KeyPair kp3072 = generateRsaKeyPair(3072);

        BenchmarkHybridCryptoService crypto = new BenchmarkHybridCryptoService(kp2048);

        // Pre-create and calibrate all samples
        Map<Integer, PaddedPaymentInstruction> sampleMap = new HashMap<>();
        for (int payloadSize : PAYLOAD_SIZES) {
            PaddedPaymentInstruction sample = createPaddedInstruction(payloadSize, mapper);
            byte[] serialized = mapper.writeValueAsBytes(sample);
            if (serialized.length != payloadSize) {
                throw new IllegalStateException("Payload size mismatch: expected "
                        + payloadSize + " but got " + serialized.length);
            }
            sampleMap.put(payloadSize, sample);
        }

        // Build list of configurations
        List<Config> configs = new ArrayList<>();
        for (int payloadSize : PAYLOAD_SIZES) {
            for (int keyBits : RSA_KEY_BITS) {
                configs.add(new Config(payloadSize, keyBits));
            }
        }

        // Comprehensive JIT warmup: 1000 iterations for each configuration before any measurement begins
        System.out.println("Starting extensive JIT warmup (1000 iterations per configuration)...");
        for (Config cfg : configs) {
            KeyPair kp = (cfg.keyBits == 2048) ? kp2048 : kp3072;
            crypto.setKeyPair(kp);
            PaddedPaymentInstruction sample = sampleMap.get(cfg.payloadSize);
            for (int w = 0; w < WARMUP_ITERATIONS; w++) {
                String ct = crypto.encrypt(sample, kp.getPublic());
                PaymentInstruction dec = crypto.decrypt(ct);
                if (dec == null) throw new IllegalStateException("Warmup decryption returned null");
            }
        }
        System.out.println("JIT warmup complete across all configurations.");

        // Randomize the order of configurations to eliminate residual JIT compilation order bias
        Collections.shuffle(configs, new Random(System.nanoTime()));
        System.out.println("Randomized configuration execution order:");
        for (int i = 0; i < configs.size(); i++) {
            Config c = configs.get(i);
            System.out.println(String.format("  [%d] size=%dB, key=%d-bit", i + 1, c.payloadSize, c.keyBits));
        }

        List<TrialResult> allResults = new ArrayList<>(configs.size() * TRIALS);

        // Run measured trials in the randomized order
        for (Config cfg : configs) {
            KeyPair kp = (cfg.keyBits == 2048) ? kp2048 : kp3072;
            crypto.setKeyPair(kp);
            PaddedPaymentInstruction sample = sampleMap.get(cfg.payloadSize);

            System.out.println(String.format("Running %d trials for size=%dB, key=%d-bit...",
                    TRIALS, cfg.payloadSize, cfg.keyBits));

            for (int trial = 1; trial <= TRIALS; trial++) {
                long t0 = System.nanoTime();
                String ciphertext = crypto.encrypt(sample, kp.getPublic());
                long t1 = System.nanoTime();
                double encryptMs = (t1 - t0) / 1_000_000.0;

                long t2 = System.nanoTime();
                PaymentInstruction decrypted = crypto.decrypt(ciphertext);
                long t3 = System.nanoTime();
                double decryptMs = (t3 - t2) / 1_000_000.0;

                if (decrypted == null) {
                    throw new IllegalStateException("Decryption failed at trial " + trial);
                }

                allResults.add(new TrialResult(cfg.payloadSize, cfg.keyBits, trial, encryptMs, decryptMs));
            }
        }

        // Sort results canonical by payload_size, keyBits, trial for deterministic CSV reporting
        allResults.sort(Comparator
                .comparingInt(TrialResult::payloadSize)
                .thenComparingInt(TrialResult::keyBits)
                .thenComparingInt(TrialResult::trial));

        // Write output CSV
        try (BufferedWriter writer = Files.newBufferedWriter(csvPath)) {
            writer.write("payload_size_bytes,rsa_key_bits,trial,encrypt_ms,decrypt_ms");
            writer.newLine();

            for (TrialResult r : allResults) {
                writer.write(String.format(Locale.US, "%d,%d,%d,%.4f,%.4f",
                        r.payloadSize, r.keyBits, r.trial, r.encryptMs, r.decryptMs));
                writer.newLine();
            }
        }

        System.out.println("CryptoOverheadBenchmark finished. Results saved to " + csvPath.toAbsolutePath());

        // Compute and print summary statistics for validation
        System.out.println("\nSummary Statistics (Mean Latency):");
        System.out.println("------------------------------------------------------------------");
        System.out.println(String.format("%-18s %-14s %-16s %-16s",
                "Payload (bytes)", "RSA Key (bits)", "Mean Encrypt (ms)", "Mean Decrypt (ms)"));
        System.out.println("------------------------------------------------------------------");

        for (int size : PAYLOAD_SIZES) {
            for (int key : RSA_KEY_BITS) {
                double totalEnc = 0;
                double totalDec = 0;
                int count = 0;
                for (TrialResult r : allResults) {
                    if (r.payloadSize == size && r.keyBits == key) {
                        totalEnc += r.encryptMs;
                        totalDec += r.decryptMs;
                        count++;
                    }
                }
                double meanEnc = totalEnc / count;
                double meanDec = totalDec / count;
                System.out.println(String.format(Locale.US, "%-18d %-14d %-16.4f %-16.4f",
                        size, key, meanEnc, meanDec));
            }
        }
        System.out.println("------------------------------------------------------------------");
    }

    private static KeyPair generateRsaKeyPair(int keyBits) throws Exception {
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(keyBits);
        return gen.generateKeyPair();
    }

    private static PaddedPaymentInstruction createPaddedInstruction(int targetBytes, ObjectMapper mapper) throws Exception {
        PaddedPaymentInstruction inst = new PaddedPaymentInstruction(
                "alice@demo",
                "bob@demo",
                new BigDecimal("123.45"),
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                "00000000-0000-0000-0000-000000000000",
                1700000000000L,
                ""
        );

        byte[] baseBytes = mapper.writeValueAsBytes(inst);
        int diff = targetBytes - baseBytes.length;
        if (diff < 0) {
            throw new IllegalArgumentException("Target size " + targetBytes + " is smaller than base size " + baseBytes.length);
        }

        StringBuilder sb = new StringBuilder(diff);
        for (int i = 0; i < diff; i++) {
            sb.append('x');
        }
        inst.setDummy(sb.toString());

        byte[] current = mapper.writeValueAsBytes(inst);
        while (current.length < targetBytes) {
            inst.setDummy(inst.getDummy() + "x");
            current = mapper.writeValueAsBytes(inst);
        }
        while (current.length > targetBytes && !inst.getDummy().isEmpty()) {
            inst.setDummy(inst.getDummy().substring(0, inst.getDummy().length() - 1));
            current = mapper.writeValueAsBytes(inst);
        }

        return inst;
    }

    public static class PaddedPaymentInstruction extends PaymentInstruction {
        @JsonProperty("dummy")
        private String dummy;

        public PaddedPaymentInstruction() {}

        public PaddedPaymentInstruction(String senderVpa, String receiverVpa, BigDecimal amount,
                                        String pinHash, String nonce, Long signedAt, String dummy) {
            super(senderVpa, receiverVpa, amount, pinHash, nonce, signedAt);
            this.dummy = dummy;
        }

        public String getDummy() { return dummy; }
        public void setDummy(String dummy) { this.dummy = dummy; }
    }

    public static class BenchmarkHybridCryptoService extends HybridCryptoService {
        private final ObjectMapper customJson;
        private KeyPair currentKeyPair;

        public BenchmarkHybridCryptoService(KeyPair keyPair) {
            this.currentKeyPair = keyPair;
            this.customJson = new ObjectMapper();
            this.customJson.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
        }

        public void setKeyPair(KeyPair keyPair) {
            this.currentKeyPair = keyPair;
        }

        @Override
        public String encrypt(PaymentInstruction instruction, PublicKey serverPublicKey) throws Exception {
            return super.encrypt(instruction, serverPublicKey);
        }

        @Override
        public PaymentInstruction decrypt(String base64Ciphertext) throws Exception {
            int rsaKeyBits = ((RSAKey) currentKeyPair.getPrivate()).getModulus().bitLength();
            int rsaEncryptedKeyBytes = rsaKeyBits / 8; // 256 for 2048-bit, 384 for 3072-bit

            byte[] all = Base64.getDecoder().decode(base64Ciphertext);
            if (all.length < rsaEncryptedKeyBytes + 12 + 16) {
                throw new IllegalArgumentException("Ciphertext too short");
            }

            byte[] encryptedAesKey = new byte[rsaEncryptedKeyBytes];
            byte[] iv = new byte[12];
            byte[] aesCiphertext = new byte[all.length - rsaEncryptedKeyBytes - 12];

            ByteBuffer buf = ByteBuffer.wrap(all);
            buf.get(encryptedAesKey);
            buf.get(iv);
            buf.get(aesCiphertext);

            Cipher rsa = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
            OAEPParameterSpec oaep = new OAEPParameterSpec(
                    "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
            rsa.init(Cipher.DECRYPT_MODE, currentKeyPair.getPrivate(), oaep);
            byte[] aesKeyBytes = rsa.doFinal(encryptedAesKey);
            SecretKey aesKey = new SecretKeySpec(aesKeyBytes, "AES");

            Cipher aes = Cipher.getInstance("AES/GCM/NoPadding");
            aes.init(Cipher.DECRYPT_MODE, aesKey, new GCMParameterSpec(128, iv));
            byte[] plaintext = aes.doFinal(aesCiphertext);

            return customJson.readValue(plaintext, PaymentInstruction.class);
        }
    }
}
