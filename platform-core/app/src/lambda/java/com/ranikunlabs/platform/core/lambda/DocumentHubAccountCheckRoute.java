package com.ranikunlabs.platform.core.lambda;

import com.amazonaws.services.lambda.runtime.Context;
import com.ranikunlabs.platform.identity.adapter.accountcheck.DocumentHubAccountCheck;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.function.Supplier;

/**
 * 문서 허브 전용 별칭으로 온 호출을 본인 확인으로만 보낸다. 별칭은 요청 내용이 아니라 Lambda 실행 정보에서 읽는다.
 * 확인이 꺼져 있어도 이 별칭의 호출을 로그인 API로 넘기지 않는다. 다른 별칭과 별칭 없는 호출은 여기서 다루지 않는다.
 */
final class DocumentHubAccountCheckRoute {

    private DocumentHubAccountCheckRoute() {
    }

    /**
     * @param check 확인 기능. 꺼져 있으면 null을 준다. 이 별칭의 호출일 때만 부른다.
     * @return 이 별칭의 호출이라 처리를 끝냈으면 true
     */
    static boolean handle(Context context, InputStream input, OutputStream output, Supplier<DocumentHubAccountCheck> check)
            throws IOException {
        if (context == null || !DocumentHubAccountCheck.ALIAS.equals(qualifier(context.getInvokedFunctionArn()))) {
            return false;
        }
        DocumentHubAccountCheck enabled = check.get();
        if (enabled == null) {
            DocumentHubAccountCheck.answerUnavailable(output);
        } else {
            enabled.answer(input, output);
        }
        return true;
    }

    /** {@code arn:aws:lambda:<지역>:<계정>:function:<이름>:<별칭>}의 마지막 값. 별칭이 없으면 null이다. */
    private static String qualifier(String functionArn) {
        String[] parts = functionArn == null ? new String[0] : functionArn.split(":", -1);
        return parts.length == 8 ? parts[7] : null;
    }
}
