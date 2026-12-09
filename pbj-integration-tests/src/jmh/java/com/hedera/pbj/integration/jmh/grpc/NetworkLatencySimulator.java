// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.integration.jmh.grpc;

import com.hedera.pbj.grpc.client.helidon.PbjGrpcCall;
import com.hedera.pbj.grpc.client.helidon.PbjGrpcNetworkBytesInspector;
import com.hedera.pbj.runtime.io.buffer.Bytes;

/**
 * Simulate network latency based on the actual amount of user data being sent/received over a network.
 * Note: with 1Gbps, we get 8ns per byte. So to test higher speeds, we should switch to floating point math.
 * A very fast network would make any compression look bad because we'll waste CPU time on the compression
 * instead of leveraging the fast network.
 * A slow network would show that compression may be useful sometimes. Specifically, for larger, compressible
 * payloads. Smaller payloads (<8K) never benefit from compression.
 * <p>
 * The network latency simulator uses the PbjGrpcNetworkBytesInspector feature of the PbjGrpcCall, which is
 * a static entity, meaning that it affects any and all PbjGrpcCall objects in the same JVM. This is by design
 * for performance reasons. However, users of this Simulator should be aware of this and not try to use it
 * from multiple threads with different latency parameters at once.
 * <p>
 * Only the Helidon client has this hook, so the simulation slows down Helidon trials only. The gRPC benchmarks
 * therefore run without it by default, so the Helidon and Netty transports are measured alike. Set the system
 * property {@value #SPEED_PROPERTY} to a speed in Mbps (for example {@code -Dpbj.bench.networkMbps=1000}) to turn it
 * on for Helidon-only runs, such as comparing compression algorithms; Netty trials then refuse to run.
 */
public class NetworkLatencySimulator {
    /** The system property with the simulated network speed in Mbps; unset or 0 for no simulation. */
    public static final String SPEED_PROPERTY = "pbj.bench.networkMbps";

    private static volatile boolean enabled;

    /**
     * Install the simulator if {@value #SPEED_PROPERTY} is set to a positive speed.
     *
     * @param printSizes if true, print a few sent/received sizes for debugging/additional information
     */
    public static void simulateIfConfigured(final boolean printSizes) {
        final long speed = Long.getLong(SPEED_PROPERTY, 0);
        if (speed > 0) {
            simulate(speed, printSizes);
        }
    }

    /**
     * Check whether the simulator is installed.
     *
     * @return true if network latency is simulated (for the Helidon client only)
     */
    public static boolean isEnabled() {
        return enabled;
    }
    // ms 1e-3, us 1e-6, ns 1e-9:
    private static final long NANOS_IN_MILLI = 1_000_000L;

    /**
     * Install the NetworkLatencySimulator as a PbjGrpcNetworkBytesInspector in PbjGrpcCall.
     * @param networkSpeedMbitPerSecond the speed in Mbps, e.g. 1_000 for 1Gbps network
     * @param printSizes if true, print a few sent/received sizes for debugging/additional information
     */
    public static void simulate(final long networkSpeedMbitPerSecond, final boolean printSizes) {
        // mbit->mbyte = /8:
        final long nanosPerByte = 1_000_000_000L * 8 / (networkSpeedMbitPerSecond * 1_000_000L);
        enabled = true;
        PbjGrpcCall.setNetworkBytesInspector(new PbjGrpcNetworkBytesInspector() {
            // max number of sizes to print if enabled:
            int counter = 4;

            private void sleep(long bytes) {
                final long nanos = nanosPerByte * bytes;
                final long deadline = System.nanoTime() + nanos;
                while (System.nanoTime() < deadline) {
                    Thread.onSpinWait();
                }
            }

            @Override
            public void sent(Bytes bytes) {
                if (printSizes && counter-- >= 0) {
                    System.err.println("sent: " + bytes.length() + " bytes");
                }
                sleep(bytes.length());
            }

            @Override
            public void received(Bytes bytes) {
                if (printSizes && counter-- >= 0) {
                    System.err.println("received: " + bytes.length() + " bytes");
                }
                sleep(bytes.length());
            }
        });
    }
}
