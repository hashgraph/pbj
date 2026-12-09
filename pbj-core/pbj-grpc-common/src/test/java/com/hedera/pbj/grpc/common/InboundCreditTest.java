// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class InboundCreditTest {
    private final List<Integer> credited = new CopyOnWriteArrayList<>();
    private final InboundCredit credit = new InboundCredit(credited::add);

    private int total() {
        return credited.stream().mapToInt(Integer::intValue).sum();
    }

    @Test
    void wholeMessageIsCreditedOnceHandled() {
        credit.received(10);
        final int owed = credit.messageAssembled(10);
        credit.chunkDone();
        assertThat(owed).isEqualTo(10);
        assertThat(total()).isZero();

        credit.messageHandled(owed);
        assertThat(total()).isEqualTo(10);
    }

    @Test
    void partialMessageIsCreditedAtOnceWhileNothingWaits() {
        // A message larger than the flow-control window must be able to arrive.
        credit.received(4);
        credit.chunkDone();
        assertThat(total()).isEqualTo(4);
        credit.received(4);
        credit.chunkDone();
        assertThat(total()).isEqualTo(8);

        credit.received(2);
        final int owed = credit.messageAssembled(10);
        credit.chunkDone();
        assertThat(owed).isEqualTo(2);
        credit.messageHandled(owed);
        assertThat(total()).isEqualTo(10);
    }

    @Test
    void partialMessageIsHeldWhileAMessageWaitsForTheApplication() {
        // One whole message and the start of the next arrive while the application is busy: nothing is credited.
        credit.received(14);
        final int first = credit.messageAssembled(10);
        credit.chunkDone();
        assertThat(total()).isZero();
        credit.received(3);
        credit.chunkDone();
        assertThat(total()).isZero();

        // The application handles the first message: its credit and the held partial bytes are returned.
        credit.messageHandled(first);
        assertThat(credited).containsExactly(10, 7);

        // The rest of the second message: only the bytes not yet credited are owed.
        credit.received(3);
        final int second = credit.messageAssembled(10);
        credit.chunkDone();
        assertThat(second).isEqualTo(3);
        credit.messageHandled(second);
        assertThat(total()).isEqualTo(20);
    }

    @Test
    void heldBytesOfTheMessageBeingAssembledAreOwedWhenItCompletes() {
        credit.received(12);
        final int first = credit.messageAssembled(10);
        credit.chunkDone();
        // The second message's first 2 bytes are held, then it completes while the first still waits.
        credit.received(8);
        final int second = credit.messageAssembled(10);
        credit.chunkDone();
        assertThat(second).isEqualTo(10);

        credit.messageHandled(first);
        credit.messageHandled(second);
        assertThat(total()).isEqualTo(20);
    }

    @Test
    void discardAllCreditsTheChunkAndTheMessageBeingAssembled() {
        credit.received(12);
        final int first = credit.messageAssembled(10);
        credit.chunkDone();
        // A failing chunk: its bytes and the held 2 bytes are credited; the assembled message when handled.
        credit.received(5);
        credit.discardAll();
        assertThat(total()).isEqualTo(7);

        credit.messageHandled(first);
        assertThat(total()).isEqualTo(17);
    }

    @Test
    void discardAllDoesNotCreditBytesAlreadyCredited() {
        credit.received(4);
        credit.chunkDone();
        credit.discardAll();
        assertThat(total()).isEqualTo(4);

        // A new message after the discard owes all its bytes.
        credit.received(10);
        final int owed = credit.messageAssembled(10);
        credit.chunkDone();
        assertThat(owed).isEqualTo(10);
    }
}
