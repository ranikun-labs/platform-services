plugins {
    java
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

base {
    archivesName.set("platform-core-app")
}

// Lambda entry point lives in its own source set so the Lambda-only libraries (aws-serverless container,
// spring-cloud-function serverless-web) never enter main, bootJar, or the container runtime classpath.
// Its classpath comes only from the lambda* configurations (which extend implementation/runtimeOnly) plus the
// main output, so the zip is built from one resolved set of jars.
val lambda: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}

val lambdaImplementation: Configuration by configurations.getting {
    extendsFrom(configurations.implementation.get())
}
val lambdaRuntimeOnly: Configuration by configurations.getting {
    extendsFrom(configurations.runtimeOnly.get())
}

dependencies {
    implementation(project(":identity"))
    implementation(project(":shared-ai"))
    implementation(project(":shared-audit"))
    implementation(project(":document-hub"))
    // 문서 허브 실행 단위가 클라이언트 타입(DynamoDbClient, LambdaClient)을 직접 만든다. 버전은 document-hub·identity와 같다.
    implementation(platform("software.amazon.awssdk:bom:2.60.3"))
    implementation("software.amazon.awssdk:dynamodb")
    implementation("software.amazon.awssdk:lambda")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-web")

    runtimeOnly("io.micrometer:micrometer-registry-prometheus")

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-webmvc-test")
    testImplementation("org.springframework.data:spring-data-redis")
    testImplementation("jakarta.persistence:jakarta.persistence-api")
    testImplementation("org.springframework.security:spring-security-web")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    testRuntimeOnly("com.h2database:h2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val lambdaTest: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output + lambda.output
    runtimeClasspath += sourceSets.main.get().output + lambda.output
}
val lambdaTestImplementation: Configuration by configurations.getting {
    extendsFrom(configurations.testImplementation.get(), lambdaImplementation)
}
val lambdaTestRuntimeOnly: Configuration by configurations.getting {
    extendsFrom(configurations.testRuntimeOnly.get(), lambdaRuntimeOnly)
}

dependencies {
    // springboot4 container 3.0.6 is built against Spring Boot 4.0.8; this repo uses 4.1.1 (see docs/runbooks).
    lambdaImplementation("com.amazonaws.serverless:aws-serverless-java-container-springboot4:3.0.6")
    lambdaImplementation("com.amazonaws:aws-lambda-java-core:1.4.1")
    // Test-only: the lambda test stubs the DynamoDB client type (identity declares it as implementation, so it is not inherited).
    lambdaTestImplementation(platform("software.amazon.awssdk:bom:2.60.3"))
    lambdaTestImplementation("software.amazon.awssdk:dynamodb")
    // Test-only: the document hub calls Identity through this client.
    lambdaTestImplementation("software.amazon.awssdk:lambda")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

val lambdaTestTask by tasks.registering(Test::class) {
    group = "verification"
    description = "Starts the Lambda handler with the lambda profile (isolated from the container test classpath)."
    testClassesDirs = lambdaTest.output.classesDirs
    classpath = lambdaTest.runtimeClasspath
    useJUnitPlatform()
}
// Wired to check only, so the container release workflows that run `test` are not tied to the Lambda tests.
// Run it directly with: ./gradlew -p platform-core :app:lambdaTestTask
tasks.named("check") { dependsOn(lambdaTestTask) }

// Deployment artifact for AWS Lambda (java21): classes at the zip root and dependency jars under lib/.
// Handler: com.ranikunlabs.platform.core.lambda.StreamLambdaHandler::handleRequest
val lambdaZip by tasks.registering(Zip::class) {
    group = "build"
    description = "Builds the AWS Lambda deployment zip (not used by bootJar or the container image)."
    archiveBaseName.set("platform-core-app-lambda")
    from(sourceSets.main.get().output)
    from(lambda.output)
    into("lib") {
        from(configurations.named("lambdaRuntimeClasspath"))
    }
}
// LambdaZipMailTemplateTest opens the built zip.
lambdaTestTask {
    inputs.files(lambdaZip)
    val zipPath = lambdaZip.flatMap { it.archiveFile }.map { it.asFile.path }
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dplatform.lambda.zip=${zipPath.get()}") })
}
