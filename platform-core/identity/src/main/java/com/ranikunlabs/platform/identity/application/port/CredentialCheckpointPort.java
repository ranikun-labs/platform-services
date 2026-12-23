package com.ranikunlabs.platform.identity.application.port;

/**
 * 비밀번호 확인 전에 자격증명 버전을 읽는다(RPL-559). 확인 전 버전이 세션 저장 때까지 그대로면 확인한 비밀번호도 그대로다.
 * 이 포트가 없는 저장소(Aurora)는 기존처럼 버전 확인 없이 세션을 저장한다.
 */
public interface CredentialCheckpointPort {

    /** 계정이나 자격증명이 없으면 {@link CredentialCheckpoint#NONE}이다. 로그인 성공 여부를 뜻하지 않는다. */
    CredentialCheckpoint read(String loginId);
}
