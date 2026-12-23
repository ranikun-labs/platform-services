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
        // 도메인과 서비스는 JDK만 쓴다. 외부 라이브러리는 어댑터에서만 쓰고 구조 시험이 이를 확인한다.
        mavenBom(libs.spring.boot.dependencies.get().toString())
    }
}

dependencies {
    // 문서 허브 표의 읽기 어댑터(RPL-633). SDK 타입은 adapter.dynamodb 밖으로 나가지 않는다. 버전은 identity와 같다.
    implementation(platform("software.amazon.awssdk:bom:2.60.3"))
    implementation("software.amazon.awssdk:dynamodb")
    implementation("org.slf4j:slf4j-api")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
    // 실제 DynamoDB Local 시험(*IntegrationTest)용. foundation-dynamo와 같은 버전이다.
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("platformCoreRoot", rootProject.projectDir.absolutePath)
}
