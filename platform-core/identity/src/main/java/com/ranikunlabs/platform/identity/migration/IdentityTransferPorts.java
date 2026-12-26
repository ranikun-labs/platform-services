package com.ranikunlabs.platform.identity.migration;

import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.MigratedItem;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Snapshot;
import com.ranikunlabs.platform.identity.migration.IdentityMigrationModel.Table;

import java.util.List;
import java.util.Optional;

/**
 * RPL-601 이관 실행 틀의 포트(경계 인터페이스)다. 실제 PostgreSQL·DynamoDB·저장소 구현은 여기에 없다(Owner Gate).
 * 시험용 메모리 구현은 test 소스에 둔다. 이 패키지는 스프링 빈으로 등록하지 않는다.
 */
public final class IdentityTransferPorts {

    private IdentityTransferPorts() {
    }

    /** 원천 읽기 전용 포트. 계정 UUID 문자열 순서로 {@code afterAccountId}보다 큰 계정을 최대 {@code limit}개 준다. */
    public interface Source {
        Snapshot readPage(String afterAccountId, int limit);
    }

    /**
     * 대상 저장 포트. 쓰기 메서드는 실행기가 쓰기 모드일 때만 호출한다(dry-run은 {@link #get}만 쓴다).
     */
    public interface Target {
        Optional<MigratedItem> get(Table table, String pk, String sk);

        /**
         * 묶음 전체를 원자적으로 쓴다. 항목 하나라도 이미 있거나 쓰기가 실패하면 아무것도 쓰지 않고 예외를 던진다.
         */
        void writeAllIfAbsent(List<MigratedItem> items);

        /** 현재 값이 {@code expected}와 같을 때만 지운다. 지웠으면 true다. */
        boolean deleteIfEquals(MigratedItem expected);
    }

    /** 체크포인트. 마지막 처리 계정 UUID, 처리 개수, 도구 버전만 담는다. */
    public record Checkpoint(String lastAccountId, long processed, String toolVersion) {
        @Override
        public String toString() {
            return "Checkpoint[processed=" + processed + ", toolVersion=" + toolVersion + "]";
        }
    }

    public interface CheckpointStore {
        Optional<Checkpoint> load();

        void save(Checkpoint checkpoint);
    }

    /** 실행 중단 예외. 메시지에는 고정 문구·계정 UUID·검증 코드 이름만 담고, 원인 예외는 연결하지 않는다. */
    public static final class TransferException extends RuntimeException {
        public TransferException(String message) {
            super(message);
        }
    }
}
