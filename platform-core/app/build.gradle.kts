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

dependencies {
    implementation(project(":identity"))
    implementation(project(":shared-ai"))
    implementation(project(":shared-audit"))
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-web")

    runtimeOnly("io.micrometer:micrometer-registry-prometheus")

    // RPL-536 POC: Lambda 어댑터. ECS(bootJar) 실행 경로는 핸들러를 쓰지 않으므로 동작 변화 없음.
    implementation("com.amazonaws.serverless:aws-serverless-java-container-springboot4:3.0.6") {
        // 전이 의존 spring-cloud-function-serverless-web 의 자동설정이 Tomcat 대신 서버리스 웹서버를
        // 등록해 ECS(bootJar)에서 HTTP 포트가 열리지 않는다. Lambda 경로는 어댑터 자체 팩토리를 쓰므로 제외한다.
        exclude(group = "org.springframework.cloud", module = "spring-cloud-function-serverless-web")
    }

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

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

// RPL-536 POC: Lambda 전용 zip(클래스·리소스 + /lib/*.jar). bootJar·Dockerfile은 그대로 둔다.
tasks.register<Zip>("lambdaZip") {
    archiveFileName.set("platform-core-app-lambda.zip")
    destinationDirectory.set(layout.buildDirectory.dir("lambda"))
    from(tasks.named("compileJava"))
    from(tasks.named("processResources"))
    into("lib") { from(configurations.runtimeClasspath) }
}
