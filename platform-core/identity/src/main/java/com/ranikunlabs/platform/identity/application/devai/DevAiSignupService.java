package com.ranikunlabs.platform.identity.application.devai;

import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort;
import com.ranikunlabs.platform.identity.application.port.AccountRegistrationPort.NewPasswordAccount;
import com.ranikunlabs.platform.identity.application.port.devai.PasswordHashPort;
import com.ranikunlabs.platform.identity.core.DevAiEmail;
import com.ranikunlabs.platform.identity.core.DevAiLoginId;
import com.ranikunlabs.platform.identity.support.SecureTokenGenerator;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.UUID;

/**
 * Dev AI 가입(계약 §3.10 가입 원자성). 입력 경계에서 로그인 ID·이메일을 정규화하고, 한 Transact로 유일성 잠금과 계정을 쓴다.
 * 가입 직후 계정은 INACTIVE이고 devAiAccess는 쓰지 않는다. 저장소 장애는 AccountStatusStoreException으로 전파된다(503).
 *
 * <p>중복 응답은 어느 필드가 겹쳤는지 구분하지 않는다. 계정 존재 노출 정책이 UNKNOWN(Owner 확인)이라 보수적으로 합친다.
 */
public class DevAiSignupService {

    /** 최소 길이는 Owner가 정하지 않았다(UNKNOWN). 8은 임시 하한이며 확정 전 활성화하지 않는다. */
    public static final int MIN_PASSWORD_CHARS = 8;
    /** BCrypt 입력 상한. 기존 자격증명 어댑터와 같다. */
    public static final int MAX_PASSWORD_BYTES = 72;

    public sealed interface Result permits Created, InvalidInput, Conflict {
    }

    public record Created(UUID accountId) implements Result {
    }

    public record InvalidInput() implements Result {
    }

    public record Conflict() implements Result {
    }

    private final AccountRegistrationPort registration;
    private final PasswordHashPort passwordHash;

    public DevAiSignupService(AccountRegistrationPort registration, PasswordHashPort passwordHash) {
        this.registration = Objects.requireNonNull(registration);
        this.passwordHash = Objects.requireNonNull(passwordHash);
    }

    public Result signup(String loginId, String email, String password) {
        var normalizedLogin = DevAiLoginId.normalize(loginId);
        var normalizedEmail = DevAiEmail.normalize(email);
        if (normalizedLogin.isEmpty() || normalizedEmail.isEmpty() || !passwordAcceptable(password)) {
            return new InvalidInput();
        }
        UUID accountId = SecureTokenGenerator.uuidV4();
        var result = registration.register(new NewPasswordAccount(
                accountId, normalizedEmail.get(), normalizedLogin.get(), passwordHash.hash(password)));
        return switch (result) {
            case AccountRegistrationPort.Registered registered -> new Created(registered.accountId());
            case AccountRegistrationPort.DuplicateEmail ignored -> new Conflict();
            case AccountRegistrationPort.DuplicateLoginId ignored -> new Conflict();
        };
    }

    private static boolean passwordAcceptable(String password) {
        return password != null && password.length() >= MIN_PASSWORD_CHARS
                && password.getBytes(StandardCharsets.UTF_8).length <= MAX_PASSWORD_BYTES;
    }
}
