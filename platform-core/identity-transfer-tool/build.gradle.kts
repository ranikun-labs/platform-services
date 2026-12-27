// Operator-only DynamoDB transfer target for the identity migration (RPL-601). This module is not composed by the app
// module and has no bootJar and no Spring Bean, so the service artifact does not contain DynamoIdentityTransferTarget,
// whose Scan, Query and Delete calls the identity Lambda role must not have.
// It has one operator entry point, IdentityTransferOperator (run only from an operator session). It runs through the
// installDist start script, which passes the Java exit code through (a JavaExec task would report failure as 1).
// Run method and results: docs/contracts/identity-postgres-dynamodb-migration-contract.md section 3.13.
// JdbcIdentitySource (RPL-565) reads the PostgreSQL source read-only; the operator takes its configuration from the
// environment at run time. No connection defaults and no real database address are kept in this build.
plugins {
    `java-library`
    application
    alias(libs.plugins.spring.dependency.management)
}

application {
    mainClass.set("com.ranikunlabs.platform.identity.migration.IdentityTransferOperator")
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
    // Flyway runs the identity migrations for the synthetic rehearsal source (same coordinate as the identity module).
    implementation("org.flywaydb:flyway-database-postgresql")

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
