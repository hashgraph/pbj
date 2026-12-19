// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common;

import static java.util.Objects.requireNonNull;

import edu.umd.cs.findbugs.annotations.NonNull;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

/**
 * The inbound flow-control credit of one call: when the bytes a call receives are returned to the sender's window.
 *
 * <p>A whole message's credit is returned once the application has handled it, so a slow application slows the sender
 * down instead of buffering. The bytes of a message still arriving are credited at once while no whole message waits
 * for the application, as grpc-java does, so a message larger than the window can arrive; while one waits they are
 * held back too, and credited when the application has caught up. So at most about one window of bytes is buffered
 * besides the message being assembled.
 *
 * <p>{@link #received}, {@link #messageAssembled}, {@link #chunkDone} and {@link #discardAll} are called by the
 * transport thread, in that order for each chunk of bytes; {@link #messageHandled} may be called from any thread.
 */
public final class InboundCredit {
    private final IntConsumer credit;

    /** Bytes of the current chunk not yet attributed to a whole message. Transport thread only. */
    private long unattributed;

    /** Bytes of the message being assembled that were already credited. Guarded by this. */
    private long partialCredited;

    /** Bytes of the message being assembled that are held back. Guarded by this. */
    private long partialHeld;

    /** Whole messages whose credit waits for the application. */
    private final AtomicInteger waiting = new AtomicInteger();

    /**
     * Create the credit of one call.
     *
     * @param credit returns credit to the sender's window; may be called on any thread, never with a lock held
     */
    public InboundCredit(@NonNull final IntConsumer credit) {
        this.credit = requireNonNull(credit);
    }

    /**
     * Bytes arrived, before they are given to the deframer.
     *
     * @param bytes the number of bytes
     */
    public void received(final int bytes) {
        unattributed += bytes;
    }

    /**
     * The deframer assembled a whole message from the bytes received. Its credit waits for {@link #messageHandled}.
     *
     * @param wireBytes the message's size, including its prefix
     * @return the credit to pass to {@link #messageHandled}: the message's bytes not already credited
     */
    public int messageAssembled(final int wireBytes) {
        final long credited;
        final long held;
        synchronized (this) {
            credited = partialCredited;
            held = partialHeld;
            partialCredited = 0;
            partialHeld = 0;
        }
        // Bytes from earlier chunks were attributed when those chunks were done.
        unattributed -= wireBytes - credited - held;
        waiting.incrementAndGet();
        return (int) (wireBytes - credited);
    }

    /**
     * The application has handled a message, or it was dropped. Returns its credit, and credits the bytes of the
     * message being assembled if no other message waits.
     *
     * @param owedCredit the value {@link #messageAssembled} returned
     */
    public void messageHandled(final int owedCredit) {
        creditNow(owedCredit);
        if (waiting.decrementAndGet() == 0) {
            releaseHeld();
        }
    }

    /** The deframer took every byte of the chunk. What is left is part of the message being assembled. */
    public void chunkDone() {
        final long partial = unattributed;
        unattributed = 0;
        if (partial > 0) {
            synchronized (this) {
                partialHeld += partial;
            }
        }
        if (waiting.get() == 0) {
            releaseHeld();
        }
    }

    /**
     * The call drops everything not yet handed to the application: the chunk being added, and the message being
     * assembled. Their bytes are credited now. Messages already assembled are credited when handled.
     */
    public void discardAll() {
        long discarded = unattributed;
        unattributed = 0;
        synchronized (this) {
            discarded += partialHeld;
            partialHeld = 0;
            partialCredited = 0;
        }
        creditNow(discarded);
    }

    private void releaseHeld() {
        final long held;
        synchronized (this) {
            held = partialHeld;
            partialHeld = 0;
            partialCredited += held;
        }
        creditNow(held);
    }

    private void creditNow(long bytes) {
        while (bytes > 0) {
            final int chunk = (int) Math.min(bytes, Integer.MAX_VALUE);
            credit.accept(chunk);
            bytes -= chunk;
        }
    }
}
