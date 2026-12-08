package com.ranikunlabs.platform.sharedai.application.earnings

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

class DailyEarningsAiQuotaTest {
    @Test
    fun `the hundredth call is allowed and the next one is refused`() {
        val quota = DailyEarningsAiQuota(MutableClock(Instant.parse("2026-12-08T03:00:00Z")))

        repeat(DailyEarningsAiQuota.DEFAULT_DAILY_LIMIT) { assertThat(quota.tryAcquire()).isTrue() }

        assertThat(quota.tryAcquire()).isFalse()
    }

    @Test
    fun `the counter resets at Asia Seoul midnight, not at UTC midnight`() {
        val clock = MutableClock(Instant.parse("2026-12-08T14:59:59Z")) // 2026-12-08 23:59:59 KST
        val quota = DailyEarningsAiQuota(clock, dailyLimit = 2)

        assertThat(quota.tryAcquire()).isTrue()
        assertThat(quota.tryAcquire()).isTrue()
        assertThat(quota.tryAcquire()).isFalse()

        clock.instant = Instant.parse("2026-12-08T15:00:00Z") // 2026-12-09 00:00 KST, still 12-08 in UTC
        assertThat(quota.tryAcquire()).isTrue()
    }

    @Test
    fun `a same-day call after the limit stays refused`() {
        val clock = MutableClock(Instant.parse("2026-12-08T01:00:00Z"))
        val quota = DailyEarningsAiQuota(clock, dailyLimit = 1)
        assertThat(quota.tryAcquire()).isTrue()

        clock.instant = Instant.parse("2026-12-08T10:00:00Z")

        assertThat(quota.tryAcquire()).isFalse()
    }

    @Test
    fun `a non-positive limit is rejected`() {
        org.assertj.core.api.Assertions.assertThatThrownBy {
            DailyEarningsAiQuota(MutableClock(Instant.EPOCH), dailyLimit = 0)
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    private class MutableClock(var instant: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneId.of("UTC")

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = instant
    }
}
