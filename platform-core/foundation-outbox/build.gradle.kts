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
    // DynamoDB 어댑터의 공개 시그니처(TransactWriteItem 등)가 SDK 타입을 노출하므로 api로 둔다.
    api(platform("software.amazon.awssdk:bom:2.60.3"))
    api("software.amazon.awssdk:dynamodb")
    // 공통 조건부 쓰기·취소 사유 판정은 foundation-dynamo를 그대로 쓴다. 자체 구현하지 않는다.
    api(project(":foundation-dynamo"))

    // TCK(testFixtures)는 어댑터 시험이 가져다 쓰는 계약 시험이다. 운영 코드에 들어가지 않는다.
    testFixturesApi("org.junit.jupiter:junit-jupiter")
    testFixturesApi("org.assertj:assertj-core")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("org.mockito:mockito-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
    // 실제 DynamoDB Local 시험(*IntegrationTest)용. foundation-dynamo와 같은 버전이다.
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // CI 로그에 시험 건수와 실패 원인이 남도록 한다(건수가 안 보이면 실행 여부를 확인할 수 없다).
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = false
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.SHORT
    }
}
