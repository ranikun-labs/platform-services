plugins {
    `java-library`
    alias(libs.plugins.spring.dependency.management)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

dependencyManagement {
    imports {
        mavenBom(libs.spring.boot.dependencies.get().toString())
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-data-redis")
    implementation("org.springframework.security:spring-security-crypto")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("com.zaxxer:HikariCP")
    implementation("io.micrometer:micrometer-core")
    implementation("org.springframework:spring-webmvc")
    implementation("org.springframework.security:spring-security-config")
    implementation("org.springframework.security:spring-security-web")
    compileOnly("jakarta.servlet:jakarta.servlet-api")
    // OAuth state serialization for RedisOAuthStateStore. Jackson 3's databind module has JSR-310
    // support built in, so no separate datatype module is required (version managed by the Spring
    // Boot 4.1.1 BOM). Jackson 2 (com.fasterxml.jackson.core:jackson-databind) is not declared here:
    // no production code needs it, and RestClient/Boot auto-detect Jackson 3 for JSON handling.
    implementation("tools.jackson.core:jackson-databind")
    implementation("io.jsonwebtoken:jjwt-api:0.12.3")
    // DynamoDB mirror adapter for account status and identity handoff (RPL-447, RPL-449). SDK types stay
    // below the adapter boundary. Version comes from the BOM so that module versions stay aligned.
    implementation(project(":foundation-dynamo"))
    implementation(platform("software.amazon.awssdk:bom:2.60.3"))
    implementation("software.amazon.awssdk:dynamodb")
    // Dev AI 인증 코드 메일 발송(sender=ses). SDK 타입은 adapter.devai 경계 안에만 둔다(RPL-446 D-5).
    implementation("software.amazon.awssdk:sesv2")
    // Dev AI 서명 키·이메일 HMAC 키 지연 조회(첫 사용 때만 호출, SnapStart 경계).
    implementation("software.amazon.awssdk:secretsmanager")

    runtimeOnly("io.jsonwebtoken:jjwt-impl:0.12.3")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.12.3")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-webmvc-test")
    testImplementation("jakarta.servlet:jakarta.servlet-api")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    // 실제 DynamoDB 엔진 검증(RPL-450 MINOR-2). Docker 없이 인메모리로 돈다.
    testImplementation("com.amazonaws:DynamoDBLocal:2.6.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
