plugins {
    `java-library`
    `java-test-fixtures`
    alias(libs.plugins.spring.dependency.management)
}

// 소스·API 수준은 Java 17로 고정한다. Carelog(Java 17)가 이 모듈을 소비할 수 있어야 하기 때문이다.
// 툴체인은 저장소 표준(Java 21)으로 컴파일하고 --release 17로 17 이하 문법·API만 쓰도록 강제한다.
java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

dependencyManagement {
    imports {
        mavenBom(libs.spring.boot.dependencies.get().toString())
    }
}

dependencies {
    // 운영 코드(src/main)는 JDK만 쓴다. 계약 타입·fingerprint 계산·포트만 둔다.
    // 아래 의존은 시험 전용이다. TCK(testFixtures)와 참조 구현(src/test)만 쓰며 운영 jar에 들어가지 않는다.
    testFixturesApi("org.junit.jupiter:junit-jupiter")
    testFixturesApi("org.assertj:assertj-core")

    // 참조 구현 시험 1: DynamoTransactions(foundation-dynamo)를 그대로 재사용한다. 자체 구현하지 않는다.
    testImplementation(platform("software.amazon.awssdk:bom:2.60.3"))
    testImplementation("software.amazon.awssdk:dynamodb")
    testImplementation(project(":foundation-dynamo"))

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
    // 실제 엔진 시험: PostgreSQL 16(Testcontainers)과 DynamoDB Local(Testcontainers). 버전은 다른 모듈과 같다.
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")
    // PostgreSQL JDBC 드라이버. 버전은 Spring Boot BOM이 관리한다(identity와 같은 방식).
    testImplementation("org.postgresql:postgresql")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // CI 로그에 시험별 결과(PASSED/SKIPPED/FAILED)를 남긴다. 건수가 안 보이면 실행 여부를 확인할 수 없다.
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT
    }
}
