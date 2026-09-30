package com.demo.upimesh.benchmark;

import com.demo.upimesh.crypto.HybridCryptoService;
import com.demo.upimesh.crypto.ServerKeyHolder;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.model.PaymentInstruction;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.UUID;

/**
 * BASELINE-ONLY CLASS — NEVER USED OUTSIDE THIS BENCHMARK.
 *
 * This duplicates DemoService.createPacket() WITHOUT the available-balance check
 * or locked-amount mutation. It serves as an unconstrained baseline control to
 * quantify how many offline double-spend attempts would succeed if balance locking
 * were not implemented.
 */
@Component
public class NoLockBaselineComposer {

    private final HybridCryptoService crypto;
    private final ServerKeyHolder serverKey;

    public NoLockBaselineComposer(HybridCryptoService crypto, ServerKeyHolder serverKey) {
        this.crypto = crypto;
        this.serverKey = serverKey;
    }

    /**
     * Creates a payment packet directly without verifying or reserving available balance.
     */
    public MeshPacket createPacket(String senderVpa, String receiverVpa,
                                   BigDecimal amount, String pin, int ttl) throws Exception {
        // --- BASELINE ONLY: Available balance check and lockedAmount increment omitted ---
        // In protected mode, this would verify available balance and increment lockedAmount.
        // Here, it unconditionally composes and encrypts the payment instruction.

        PaymentInstruction instruction = new PaymentInstruction(
                senderVpa,
                receiverVpa,
                amount,
                sha256Hex(pin),
                UUID.randomUUID().toString(),
                Instant.now().toEpochMilli()
        );

        String ciphertext = crypto.encrypt(instruction, serverKey.getPublicKey());

        MeshPacket packet = new MeshPacket();
        packet.setPacketId(UUID.randomUUID().toString());
        packet.setTtl(ttl);
        packet.setCreatedAt(Instant.now().toEpochMilli());
        packet.setCiphertext(ciphertext);
        return packet;
    }

    private String sha256Hex(String input) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] hash = md.digest(input.getBytes());
        StringBuilder hex = new StringBuilder();
        for (byte b : hash) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }
}
