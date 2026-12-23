package com.ranikunlabs.platform.identity.contract;

import com.ranikunlabs.platform.identity.application.port.IdentityAccountNotFoundException;
import com.ranikunlabs.platform.identity.application.port.PasswordCredentialUpdatePort;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 비밀번호 변경이 PostgreSQL과 DynamoDB에서 같은 결과를 내는지 보는 공통 시나리오(RPL-559). 두 저장소 시험이 같은 코드를 돌린다. */
public final class PasswordCredentialUpdateContract {

    public static final String OLD = "Synthetic-Old-123";
    public static final String NEW = "Synthetic-New-456";

    private PasswordCredentialUpdateContract() {
    }

    public interface Store {
        /** ACTIVE 계정을 만들고 세션을 하나 연다. */
        UUID activeAccount(String password);

        PasswordCredentialUpdatePort updater(PasswordEncoder encoder);

        /** 실제 로그인 확인 경로로 비밀번호가 맞는지 본다. */
        boolean canLogIn(UUID accountId, String password);

        long revision(UUID accountId);

        boolean sessionAlive(UUID accountId);
    }

    public static void verify(Store store) throws Exception {
        PasswordEncoder encoder = new BCryptPasswordEncoder(4);
        PasswordCredentialUpdatePort updater = store.updater(encoder);

        UUID account = store.activeAccount(OLD);
        UUID other = store.activeAccount(OLD);
        long before = store.revision(account);
        String encoded = updater.updatePassword(account, NEW).encodedPassword();
        assertThat(encoder.matches(NEW, encoded)).isTrue();
        assertThat(store.canLogIn(account, NEW)).isTrue();
        assertThat(store.canLogIn(account, OLD)).isFalse();
        assertThat(store.revision(account)).isEqualTo(before + 1);
        // 이 포트는 세션을 회수하지 않는다. 회수는 호출하는 쪽이 한다.
        assertThat(store.sessionAlive(account)).isTrue();
        assertThat(store.canLogIn(other, OLD)).isTrue();

        assertThatThrownBy(() -> updater.updatePassword(UUID.randomUUID(), NEW))
                .isInstanceOf(IdentityAccountNotFoundException.class);
        assertThatThrownBy(() -> updater.updatePassword(other, "x".repeat(73)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining("xxx");
        assertThat(store.canLogIn(other, OLD)).isTrue();

        onlyOneConcurrentChangeWins(store, encoder);
    }

    /** 모두 옛 값을 읽은 뒤에야 쓰게 해 실제 경합을 만든다. */
    private static void onlyOneConcurrentChangeWins(Store store, PasswordEncoder encoder) throws Exception {
        int writers = 4;
        UUID account = store.activeAccount(OLD);
        long before = store.revision(account);
        CyclicBarrier allRead = new CyclicBarrier(writers);
        PasswordCredentialUpdatePort updater = store.updater(new PasswordEncoder() {
            @Override
            public String encode(CharSequence raw) {
                try {
                    allRead.await(20, TimeUnit.SECONDS);
                } catch (Exception broken) {
                    throw new IllegalStateException(broken);
                }
                return encoder.encode(raw);
            }

            @Override
            public boolean matches(CharSequence raw, String encoded) {
                return encoder.matches(raw, encoded);
            }
        });
        List<Integer> winners = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(writers)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < writers; i++) {
                String password = NEW + "-" + i;
                futures.add(pool.submit(() -> updater.updatePassword(account, password)));
            }
            for (int i = 0; i < writers; i++) {
                try {
                    futures.get(i).get();
                    winners.add(i);
                } catch (ExecutionException lost) {
                    assertThat(lost.getCause()).isInstanceOf(RuntimeException.class);
                    assertThat(lost.getCause().toString()).doesNotContain(NEW, "$2a$");
                }
            }
        }
        assertThat(winners).hasSize(1);
        assertThat(store.canLogIn(account, NEW + "-" + winners.getFirst())).isTrue();
        assertThat(store.revision(account)).isEqualTo(before + 1);
    }
}
