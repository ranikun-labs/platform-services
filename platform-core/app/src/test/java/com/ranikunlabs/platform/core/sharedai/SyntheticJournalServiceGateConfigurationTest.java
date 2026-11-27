package com.ranikunlabs.platform.core.sharedai;

import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.assertj.core.api.Assertions.assertThat;

class SyntheticJournalServiceGateConfigurationTest {
    @Test void absentOrProductionProfileNeverRegistersTheGate() {
        var runner = new ApplicationContextRunner().withUserConfiguration(SyntheticJournalServiceGateConfiguration.class);
        for (String profiles : new String[] {"test", "journal-review-synthetic", "test,journal-review-synthetic,prod"}) {
            runner.withPropertyValues("spring.profiles.active=" + profiles, "platform.shared-ai.synthetic-journal-gate.enabled=true")
                    .run(context -> assertThat(context).doesNotHaveBean(FilterRegistrationBean.class));
        }
        runner.withPropertyValues("spring.profiles.active=test,journal-review-synthetic")
                .run(context -> assertThat(context).doesNotHaveBean(FilterRegistrationBean.class));
        runner.withPropertyValues("spring.profiles.active=test,journal-review-synthetic", "platform.shared-ai.synthetic-journal-gate.enabled=true")
                .run(context -> assertThat(context).hasSingleBean(FilterRegistrationBean.class));
    }

    @Test void deniedOrMissingAuthorityDoesNotReadBodyOrInvokeHandler() throws Exception {
        Path temporary = Files.createTempDirectory("journal-gate-certificate-");
        try {
            Process openssl = new ProcessBuilder("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", temporary.resolve("key.pem").toString(), "-out", temporary.resolve("cert.pem").toString(), "-days", "1", "-subj", "/CN=synthetic-finance")
                    .redirectErrorStream(true).start();
            openssl.getInputStream().readAllBytes();
            assertThat(openssl.waitFor()).isZero();
            X509Certificate cert;
            try (var input = Files.newInputStream(temporary.resolve("cert.pem"))) {
                cert = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
            }
            for (String scenario : new String[] {"no-verifier", "insecure", "no-peer", "denied", "exception", "allowed"}) {
                var factory = new StaticListableBeanFactory();
                if (!scenario.equals("no-verifier")) {
                    JournalReviewServicePermissionVerifier verifier = peers -> {
                        if (scenario.equals("exception")) throw new IllegalStateException("synthetic");
                        return scenario.equals("allowed") && peers.length == 1 && peers[0].equals(cert);
                    };
                    factory.addBean("syntheticVerifier", verifier);
                }
                var gate = new SyntheticJournalServiceGateConfiguration.PreBodyGate(factory.getBeanProvider(JournalReviewServicePermissionVerifier.class));
                var source = new MockHttpServletRequest("POST", "/internal/shared-ai/v1/executions");
                source.setSecure(!scenario.equals("insecure"));
                if (!scenario.equals("no-peer")) source.setAttribute("jakarta.servlet.request.X509Certificate", new X509Certificate[] {cert});
                var request = new HttpServletRequestWrapper(source) {
                    @Override public ServletInputStream getInputStream() throws IOException { throw new AssertionError("body read before authorization"); }
                };
                var result = new MockHttpServletResponse();
                var called = new AtomicBoolean();
                gate.doFilter(request, result, (req, res) -> called.set(true));
                assertThat(called.get()).as(scenario).isEqualTo(scenario.equals("allowed"));
                if (!called.get()) assertThat(result.getStatus()).as(scenario).isEqualTo(403);
            }
        } finally {
            try (var paths = Files.walk(temporary)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> { try { Files.deleteIfExists(path); } catch (IOException e) { throw new RuntimeException(e); } });
            }
        }
    }
}
