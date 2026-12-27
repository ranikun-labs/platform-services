// Operator-only DynamoDB transfer target for the identity migration (RPL-601). This module is not composed by the app
// module, has no application plugin, no mainClass, no bootJar, and no Spring Bean. The service artifact therefore
// does not contain DynamoIdentityTransferTarget, whose Scan, Query and Delete calls the identity Lambda role must not
// have. Table names and the client are injected by the caller. Run it only from an operator session.
// JdbcIdentitySource (RPL-565) reads the PostgreSQL source read-only; it takes its configuration from the caller.
// No entry point, no connection defaults, no real database address.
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
    implementation(project(":identity"))
    // Same BOM version as the identity module. The DynamoDB SDK, plus the PostgreSQL driver for the read-only source.
    implementation(platform("software.amazon.awssdk:bom:2.60.3"))
    implementation("software.amazon.awssdk:dynamodb")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // DynamoDB Local in-memory engine, the same version identity uses for its engine checks.
    testImplementation("com.amazonaws:DynamoDBLocal:2.6.1")
    testImplementation(platform("software.amazon.awssdk:bom:2.60.3"))
    // PostgreSQL Testcontainers and Flyway for the source round-trip tests (same versions as the identity module).
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testImplementation("org.flywaydb:flyway-database-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
