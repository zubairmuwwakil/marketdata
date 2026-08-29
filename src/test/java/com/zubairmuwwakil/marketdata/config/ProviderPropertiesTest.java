package com.zubairmuwwakil.marketdata.config;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * These numbers have reasons. This test exists so the reasons survive.
 *
 * <p>The fan-out deadline was 8 s and it was the direct cause of the 2026-08
 * outage: In Unity's 02:00 UTC cron woke this service from a Render free-plan
 * spin-down, and a measured four-symbol Yahoo fan-out took 7.5 s on an instance
 * that was <em>already warm</em>. On a cold JVM it never finished in time, so
 * every night {@code invokeAll} cancelled the whole batch and the consumer was
 * served yesterday's cache — silently, for weeks.
 *
 * <p>The deadline bounds a background sweep, not a user keystroke. Sizing it for
 * interactive latency optimises the wrong thing: a request that gives up early
 * does not return faster, it returns <em>worse data</em>.
 */
class ProviderPropertiesTest {

    /** Enough headroom for a cold-start fan-out on a 0.1-CPU free-plan instance. */
    private static final Duration MINIMUM_SAFE_DEADLINE = Duration.ofSeconds(30);

    @Test
    void everyProviderFanOutDeadlineLeavesRoomForAColdStart() {
        ProviderProperties properties = new ProviderProperties();

        assertThat(properties.getYahoo().getFanOutDeadline())
                .isGreaterThanOrEqualTo(MINIMUM_SAFE_DEADLINE);
        assertThat(properties.getBinance().getFanOutDeadline())
                .isGreaterThanOrEqualTo(MINIMUM_SAFE_DEADLINE);
        assertThat(properties.getQuestrade().getFanOutDeadline())
                .isGreaterThanOrEqualTo(MINIMUM_SAFE_DEADLINE);
    }
}
