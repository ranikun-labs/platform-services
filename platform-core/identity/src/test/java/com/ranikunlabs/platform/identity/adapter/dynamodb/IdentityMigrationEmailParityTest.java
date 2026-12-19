package com.ranikunlabs.platform.identity.adapter.dynamodb;

import com.ranikunlabs.platform.identity.core.DevAiEmail;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RPL-565 이메일 정규화 동일성 시험. 이관 검증기는 {@link DevAiEmail#normalize}를 쓰고, 런타임 등록 어댑터는
 * {@code normalizeEmail}을 쓴다. 두 규칙이 유효한 입력에서 같아야 검증 키와 런타임 키가 같다.
 */
class IdentityMigrationEmailParityTest {

    @Test
    void 유효한_입력에서_검증기와_런타임_정규화가_같다() {
        String[] samples = {
                "ann@example.test",
                "  Ann@Example.TEST  ",
                "cafe\u0301@example.test",
                "caf\u00e9@example.test",
                "MixedCase.User+tag@Sub.Example.test",
        };
        for (String sample : samples) {
            String runtime = DynamoAccountRegistrationAdapter.normalizeEmail(sample);
            assertThat(DevAiEmail.normalize(sample)).as("sample length %d", sample.length()).contains(runtime);
        }
    }
}
