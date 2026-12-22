pluginManagement {
    repositories {
        // Google이 운영하는 Maven Central 미러. Plugin Portal도 서드파티 라이브러리는 Central로 넘기므로 맨 앞에 둔다.
        // POM을 준 저장소에서 JAR도 받으므로, 뒤에 두면 Central이 JAR에 429를 줄 때 미러로 넘어가지 못한다.
        maven {
            name = "googleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        gradlePluginPortal()
        mavenCentral()
    }
    plugins {
        id("org.springframework.boot") version "3.4.5"
        id("io.spring.dependency-management") version "1.1.7"
        id("org.jetbrains.kotlin.jvm") version "1.9.25"
        id("org.jetbrains.kotlin.plugin.spring") version "1.9.25"
    }
}

dependencyResolutionManagement {
    repositories {
        // 위 pluginManagement와 같은 이유로 미러를 Central보다 먼저 둔다.
        maven {
            name = "googleMavenCentralMirror"
            url = uri("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
    }
}

rootProject.name = "gateway-app"
