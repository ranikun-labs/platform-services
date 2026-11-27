package com.ranikunlabs.platform.core.sharedai;

import com.ranikunlabs.platform.core.PlatformCoreApplication;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Comparator;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(classes = PlatformCoreApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1", "management.server.port=0",
    "platform.identity.datasource.url=jdbc:postgresql://postgres:5432/platform", "platform.identity.datasource.username=identity", "platform.identity.datasource.password=provided-at-runtime",
    "platform.identity.redis-host=redis", "platform.identity.redis-port=6379", "platform.identity.redis-key-prefix=platform:identity:",
    "platform.identity.auth.enabled=false", "platform.identity.persistence.enabled=false",
    "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
    "platform.shared-ai.foundation.enabled=true", "platform.shared-ai.spring-ai.enabled=false",
    "platform.shared-ai.http.local-test.enabled=true", "platform.shared-ai.synthetic-journal-gate.enabled=true"
})
@ActiveProfiles({"test", "journal-review-synthetic"})
@Import(SyntheticJournalMtlsHttpIntegrationTest.Policy.class)
class SyntheticJournalMtlsHttpIntegrationTest {
    private static final char[] PASSWORD = "synthetic".toCharArray();
    private static Path directory;
    @LocalServerPort int port;

    @TestConfiguration(proxyBeanMethods = false)
    static class Policy {
        @Bean JournalReviewServicePermissionVerifier fixturePermission() {
            return chain -> chain.length > 0 && chain[0].getSubjectX500Principal().getName().equals("CN=synthetic-finance");
        }
    }

    @DynamicPropertySource static void tls(DynamicPropertyRegistry registry) throws Exception {
        directory = Files.createTempDirectory("synthetic-platform-mtls-");
        try {
            Files.writeString(directory.resolve("leaf.ext"), "subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth,clientAuth\n");
            ca("ca"); ca("other");
            leaf("server", "ca"); leaf("synthetic-finance", "ca"); leaf("synthetic-unprivileged", "ca"); leaf("wrong-ca", "other");
            var trust = KeyStore.getInstance("PKCS12"); trust.load(null, PASSWORD);
            try (var input = Files.newInputStream(directory.resolve("ca.crt"))) {
                trust.setCertificateEntry("synthetic-ca", CertificateFactory.getInstance("X.509").generateCertificate(input));
            }
            try (var output = Files.newOutputStream(directory.resolve("trust.p12"))) { trust.store(output, PASSWORD); }
        } catch (Exception e) { cleanup(); throw e; }
        registry.add("server.ssl.enabled", () -> "true");
        registry.add("server.ssl.key-store", () -> directory.resolve("server.p12").toUri().toString());
        registry.add("server.ssl.key-store-type", () -> "PKCS12");
        registry.add("server.ssl.key-store-password", () -> "synthetic");
        registry.add("server.ssl.trust-store", () -> directory.resolve("trust.p12").toUri().toString());
        registry.add("server.ssl.trust-store-type", () -> "PKCS12");
        registry.add("server.ssl.trust-store-password", () -> "synthetic");
        registry.add("server.ssl.client-auth", () -> "need");
    }

    @AfterAll static void cleanup() throws IOException {
        if (directory == null || !Files.exists(directory)) return;
        try (var paths = Files.walk(directory)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        }
    }
    private static void run(String... command) throws Exception {
        var process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        if (process.waitFor() != 0) throw new IOException("synthetic certificate generation failed");
    }
    private static void ca(String name) throws Exception {
        run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", name + ".key", "-out", name + ".crt", "-days", "1", "-subj", "/CN=" + name, "-addext", "basicConstraints=critical,CA:TRUE");
    }
    private static void leaf(String name, String ca) throws Exception {
        run("openssl", "req", "-newkey", "rsa:2048", "-nodes", "-keyout", name + ".key", "-out", name + ".csr", "-subj", "/CN=" + name);
        run("openssl", "x509", "-req", "-in", name + ".csr", "-CA", ca + ".crt", "-CAkey", ca + ".key", "-CAcreateserial", "-out", name + ".crt", "-days", "1", "-extfile", "leaf.ext");
        run("openssl", "pkcs12", "-export", "-inkey", name + ".key", "-in", name + ".crt", "-certfile", ca + ".crt", "-out", name + ".p12", "-passout", "pass:synthetic");
    }
    private static HttpClient client(String identity) throws Exception {
        var keys = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(directory.resolve(identity + ".p12"))) { keys.load(input, PASSWORD); }
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); km.init(keys, PASSWORD);
        var trust = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(directory.resolve("trust.p12"))) { trust.load(input, PASSWORD); }
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var ssl = SSLContext.getInstance("TLS"); ssl.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        var parameters = new SSLParameters(); parameters.setEndpointIdentificationAlgorithm("HTTPS");
        return HttpClient.newBuilder().sslContext(ssl).sslParameters(parameters).connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }
    private HttpRequest request(String host, String body) {
        return HttpRequest.newBuilder(URI.create("https://" + host + ":" + port + "/internal/shared-ai/v1/executions"))
                .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }
    @Test void mtlsPeerAndPermissionAreCheckedBeforeTheSharedAiControllerReadsBody() throws Exception {
        var valid = """
            {"context":{"scope":{"productReference":"finance","tenantReference":"tenant:synthetic","resourceReferences":["question:synthetic","checklist:synthetic"]},"principalReference":"synthetic-user","requestReference":"synthetic-request","correlationReference":"synthetic-correlation","authorityReference":null},"skillId":"finance.general-analysis@1","query":"Finance General Analysis\\nQuestion: synthetic"}
            """;
        var finance = client("synthetic-finance");
        assertThat(finance.send(request("127.0.0.1", valid), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
        assertThat(finance.send(request("127.0.0.1", "{"), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(400);
        assertThat(client("synthetic-unprivileged").send(request("127.0.0.1", "{"), HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
        assertThatThrownBy(() -> client("wrong-ca").send(request("127.0.0.1", "{"), HttpResponse.BodyHandlers.ofString())).isInstanceOf(IOException.class);
        assertThatThrownBy(() -> finance.send(request("localhost", valid), HttpResponse.BodyHandlers.ofString())).isInstanceOf(IOException.class);
    }
}
