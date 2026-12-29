package com.ranikunlabs.platform.identity.adapter.http;

import com.ranikunlabs.platform.identity.application.devai.GoogleOidcLoginService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Google 로그인이 꺼져 있을 때의 시작 경로(RPL-673). 브라우저가 최상위 이동으로 오므로 API 오류 대신 웹의 완료 화면으로 돌려보낸다.
 *
 * <p>주소는 서버 설정(fe-origin)과 고정 값만으로 만든다. 요청 값은 읽지 않으며, 쿠키나 저장 기록도 만들지 않는다.
 * 실패 코드는 callback의 일반 실패와 같은 값이다. 돌아갈 주소가 정해지지 않았으면 404다.
 */
@RestController
public class DevAiGoogleClosedController {

    /** 비어 있으면 돌아갈 주소가 없다. */
    private final String location;

    DevAiGoogleClosedController(String feOrigin) {
        this.location = feOrigin == null || feOrigin.isBlank() || feOrigin.contains("*") ? ""
                : feOrigin + DevAiGoogleController.COMPLETE_PATH + "?error=" + GoogleOidcLoginService.GENERAL_ERROR;
    }

    @GetMapping(DevAiGoogleController.START)
    ResponseEntity<Object> start() {
        return location.isEmpty() ? ResponseEntity.notFound().build() : DevAiGoogleController.redirect(location, new HttpHeaders());
    }
}
