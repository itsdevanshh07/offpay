package com.demo.upimesh;

import com.demo.upimesh.model.Account;
import com.demo.upimesh.model.AccountRepository;
import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.BridgeIngestionService;
import com.demo.upimesh.service.DemoService;
import com.demo.upimesh.service.IdempotencyService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest
class BalanceLockTest {

    @Autowired private DemoService demoService;
    @Autowired private BridgeIngestionService bridge;
    @Autowired private IdempotencyService idempotency;
    @Autowired private AccountRepository accounts;

    @BeforeEach
    void setUp() {
        idempotency.clear();
        Account dave = accounts.findById("dave@demo").orElse(null);
        if (dave != null) {
            dave.setBalance(new BigDecimal("500.00"));
            dave.setLockedAmount(BigDecimal.ZERO);
            accounts.save(dave);
        }
    }

    @Test
    void doubleSpendingPreventedByBalanceLock() throws Exception {
        // Reuse seeded account dave@demo with known balance (₹500.00)
        Account dave = accounts.findById("dave@demo").orElseThrow();
        assertEquals(0, new BigDecimal("500.00").compareTo(dave.getBalance()));
        assertEquals(0, BigDecimal.ZERO.compareTo(dave.getLockedAmount()));

        // Call createPacket() once for an amount consuming the full available balance
        MeshPacket packet1 = demoService.createPacket(
                "dave@demo", "bob@demo", new BigDecimal("500.00"), "1234", 5);
        assertNotNull(packet1);

        // Assert lockedAmount increases accordingly
        Account daveAfterFirst = accounts.findById("dave@demo").orElseThrow();
        assertEquals(0, new BigDecimal("500.00").compareTo(daveAfterFirst.getLockedAmount()));

        // Call createPacket() a second time for any positive amount before the first packet settles
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> {
            demoService.createPacket("dave@demo", "bob@demo", new BigDecimal("1.00"), "1234", 5);
        });

        assertEquals(
                "Insufficient available balance — funds already locked in a pending offline payment",
                ex.getMessage());
    }

    @Test
    void settlementReleasesBalanceLock() throws Exception {
        Account dave = accounts.findById("dave@demo").orElseThrow();
        BigDecimal startingBalance = dave.getBalance();

        // Lock ₹200.00 out of ₹500.00
        MeshPacket packet = demoService.createPacket(
                "dave@demo", "bob@demo", new BigDecimal("200.00"), "1234", 5);
        assertNotNull(packet);

        Account daveLocked = accounts.findById("dave@demo").orElseThrow();
        assertEquals(0, new BigDecimal("200.00").compareTo(daveLocked.getLockedAmount()));

        // Ingest and settle via bridge
        BridgeIngestionService.IngestResult result = bridge.ingest(packet, "bridge-test", 1);
        assertEquals("SETTLED", result.outcome());

        // Assert lock is released and balance debited
        Account daveSettled = accounts.findById("dave@demo").orElseThrow();
        assertEquals(0, BigDecimal.ZERO.compareTo(daveSettled.getLockedAmount()), "Lock should be released on settlement");
        assertEquals(0, startingBalance.subtract(new BigDecimal("200.00")).compareTo(daveSettled.getBalance()));
    }
}
