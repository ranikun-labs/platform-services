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
    // 같은 입력이면 같은 바이트가 나오게 한다. 파일 시각을 보존하면 빌드 때마다 SHA-256이 달라진다(RPL-633).
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    dirPermissions { unix(493) } // 0755
    filePermissions { unix(420) } // 0644
}
// lambdaZip에 든 프로젝트 jar(identity, document-hub 등)도 같은 입력이면 같은 바이트가 되어야 zip 해시가 재현된다.
rootProject.subprojects {
    tasks.withType<Jar>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
        // 안쪽 jar의 권한도 고정한다. 빌드 프로세스의 umask(022/077)에 따라 해시가 달라지는 것을 막는다.
        dirPermissions { unix(493) } // 0755
        filePermissions { unix(420) } // 0644
    }
}
// LambdaZipMailTemplateTest opens the built zip. LambdaZipReproducibleTest checks the zip layout set above.
// 파일 시각 보존이나 순서 고정이 빠지면 이 검사가 실패한다(시험 실행 전에 막는다).
val lambdaZipSettingsCheck by tasks.registering {
    doLast {
        val zip = lambdaZip.get()
        check(!zip.isPreserveFileTimestamps && zip.isReproducibleFileOrder) {
            "lambdaZip must not preserve file times and must keep a fixed file order (RPL-633)"
        }
    }
}
lambdaTestTask {
    dependsOn(lambdaZipSettingsCheck)
    inputs.files(lambdaZip)
    val zipPath = lambdaZip.flatMap { it.archiveFile }.map { it.asFile.path }
    jvmArgumentProviders.add(CommandLineArgumentProvider { listOf("-Dplatform.lambda.zip=${zipPath.get()}") })
}
