package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.core.TermsCatalog;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 공개 법률 조회(RPL-393). FE가 지금 시행 중인 약관·처리방침과 예고된 문서를 읽는다. 로그인·쿠키가 필요 없다.
 * 카탈로그 방식이 아니면 404다. 시행 중인 문서가 없으면 503이다. 응답에는 계정이나 내부 정보가 없다.
 *
 * <p>시각은 요청마다 한 번만 읽어 모든 값을 그 시각으로 정한다. CORS와 속도 제한은 보안 체인이 맡는다.
 */
@RestController
public class DevAiLegalController {

    public static final String CURRENT = "/api/v1/auth/dev-ai/legal/current";

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_INSTANT;

    private final TermsCatalog terms;
    private final Clock clock;

    public DevAiLegalController(TermsCatalog terms, Clock clock) {
        this.terms = Objects.requireNonNull(terms);
        this.clock = Objects.requireNonNull(clock);
    }

    @GetMapping(value = CURRENT)
    ResponseEntity<Object> current() {
        if (!terms.isCatalog()) {
            return response(HttpStatus.NOT_FOUND, Map.of("error", "NOT_FOUND"));
        }
        Instant now = clock.instant();
        var term = terms.current(now);
        var notice = terms.privacyCurrent(now);
        if (term.isEmpty() || notice.isEmpty()) {
            return response(HttpStatus.SERVICE_UNAVAILABLE, Map.of("error", "temporarily_unavailable"));
        }
        var currentTerm = term.get();
        var currentNotice = notice.get();
        Map<String, Object> termsBody = new LinkedHashMap<>();
        termsBody.put("version", currentTerm.version());
        termsBody.put("effectiveAt", ISO.format(currentTerm.effectiveAt()));
        termsBody.put("sha256", terms.termsSha256(currentTerm.version()).orElseThrow());
        termsBody.put("reagree", currentTerm.reagreementRequired());
        Map<String, Object> privacyBody = new LinkedHashMap<>();
        privacyBody.put("version", currentNotice.version());
        privacyBody.put("effectiveAt", ISO.format(currentNotice.effectiveAt()));
        privacyBody.put("sha256", currentNotice.sha256());
        List<Map<String, Object>> upcoming = new ArrayList<>();
        for (var v : terms.termsUpcoming(now)) {
            upcoming.add(item("terms", v.version(), ISO.format(v.effectiveAt()), terms.termsSha256(v.version()).orElseThrow(), v.reagreementRequired()));
        }
        for (var n : terms.privacyUpcoming(now)) {
            upcoming.add(item("privacy", n.version(), ISO.format(n.effectiveAt()), n.sha256(), false));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverTime", ISO.format(now));
        body.put("terms", termsBody);
        body.put("privacy", privacyBody);
        body.put("upcoming", upcoming);
        return response(HttpStatus.OK, body);
    }

    /** 예고 문서 한 건. 키 순서를 고정하려고 Map.of 대신 쓴다. */
    private static Map<String, Object> item(String type, String version, String effectiveAt, String sha256, boolean reagree) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", type);
        out.put("version", version);
        out.put("effectiveAt", effectiveAt);
        out.put("sha256", sha256);
        out.put("reagree", reagree);
        return out;
    }

    private static ResponseEntity<Object> response(HttpStatus status, Object body) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore())
                .header(HttpHeaders.PRAGMA, "no-cache").header("Referrer-Policy", "no-referrer").body(body);
    }
}
