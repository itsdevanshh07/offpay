package com.demo.upimesh.benchmark;

import com.demo.upimesh.model.MeshPacket;
import com.demo.upimesh.service.MeshSimulatorService;
import com.demo.upimesh.service.VirtualDevice;

import java.io.BufferedWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.util.*;

/**
 * Mesh Convergence Benchmark:
 * Measures the number of gossip rounds required for a newly injected payment packet
 * to diffuse across a mesh network until 100% saturation (every device holds the packet),
 * under varying network scales and contact probabilities.
 *
 * Parameters:
 * - device_count in {10, 50, 100, 500}
 * - contact_probability in {0.1, 0.3, 0.6, 1.0}
 * - 20 trials per combination
 * - 5 warmup iterations
 *
 * Output: benchmark-results/mesh_convergence_results.csv
 * Columns: device_count,contact_probability,trial,rounds_to_saturation
 */
public class MeshConvergenceBenchmark {

    private static final int[] DEVICE_COUNTS = {10, 50, 100, 500};
    private static final double[] CONTACT_PROBABILITIES = {0.1, 0.3, 0.6, 1.0};
    private static final int TRIALS_PER_COMBINATION = 20;
    private static final int WARMUP_ITERATIONS = 5;

    public static void main(String[] args) throws Exception {
        Path outDir = Paths.get("benchmark-results");
        Files.createDirectories(outDir);
        Path csvPath = outDir.resolve("mesh_convergence_results.csv");

        Random rng = new Random(42);

        // JIT warmup (5 iterations)
        System.out.println("Running JIT warmup (5 iterations)...");
        for (int w = 0; w < WARMUP_ITERATIONS; w++) {
            runTrial(20, 0.5, rng);
        }
        System.out.println("Warmup complete. Starting measured runs...");

        try (BufferedWriter writer = Files.newBufferedWriter(csvPath)) {
            writer.write("device_count,contact_probability,trial,rounds_to_saturation");
            writer.newLine();

            for (int count : DEVICE_COUNTS) {
                for (double p : CONTACT_PROBABILITIES) {
                    System.out.println(String.format(Locale.US,
                            "Running benchmark for device_count = %d, contact_probability = %.1f (%d trials)...",
                            count, p, TRIALS_PER_COMBINATION));
                    for (int trial = 1; trial <= TRIALS_PER_COMBINATION; trial++) {
                        int rounds = runTrial(count, p, rng);
                        writer.write(String.format(Locale.US, "%d,%.1f,%d,%d", count, p, trial, rounds));
                        writer.newLine();
                        writer.flush();
                    }
                }
            }
        }

        System.out.println("MeshConvergenceBenchmark finished. Results saved to " + csvPath.toAbsolutePath());
    }

    private static int runTrial(int deviceCount, double contactProbability, Random rng) {
        PartialConnectivityMeshSimulator mesh = new PartialConnectivityMeshSimulator(deviceCount, contactProbability, rng);

        MeshPacket packet = new MeshPacket();
        String packetId = UUID.randomUUID().toString();
        packet.setPacketId(packetId);
        packet.setTtl(1000);
        packet.setCreatedAt(Instant.now().toEpochMilli());
        packet.setCiphertext("payload-" + packetId);

        mesh.inject("phone-0", packet);

        int rounds = 0;
        while (true) {
            boolean allHold = true;
            for (VirtualDevice d : mesh.getDevices()) {
                if (!d.holds(packetId)) {
                    allHold = false;
                    break;
                }
            }
            if (allHold) {
                break;
            }
            mesh.gossipOnce();
            rounds++;
        }

        return rounds;
    }

    /**
     * Benchmark-local subclass of MeshSimulatorService that models partial connectivity.
     * In each round, every pair of devices is independently determined to be in range
     * with probability p.
     */
    public static class PartialConnectivityMeshSimulator extends MeshSimulatorService {
        private final double contactProbability;
        private final Random rng;
        private final List<VirtualDevice> localDevices;

        public PartialConnectivityMeshSimulator(int deviceCount, double contactProbability, Random rng) {
            this.contactProbability = contactProbability;
            this.rng = rng;
            this.localDevices = new ArrayList<>(deviceCount);
            for (int i = 0; i < deviceCount; i++) {
                localDevices.add(new VirtualDevice("phone-" + i, false));
            }
        }

        @Override
        public Collection<VirtualDevice> getDevices() {
            return localDevices;
        }

        @Override
        public VirtualDevice getDevice(String id) {
            for (VirtualDevice d : localDevices) {
                if (d.getDeviceId().equals(id)) return d;
            }
            return null;
        }

        @Override
        public void inject(String senderDeviceId, MeshPacket packet) {
            VirtualDevice dev = getDevice(senderDeviceId);
            if (dev != null) {
                dev.hold(packet);
            }
        }

        @Override
        public GossipResult gossipOnce() {
            int n = localDevices.size();
            Map<String, List<MeshPacket>> snapshot = new HashMap<>();
            boolean[] hasPacket = new boolean[n];
            for (int i = 0; i < n; i++) {
                VirtualDevice d = localDevices.get(i);
                List<MeshPacket> held = new ArrayList<>(d.getHeldPackets());
                snapshot.put(d.getDeviceId(), held);
                hasPacket[i] = !held.isEmpty();
            }

            int transfers = 0;
            for (int i = 0; i < n; i++) {
                VirtualDevice src = localDevices.get(i);
                List<MeshPacket> srcPkts = snapshot.get(src.getDeviceId());

                for (int j = i + 1; j < n; j++) {
                    VirtualDevice dst = localDevices.get(j);
                    List<MeshPacket> dstPkts = snapshot.get(dst.getDeviceId());

                    if (rng.nextDouble() < contactProbability) {
                        // Devices i and j are in range this round
                        if (hasPacket[i]) {
                            for (MeshPacket pkt : srcPkts) {
                                if (pkt.getTtl() > 0 && !dst.holds(pkt.getPacketId())) {
                                    MeshPacket copy = new MeshPacket();
                                    copy.setPacketId(pkt.getPacketId());
                                    copy.setTtl(pkt.getTtl() - 1);
                                    copy.setCreatedAt(pkt.getCreatedAt());
                                    copy.setCiphertext(pkt.getCiphertext());
                                    dst.hold(copy);
                                    transfers++;
                                }
                            }
                        }
                        if (hasPacket[j]) {
                            for (MeshPacket pkt : dstPkts) {
                                if (pkt.getTtl() > 0 && !src.holds(pkt.getPacketId())) {
                                    MeshPacket copy = new MeshPacket();
                                    copy.setPacketId(pkt.getPacketId());
                                    copy.setTtl(pkt.getTtl() - 1);
                                    copy.setCreatedAt(pkt.getCreatedAt());
                                    copy.setCiphertext(pkt.getCiphertext());
                                    src.hold(copy);
                                    transfers++;
                                }
                            }
                        }
                    }
                }
            }

            return new GossipResult(transfers, Collections.emptyMap());
        }
    }
}
