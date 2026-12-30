package com.ranikunlabs.platform.documenthub.domain;

import java.util.List;

/** 계정 하나가 보낼 수 있는 요청 횟수. 값은 설정에서 받는다. */
public record RequestLimits(int readsPerMinute, int webWritesPerMinute, int webWritesPerDay, int aiCreatesPerMinute,
                            int aiCreatesPerDay, int aiUpdatesPerMinute, int aiUpdatesPerDay,
                            int aiDeletesPerMinute, int aiDeletesPerDay) {

    /**
     * 고치기·지우기 값은 초기 정책 후보다(2026-12-30 설계). 운영 환경에 값이 없어도 이 값으로 시작한다.
     * 승인 상한이기도 해서, 운영 값은 이 값 이하로만 줄일 수 있다.
     */
    public static final RequestLimits APPROVED_CEILING =
            new RequestLimits(60, 20, 500, 10, 100, 10, 100, 5, 20);

    public RequestLimits {
        if (readsPerMinute < 1 || webWritesPerMinute < 1 || webWritesPerDay < 1 || aiCreatesPerMinute < 1
                || aiCreatesPerDay < 1 || aiUpdatesPerMinute < 1 || aiUpdatesPerDay < 1
                || aiDeletesPerMinute < 1 || aiDeletesPerDay < 1) {
            throw new IllegalArgumentException("Request limits must be positive");
        }
    }

    /**
     * 짧은 구간이 먼저다. 분당 한도에서 거절된 요청이 하루 횟수까지 쓰지 않게 하기 위해서다.
     */
    public List<Quota> quotasOf(RequestKind kind) {
        return switch (kind) {
            case READ -> List.of(new Quota(Period.MINUTE, readsPerMinute));
            case WEB_WRITE -> List.of(new Quota(Period.MINUTE, webWritesPerMinute),
                    new Quota(Period.DAY, webWritesPerDay));
            case AI_CREATE -> List.of(new Quota(Period.MINUTE, aiCreatesPerMinute),
                    new Quota(Period.DAY, aiCreatesPerDay));
            case AI_UPDATE -> List.of(new Quota(Period.MINUTE, aiUpdatesPerMinute),
                    new Quota(Period.DAY, aiUpdatesPerDay));
            case AI_DELETE -> List.of(new Quota(Period.MINUTE, aiDeletesPerMinute),
                    new Quota(Period.DAY, aiDeletesPerDay));
        };
    }

    /** 구간 하나에서 허용하는 횟수. */
    public record Quota(Period period, int maxRequests) {
    }

    /** 횟수를 새로 세기 시작하는 간격. 구간은 UTC의 분과 날짜에 맞춘다. */
    public enum Period {
        MINUTE(60),
        DAY(86_400);

        private final long seconds;

        Period(long seconds) {
            this.seconds = seconds;
        }

        public long seconds() {
            return seconds;
        }

        /** 이 시각이 속한 구간의 시작(epoch 초). 구간은 시작을 포함하고 끝을 포함하지 않는다. */
        public long startOf(long epochSecond) {
            return Math.floorDiv(epochSecond, seconds) * seconds;
        }
    }
}
