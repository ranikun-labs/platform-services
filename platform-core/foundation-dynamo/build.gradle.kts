plugins {
    `java-library`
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
    // DynamoDbClient·TransactWriteItem 등 SDK 타입이 공개 시그니처에 노출되므로 api로 둔다.
    // 버전은 identity와 같은 BOM 2.60.3으로 맞춘다.
    api(platform("software.amazon.awssdk:bom:2.60.3"))
    api("software.amazon.awssdk:dynamodb")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("org.mockito:mockito-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
    // 실제 DynamoDB Local 시험(DynamoDbLocalConcurrencyIntegrationTest)용. 버전은 identity와 같은 1.21.4로 맞춘다.
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
