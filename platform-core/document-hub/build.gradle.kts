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

    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.tngtech.archunit:archunit-junit5:1.3.0")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("platformCoreRoot", rootProject.projectDir.absolutePath)
}
