package com.ranikunlabs.platform.core.sharedai;

import com.ranikunlabs.platform.core.PlatformCoreApplication;
import com.ranikunlabs.platform.sharedai.ports.ModelGateway;
import com.ranikunlabs.platform.sharedai.ports.ModelResult;
import com.ranikunlabs.platform.sharedai.ports.ModelUsage;
import com.ranikunlabs.platform.sharedai.ports.ProductFact;
import com.ranikunlabs.platform.sharedai.ports.ProductToolPort;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.json.JsonMapper;

/** Test-classpath-only child process; no production registration or data. */
public final class SyntheticJournalPlatformServer {
    private static Path directory;
    private static URI callback;
    private static final char[] PASSWORD = "synthetic".toCharArray();
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String INTERPRETATION = """
        {"summary":"Recorded facts: action field equals \\\"buy\\\".","observations":["User-provided reasoning: reasoning field equals \\\"Synthetic note\\\"."],"assumptions":["Possible assumptions: The Journal may omit context that could affect how its fields are understood."],"nextChecks":["Missing evidence/checks: No separately cited external source is attached to this Journal.","Neutral next question: Which Journal field would you like to clarify?"],"evidenceNote":"Evidence: Journal fields assetName, action, reasoning, emotion, occurredLocalAt, timeZone; Journal is the only source."}
        """;

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean JournalReviewServicePermissionVerifier syntheticFinancePermission() {
            return chain -> chain.length > 0 && chain[0].getSubjectX500Principal().getName().equals("CN=finance");
        }
        @Bean @Primary ProductToolPort syntheticJournalProductTool() {
            return context -> {
                try {
                    var refs = context.getScope().getResourceReferences();
                    var ref = refs.stream().filter(value -> value.startsWith("snapshot:")).reduce((a,b) -> { throw new IllegalStateException("multiple snapshots"); }).orElseThrow();
                    var request = HttpRequest.newBuilder(callback).timeout(Duration.ofSeconds(5))
                            .header("X-Synthetic-Operation", "journal-snapshot-read")
                            .POST(HttpRequest.BodyPublishers.ofString(ref)).build();
                    var result = callbackClient().send(request, HttpResponse.BodyHandlers.ofString());
                    if (result.statusCode() != 200) throw new IllegalStateException("snapshot unavailable");
                    var snapshot = JSON.readTree(result.body());
                    if (!snapshot.get("request").stringValue().equals(context.getRequestReference()) ||
                            !refs.equals(java.util.Set.of(ref, snapshot.get("journal").stringValue())) ||
                            snapshot.get("revision").longValue() < 0 || snapshot.get("fields").size() == 0)
                        throw new IllegalStateException("snapshot mismatch");
                    return new ProductFact(context.getExecutionReference(), context.getScope(), ref, "synthetic:journal-tool", "journal-snapshot", "synthetic");
                } catch (Exception e) { throw new IllegalStateException("synthetic product tool failed", e); }
            };
        }
        @Bean @Primary ModelGateway syntheticModel() {
            return request -> new ModelResult(request.getExecutionReference(), request.getScope(), "synthetic:model", "synthetic:model", INTERPRETATION, new ModelUsage(4, 3, 7));
        }
    }
    private static HttpClient callbackClient() throws Exception {
        var keys = KeyStore.getInstance("PKCS12"); try (var in = Files.newInputStream(directory.resolve("platform.p12"))) { keys.load(in, PASSWORD); }
        var km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()); km.init(keys, PASSWORD);
        var trust = KeyStore.getInstance("PKCS12"); try (var in = Files.newInputStream(directory.resolve("trust.p12"))) { trust.load(in, PASSWORD); }
        var tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()); tm.init(trust);
        var ssl = SSLContext.getInstance("TLS"); ssl.init(km.getKeyManagers(), tm.getTrustManagers(), null);
        var params = new SSLParameters(); params.setEndpointIdentificationAlgorithm("HTTPS");
        return HttpClient.newBuilder().sslContext(ssl).sslParameters(params).connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    }
    public static void main(String[] args) throws Exception {
        var input = new java.io.BufferedReader(new java.io.InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8));
        directory = Path.of(input.readLine()); callback = URI.create(input.readLine());
        var app = new SpringApplication(PlatformCoreApplication.class, Fixture.class);
        app.setWebApplicationType(WebApplicationType.SERVLET);
        var context = app.run(
            "--spring.profiles.active=test,journal-review-synthetic", "--spring.main.banner-mode=off", "--logging.level.root=OFF", "--server.port=0", "--server.address=127.0.0.1", "--management.server.port=0",
            "--server.ssl.enabled=true", "--server.ssl.key-store=" + directory.resolve("platform.p12").toUri(), "--server.ssl.key-store-type=PKCS12", "--server.ssl.key-store-password=synthetic",
            "--server.ssl.trust-store=" + directory.resolve("trust.p12").toUri(), "--server.ssl.trust-store-type=PKCS12", "--server.ssl.trust-store-password=synthetic", "--server.ssl.client-auth=need",
            "--platform.identity.datasource.url=jdbc:postgresql://postgres:5432/platform", "--platform.identity.datasource.username=identity", "--platform.identity.datasource.password=provided-at-runtime",
            "--platform.identity.redis-host=redis", "--platform.identity.redis-port=6379", "--platform.identity.redis-key-prefix=platform:identity:", "--platform.identity.auth.enabled=false", "--platform.identity.persistence.enabled=false",
            "--spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,org.springframework.boot.hibernate.autoconfigure.HibernateJpaAutoConfiguration,org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
            "--platform.shared-ai.foundation.enabled=true", "--platform.shared-ai.spring-ai.enabled=false", "--platform.shared-ai.http.local-test.enabled=true", "--platform.shared-ai.synthetic-journal-gate.enabled=true"
        );
        System.out.println("SYNTHETIC_PLATFORM_READY " + ((WebServerApplicationContext) context).getWebServer().getPort()); System.out.flush();
        input.readLine(); context.close();
    }
}
