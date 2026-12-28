package com.ranikunlabs.platform.identity.application.port.devai;

import com.ranikunlabs.platform.identity.application.port.devai.VerificationCodeSender.SendFailedException;

import java.time.Instant;

/** 비밀번호 재설정 메일(부록 P.7). 구현은 정해진 시간 안에 끝내고, 코드·이메일·아이디를 로그에 남기지 않는다. */
public interface PasswordResetMailer {

    /** 첫 발송에만 드는 준비를 모든 요청에서 미리 끝낸다. 계정이 있는 요청만 느려지지 않게 한다. */
    void prepare();

    void sendCode(String email, String loginId, String code, long ttlSeconds) throws SendFailedException;

    /** 서버가 아이디를 만든 계정(RPL-673)의 재설정 코드. 아이디를 적지 않고 가입한 이메일로 로그인하라고 안내한다. */
    void sendCodeForEmailLogin(String email, String code, long ttlSeconds) throws SendFailedException;

    /** 비밀번호가 없는 Google 가입자에게 로그인 방법을 알린다. */
    void sendGoogleNotice(String email) throws SendFailedException;

    void sendChanged(String email, Instant changedAt) throws SendFailedException;
}
