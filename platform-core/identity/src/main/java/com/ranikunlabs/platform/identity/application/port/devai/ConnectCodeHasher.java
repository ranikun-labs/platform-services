package com.ranikunlabs.platform.identity.application.port.devai;

import java.util.UUID;

/** 연결 확인 코드의 해시(부록 M.7.3). 용도와 묶음 전체를 넣어 다른 용도나 다른 연결 요청의 코드와 같아질 수 없게 한다. */
public interface ConnectCodeHasher {

    String hash(UUID accountId, String interactionUid, String clientId, String loginRef, String code);
}
