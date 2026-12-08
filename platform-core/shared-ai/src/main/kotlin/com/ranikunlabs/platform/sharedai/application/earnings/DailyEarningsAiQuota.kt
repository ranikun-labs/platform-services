package com.ranikunlabs.platform.sharedai.application.earnings

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId

/**
 * 해석 AI 호출 일 상한(계약 5절: 서버 전체 합계, 100회, Asia/Seoul 날짜 기준).
 *
 * 한계 (구현 PR에 명시):
 * - 인메모리 카운터다. JVM 하나의 합계이며, 인스턴스가 N개면 실제 상한은 최대 N×100회다.
 * - 재시작하면 카운터가 0으로 돌아간다.
 * - 공유 저장소(예: DB·Redis)로 옮기기 전까지는 단일 인스턴스 전제에서만 상한이 정확하다.
 *   공유 저장소 이전은 Owner 결정이다.
 */
class DailyEarningsAiQuota(
    private val clock: Clock,
    private val dailyLimit: Int = DEFAULT_DAILY_LIMIT,
) : EarningsAiQuota {
    init {
        require(dailyLimit > 0) { "dailyLimit must be positive" }
    }

    private var day: LocalDate? = null
    private var used: Int = 0

    @Synchronized
    override fun tryAcquire(): Boolean {
        val today = LocalDate.ofInstant(clock.instant(), SEOUL)
        if (today != day) {
            day = today
            used = 0
        }
        if (used >= dailyLimit) return false
        used += 1
        return true
    }

    companion object {
        const val DEFAULT_DAILY_LIMIT = 100
        private val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
