package com.ranikunlabs.platform.identity.application.port.devai;

import com.ranikunlabs.platform.identity.core.Product;
import java.util.List;
import java.util.UUID;

/** 동의 기록 조회(ConsistentRead). 저장소 장애는 AccountStatusStoreException이며 "동의함"으로 바꾸지 않는다. */
public interface TermsConsentPort {

    /** 주어진 버전 중 이 계정이 그 제품에 동의한 기록이 있는 것. 다른 제품의 기록은 보지 않으며, 항상 버전 수만큼 읽는다. */
    List<Stored> find(Product product, UUID accountId, List<String> versions);

    record Stored(String version, boolean ageConfirmed) {
    }
}
