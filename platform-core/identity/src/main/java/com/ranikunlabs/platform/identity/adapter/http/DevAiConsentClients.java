package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.port.handoff.HandoffFailureException;
import com.ranikunlabs.platform.identity.core.DevAiScope;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * G5 고정 client 표(계약 §10.2 #116 통합 블록): {@code clientId → {name, scopesCap}}. 값은 코드에 두지 않고 설정 목록으로만 받는다
 * ({@code platform.identity.dev-ai.consent-clients[n].client-id / name / scopes-cap}). 기본은 빈 목록이다. 실제 clientId와 앱 이름은
 * Owner 확정 전(UNKNOWN)이라 이 클래스는 값을 만들지 않는다. fail-closed: 목록이 비었거나 미등록 clientId, 상한을 넘는 scope는 400이다.
 *
 * <p>scopesCap은 G5 정규형 문자열이다. 요청 scope의 토큰이 모두 cap의 토큰이어야 한다(부분집합). cap이 정규형이 아니면 기동 실패다.
 */
final class DevAiConsentClients {

    static final String PREFIX = "platform.identity.dev-ai.consent-clients";

    /** 공식 디렉터리 앱이 client_id로 보내는 자기 주소(RPL-605, 계약 §4.6, 발효 전). OAuth 서버의 고정 등록과 글자까지 같아야 한다. */
    static final String CLAUDE_OFFICIAL = "https://claude.ai/oauth/mcp-oauth-client-metadata";
    static final String CHATGPT_OFFICIAL = "https://chatgpt.com/oauth/client.json";

    /**
     * 요청에 실린 clientId의 형식: 기존 형식이거나 위 두 주소와 정확히 같은 값이다. 다른 주소는 형식에서 거부한다.
     * 형식을 통과해도 표(설정)에 없으면 거부하므로, 두 주소는 설정에 행을 넣기 전에는 쓰이지 않는다.
     */
    static final Pattern CLIENT_ID = Pattern.compile(
            "[A-Za-z0-9_-]{1,64}|" + Pattern.quote(CLAUDE_OFFICIAL) + "|" + Pattern.quote(CHATGPT_OFFICIAL));

    /** 설정 한 줄. */
    record Entry(String clientId, String name, String scopesCap) {
    }

    /** 검증을 통과한 한 client. */
    record Client(String name, Set<String> scopeCap) {
    }

    /**
     * 표의 출처 설정(RPL-393). 값이 없거나 {@code env}면 기존처럼 {@link #PREFIX} 환경 값을 쓴다(기본, 하위 호환).
     * {@code file}이면 파일 {@code dev-ai-auth/consent-clients.json}만 쓰며, 환경 값 목록이 함께 있으면 기동을 거부한다.
     * 그 밖의 값은 기동을 거부한다.
     */
    static final String SOURCE = PREFIX + "-source";
    static final String SOURCE_ENV = "env";
    static final String SOURCE_FILE = "file";

    private final java.util.Map<String, Client> byId = new java.util.HashMap<>();

    DevAiConsentClients(Environment environment) {
        this(environment, () -> DevAiConsentClientsFile.load(DevAiConsentClientsFile.RESOURCE));
    }

    /** {@code fileJson}은 출처가 {@code file}일 때만 호출한다. 시험이 파일 내용을 바꿔 넣을 때 쓴다. */
    DevAiConsentClients(Environment environment, Supplier<String> fileJson) {
        String source = Binder.get(environment).bind(SOURCE, Bindable.of(String.class)).map(String::trim).orElse(SOURCE_ENV);
        List<Entry> envEntries = Binder.get(environment).bind(PREFIX, Bindable.listOf(Entry.class)).orElse(List.of());
        List<Entry> entries;
        if (source.isEmpty() || SOURCE_ENV.equals(source)) {
            entries = envEntries;
        } else if (SOURCE_FILE.equals(source)) {
            if (!envEntries.isEmpty()) {
                throw new IllegalStateException(SOURCE + "=file cannot be used together with " + PREFIX + " entries");
            }
            entries = DevAiConsentClientsFile.parse(fileJson.get());
        } else {
            throw new IllegalStateException(SOURCE + " must be env or file");
        }
        for (Entry entry : new ArrayList<>(entries)) {
            if (entry.clientId() == null || entry.clientId().isBlank() || entry.name() == null || entry.name().isBlank()
                    || entry.scopesCap() == null || !DevAiScope.isCanonical(entry.scopesCap())) {
                throw new IllegalStateException(PREFIX + " entries need client-id, name, and a canonical scopes-cap");
            }
            if (byId.put(entry.clientId(), new Client(entry.name(), new HashSet<>(Arrays.asList(entry.scopesCap().split(" "))))) != null) {
                throw new IllegalStateException(PREFIX + " has a duplicate client-id");
            }
        }
    }

    /** 등록된 client의 고정 이름. 없으면 400에 해당하는 예외다. */
    String requireName(String clientId) {
        return Optional.ofNullable(byId.get(clientId)).map(Client::name)
                .orElseThrow(() -> new HandoffFailureException(HandoffFailureException.Reason.INVALID_CLIENT));
    }

    /**
     * 등록된 client이고 scope가 상한 안일 때만 그 client를 돌려준다. 아니면 400에 해당하는 예외다(값은 싣지 않는다).
     *
     * @param scope G5 정규형으로 이미 검증된 scope
     */
    Client require(String clientId, String scope) {
        Client client = Optional.ofNullable(byId.get(clientId))
                .orElseThrow(() -> new HandoffFailureException(HandoffFailureException.Reason.INVALID_CLIENT));
        for (String token : scope.split(" ")) {
            if (!client.scopeCap().contains(token)) {
                throw new HandoffFailureException(HandoffFailureException.Reason.INVALID_SCOPE);
            }
        }
        return client;
    }
}
