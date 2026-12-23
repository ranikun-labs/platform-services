package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.List;
import java.util.UUID;

/** 동의 기록 조회(ConsistentRead). 저장소 장애는 AccountStatusStoreException이며 "동의함"으로 바꾸지 않는다. */
public interface TermsConsentPort {

    /** 주어진 버전 중 이 계정의 동의 기록이 있는 것. */
    List<Stored> find(UUID accountId, List<String> versions);

    record Stored(String version, boolean ageConfirmed) {
    }
}
