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

rootProject.name = "platform-core"
include(":app", ":identity", ":shared-ai", ":shared-audit", ":dev-ai-grant-cli", ":identity-transfer-tool", ":foundation-dynamo", ":foundation-outbox", ":document-hub", ":foundation-idempotency")
