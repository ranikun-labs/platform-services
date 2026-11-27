package com.ranikunlabs.platform.core.sharedai;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.security.cert.X509Certificate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;

/** Explicit synthetic-only pre-body seam. It is neither production wiring nor an identity contract. */
@Configuration(proxyBeanMethods = false)
@Profile("test & journal-review-synthetic & !prod & !production")
@ConditionalOnProperty(prefix = "platform.shared-ai.synthetic-journal-gate", name = "enabled", havingValue = "true")
public class SyntheticJournalServiceGateConfiguration {
    @Bean
    FilterRegistrationBean<Filter> syntheticJournalServiceGate(ObjectProvider<JournalReviewServicePermissionVerifier> verifiers) {
        var registration = new FilterRegistrationBean<Filter>(new PreBodyGate(verifiers));
        registration.addUrlPatterns("/internal/shared-ai/v1/executions");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 5);
        registration.setName("syntheticJournalServiceGate");
        return registration;
    }

    static final class PreBodyGate implements Filter {
        private final ObjectProvider<JournalReviewServicePermissionVerifier> verifiers;
        PreBodyGate(ObjectProvider<JournalReviewServicePermissionVerifier> verifiers) { this.verifiers = verifiers; }

        @Override
        public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
                throws IOException, ServletException {
            if (!(request instanceof HttpServletRequest http) || !(response instanceof HttpServletResponse out)) {
                throw new ServletException("HTTP transport required");
            }
            boolean permitted = false;
            try {
                Object peer = http.getAttribute("jakarta.servlet.request.X509Certificate");
                var verifier = verifiers.getIfAvailable();
                permitted = http.isSecure() && peer instanceof X509Certificate[] certs && certs.length > 0
                        && verifier != null && verifier.permitsJournalReview(certs.clone());
            } catch (RuntimeException ignored) {
                permitted = false;
            }
            if (!permitted) {
                out.setStatus(HttpServletResponse.SC_FORBIDDEN);
                out.setHeader("Cache-Control", "no-store");
                return;
            }
            chain.doFilter(request, response);
        }
    }
}
