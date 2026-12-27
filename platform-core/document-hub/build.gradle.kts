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
        // 버전만 맞춘다. domain과 application은 JDK 외에 아무것도 쓰지 않는다(DocumentHubArchitectureTest).
        mavenBom(libs.spring.boot.dependencies.get().toString())
    }
}

dependencies {
    // adapter.http 전용. 앱이 이미 쓰는 묶음이라 배포본에 새 라이브러리가 들어가지 않는다.
    implementation("org.springframework.boot:spring-boot-starter-web")
    // 조건부 거래와 취소 사유 판정은 공통 모듈을 그대로 쓴다.
    implementation(project(":foundation-dynamo"))
    // 문서 허브 표의 어댑터(RPL-633). SDK 타입은 adapter.dynamodb 밖으로 나가지 않는다. 버전은 identity와 같다.
    implementation(platform("software.amazon.awssdk:bom:2.60.3"))
    implementation("software.amazon.awssdk:dynamodb")
    // Identity의 본인 확인 호출용. SDK 타입은 adapter.identity 밖으로 나가지 않는다.
    implementation("software.amazon.awssdk:lambda")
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
    // 구조 시험(DocumentHubArchitectureTest)은 앱 소스를 직접 읽는다. 앱 소스가 바뀌었는데 이 시험이 건너뛰어지지 않게 입력으로 선언한다.
    inputs.dir(rootProject.file("app/src/main"))
    inputs.dir(rootProject.file("app/src/lambda"))
}
