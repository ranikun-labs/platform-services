package com.ranikunlabs.platform.foundation.outbox;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 인메모리 기준 어댑터. 계약(TCK)의 기준 구현이며 운영에 쓰지 않는다.
 *
 * <p>모든 공개 메서드는 monitor 하나로 직렬화한다. 두 릴레이가 동시에 claim해도 한 건을 두 번 집지 않는다.
 * DynamoDB 어댑터와 같은 규칙(상태·세대 비교, DEAD 정렬 키, attempt 의미, lastError 보존)을 따른다.
 */
public final class InMemoryOutboxAdapter implements OutboxAppendPort<InMemoryOutboxAdapter.Transaction>, OutboxRelayPort {

    private final OutboxPolicy policy;
    private final Map<String, OutboxRecord> records = new LinkedHashMap<>();

    public InMemoryOutboxAdapter(OutboxPolicy policy) {
        this.policy = Objects.requireNonNull(policy);
    }

    /** 호출자 트랜잭션 표현. stage로 모으고 commit에서 한 번에 반영한다. */
    public static final class Transaction {
        private final List<OutboxEvent> staged = new ArrayList<>();

        private Transaction() {
        }
    }

    public Transaction newTransaction() {
        return new Transaction();
    }

    @Override
    public void stage(Transaction transaction, OutboxEvent event) {
        transaction.staged.add(Objects.requireNonNull(event));
    }

    /**
     * 모인 기록을 원자적으로 반영한다. 기존 eventId나 트랜잭션 안의 중복이 있으면 아무 것도 바꾸지 않고
     * {@link OutboxConflictException}을 던진다.
     */
    public synchronized void commit(Transaction transaction) {
        Set<String> seen = new HashSet<>();
        for (OutboxEvent event : transaction.staged) {
            if (records.containsKey(event.eventId()) || !seen.add(event.eventId())) {
                throw new OutboxConflictException("eventId already present: " + event.eventId());
            }
        }
        for (OutboxEvent event : transaction.staged) {
            records.put(event.eventId(), pending(event));
        }
        transaction.staged.clear();
    }

    @Override
    public synchronized AppendOutcome appendIdempotent(OutboxEvent event) {
        OutboxRecord existing = records.get(event.eventId());
        if (existing == null) {
            records.put(event.eventId(), pending(event));
            return AppendOutcome.APPENDED;
        }
        return existing.event().contentHash().equals(event.contentHash())
                ? AppendOutcome.ALREADY_PRESENT_SAME_CONTENT
                : AppendOutcome.CONFLICT_DIFFERENT_CONTENT;
    }

    @Override
    public synchronized List<ClaimedEvent> claimDue(Instant now, int limit, String relayId) {
        Objects.requireNonNull(now);
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        Objects.requireNonNull(relayId);
        List<ClaimedEvent> claimed = new ArrayList<>();
        for (OutboxRecord record : new ArrayList<>(records.values())) {
            if (claimed.size() >= limit) {
                break;
            }
            if (!isClaimable(record, now)) {
                continue;
            }
            if (record.attempt() >= policy.maxAttempts()) {
                // 한도에 닿은 건은 다시 임대하지 않고 DEAD로 끝낸다. 마지막 오류 문구는 그대로 둔다.
                records.put(record.event().eventId(), withStatus(record, OutboxStatus.DEAD, now, record.lastError()));
                continue;
            }
            Instant leaseUntil = now.plus(policy.leaseDuration());
            OutboxRecord leased = new OutboxRecord(record.event(), OutboxStatus.LEASED,
                    record.attempt() + 1, record.fence() + 1, leaseUntil, null, relayId, record.lastError());
            records.put(record.event().eventId(), leased);
            claimed.add(new ClaimedEvent(record.event(), leased.fence(), leased.attempt(), leaseUntil));
        }
        return claimed;
    }

    @Override
    public synchronized boolean markPublished(ClaimedEvent claimed, Instant now) {
        OutboxRecord current = records.get(claimed.eventId());
        if (current == null || current.status() != OutboxStatus.LEASED || current.fence() != claimed.fence()) {
            return false;
        }
        records.put(claimed.eventId(), new OutboxRecord(current.event(), OutboxStatus.PUBLISHED,
                current.attempt(), current.fence(), null, now, current.owner(), current.lastError()));
        return true;
    }

    @Override
    public synchronized FailureOutcome markFailed(ClaimedEvent claimed, Instant now, String reason) {
        OutboxRecord current = records.get(claimed.eventId());
        if (current == null || current.status() != OutboxStatus.LEASED || current.fence() != claimed.fence()) {
            return new FailureOutcome.LostLease();
        }
        if (current.attempt() >= policy.maxAttempts()) {
            records.put(claimed.eventId(), withStatus(current, OutboxStatus.DEAD, now, reason));
            return new FailureOutcome.Dead();
        }
        Instant nextAt = now.plus(policy.backoffAfterFailure(current.attempt()));
        records.put(claimed.eventId(), withStatus(current, OutboxStatus.RETRY_WAIT, nextAt, reason));
        return new FailureOutcome.RetryScheduled(nextAt);
    }

    @Override
    public synchronized DeadPage listDead(String cursor, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("limit must be at least 1");
        }
        List<Map.Entry<String, OutboxRecord>> dead = records.values().stream()
                .filter(r -> r.status() == OutboxStatus.DEAD)
                .map(r -> Map.entry(OutboxSortKey.of(r.dueAt(), r.event().eventId()), r))
                .sorted(Map.Entry.comparingByKey())
                .filter(e -> cursor == null || e.getKey().compareTo(cursor) > 0)
                .limit(limit)
                .collect(Collectors.toList());
        List<OutboxRecord> page = dead.stream().map(Map.Entry::getValue).collect(Collectors.toList());
        String next = dead.size() == limit ? dead.get(dead.size() - 1).getKey() : null;
        return new DeadPage(page, next);
    }

    @Override
    public synchronized boolean requeueDead(String eventId, long expectedFence, Instant now) {
        OutboxRecord current = records.get(eventId);
        if (current == null || current.status() != OutboxStatus.DEAD || current.fence() != expectedFence) {
            return false;
        }
        records.put(eventId, new OutboxRecord(current.event(), OutboxStatus.PENDING, 0,
                current.fence() + 1, now, null, current.owner(), current.lastError()));
        return true;
    }

    @Override
    public synchronized Optional<OutboxRecord> find(String eventId) {
        return Optional.ofNullable(records.get(eventId));
    }

    private static OutboxRecord pending(OutboxEvent event) {
        return new OutboxRecord(event, OutboxStatus.PENDING, 0, 0, event.createdAt(), null, null, null);
    }

    private static boolean isClaimable(OutboxRecord record, Instant now) {
        return switch (record.status()) {
            case PENDING, RETRY_WAIT -> !record.dueAt().isAfter(now);
            case LEASED -> record.dueAt().isBefore(now);
            case PUBLISHED, DEAD -> false;
        };
    }

    /** dueAt은 다음 시도 시각(PENDING·RETRY_WAIT), 임대 만료(LEASED), 전환 시각(DEAD)을 뜻한다. */
    private static OutboxRecord withStatus(OutboxRecord record, OutboxStatus status, Instant at, String reason) {
        return new OutboxRecord(record.event(), status, record.attempt(), record.fence(), at,
                record.publishedAt(), record.owner(), reason);
    }
}
