// SPDX-License-Identifier: Apache-2.0
package com.hedera.pbj.grpc.netty.internal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class KeepAliveEnforcerTest {
    private static final long MIN_TIME = TimeUnit.SECONDS.toNanos(10);

    private long now = 1_000;

    private KeepAliveEnforcer enforcer(final boolean permitWithoutCalls) {
        return new KeepAliveEnforcer(permitWithoutCalls, MIN_TIME, () -> now);
    }

    @Test
    void pingsAtThePermittedIntervalAreAccepted() {
        final KeepAliveEnforcer enforcer = enforcer(false);
        for (int i = 0; i < 10; i++) {
            assertThat(enforcer.pingAcceptable(true)).isTrue();
            now += MIN_TIME;
        }
    }

    @Test
    void thirdStrikeIsRejected() {
        final KeepAliveEnforcer enforcer = enforcer(false);
        assertThat(enforcer.pingAcceptable(true)).isTrue();
        assertThat(enforcer.pingAcceptable(true)).isTrue(); // strike 1
        assertThat(enforcer.pingAcceptable(true)).isTrue(); // strike 2
        assertThat(enforcer.pingAcceptable(true)).isFalse(); // strike 3
    }

    @Test
    void strikesAccumulateAcrossGoodPings() {
        final KeepAliveEnforcer enforcer = enforcer(false);
        assertThat(enforcer.pingAcceptable(true)).isTrue();
        assertThat(enforcer.pingAcceptable(true)).isTrue(); // strike 1
        now += MIN_TIME;
        assertThat(enforcer.pingAcceptable(true)).isTrue();
        assertThat(enforcer.pingAcceptable(true)).isTrue(); // strike 2
        assertThat(enforcer.pingAcceptable(true)).isFalse(); // strike 3
    }

    @Test
    void withoutCallsTheIntervalIsTwoHoursUnlessPermitted() {
        final KeepAliveEnforcer strict = enforcer(false);
        assertThat(strict.pingAcceptable(false)).isTrue();
        now += MIN_TIME;
        assertThat(strict.pingAcceptable(false)).isTrue(); // strike 1
        now += MIN_TIME;
        assertThat(strict.pingAcceptable(false)).isTrue(); // strike 2
        now += MIN_TIME;
        assertThat(strict.pingAcceptable(false)).isFalse();

        final KeepAliveEnforcer permissive = enforcer(true);
        for (int i = 0; i < 10; i++) {
            assertThat(permissive.pingAcceptable(false)).isTrue();
            now += MIN_TIME;
        }

        final KeepAliveEnforcer later = enforcer(false);
        assertThat(later.pingAcceptable(false)).isTrue();
        now += KeepAliveEnforcer.IMPLICIT_PERMIT_TIME_NANOS;
        assertThat(later.pingAcceptable(false)).isTrue();
    }

    @Test
    void sendingDataResetsTheCounters() {
        final KeepAliveEnforcer enforcer = enforcer(false);
        for (int i = 0; i < 10; i++) {
            assertThat(enforcer.pingAcceptable(true)).isTrue();
            assertThat(enforcer.pingAcceptable(true)).isTrue();
            enforcer.resetCounters();
        }
    }
}
