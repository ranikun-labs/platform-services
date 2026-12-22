// Operator-only CLI for Dev AI grant (RPL-447). This module is not composed by the app module and never applies
// the Spring Boot plugin, so no bootJar is produced and the service artifact does not contain this main class.
// Run it only from an operator session with the explicit environment and operator allowlist set.
plugins {
    java
    application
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

base {
    archivesName.set("platform-core-dev-ai-grant-cli")
}

application {
    mainClass.set("com.ranikunlabs.platform.devaigrant.DevAiGrantCli")
}

dependencies {
    implementation(project(":identity"))
    implementation("org.springframework.boot:spring-boot-starter")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    // Principal check through AWS STS GetCallerIdentity, and trusted DEV target values from SSM Parameter Store (RPL-447).
    // Versions come from the same BOM as the identity module.
    implementation(platform("software.amazon.awssdk:bom:2.60.3"))
    implementation("software.amazon.awssdk:sts")
    implementation("software.amazon.awssdk:ssm")
    // Read-only find-account lookup (RPL-537): DynamoDB EMAIL# lock and status reads, and the email HMAC key from Secrets Manager.
    implementation("software.amazon.awssdk:dynamodb")
    implementation("software.amazon.awssdk:secretsmanager")

    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testImplementation("software.amazon.awssdk:dynamodb")
    testImplementation("org.flywaydb:flyway-core")
    testRuntimeOnly("org.flywaydb:flyway-database-postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
