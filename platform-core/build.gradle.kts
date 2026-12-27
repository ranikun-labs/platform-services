import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency

plugins {
    base
}

group = "com.ranikunlabs.platform"
version = "0.1.0-SNAPSHOT"

subprojects {
    group = rootProject.group
    version = rootProject.version
}

private fun Project.declarableProjectDependencies(): Map<String, Set<String>> =
    configurations
            .filter { it.isCanBeDeclared }
            .mapNotNull { configuration ->
                val projectDependencies = configuration.dependencies
                        .withType(ProjectDependency::class.java)
                        .map { it.path }
                        .toSet()
                projectDependencies.takeIf { it.isNotEmpty() }?.let { configuration.name to it }
            }
            .toMap()

val verifyModuleBoundaries by tasks.registering {
    group = "verification"
    description = "Verifies the Platform Core host-to-feature dependency direction."

    doLast {
        val appProject = project(":app")
        // Operator-only tools are separate executables. They are not composed by app, have no bootJar, and are
        // checked below with their own rules. Only the allowlisted paths are exempt from the feature checks.
        val operatorToolPaths = setOf(":dev-ai-grant-cli", ":identity-transfer-tool")
        // Foundation modules are reusable libraries shared by features. They are not composed by app and are not
        // features, so they are excluded from the feature set below. Classification is explicit: a module is
        // foundation only when listed here. A ":foundation-*" name alone is not enough, and an unlisted one fails.
        val foundationModulePaths = setOf(":foundation-dynamo", ":foundation-outbox", ":foundation-idempotency")
        val foundationNamedPaths = subprojects.map { it.path }.filter { it.startsWith(":foundation-") }.toSet()
        check(foundationNamedPaths.all { it in foundationModulePaths }) {
            "Modules named ':foundation-*' must be listed in foundationModulePaths $foundationModulePaths; " +
                    "found $foundationNamedPaths."
        }
        check(foundationModulePaths.all { findProject(it) != null }) {
            "foundationModulePaths entries must exist as subprojects; found $foundationModulePaths."
        }
        val foundationProjects = foundationModulePaths.map { project(it) }
        val foundationProjectPaths = foundationModulePaths
        val featureProjects = subprojects.filter {
            it != appProject && it.path !in operatorToolPaths && it.path !in foundationProjectPaths
        }
        val featureProjectPaths = featureProjects.map { it.path }.toSet()
        val appProjectDependencies = appProject.declarableProjectDependencies()
                .values
                .flatten()
                .toSet()
        val platformCoreMainClasses = fileTree(rootDir) {
            include("*/src/main/**/*.java", "*/src/main/**/*.kt")
        }.filter { sourceFile ->
            val source = sourceFile.readText()
            source.contains("static void main(") || source.contains("fun main(")
        }

        check(appProject.plugins.hasPlugin("org.springframework.boot")) {
            "Platform Core app must own the executable Spring Boot plugin."
        }
        check(appProjectDependencies == featureProjectPaths) {
            "Platform Core app must compose every feature module; expected $featureProjectPaths, found $appProjectDependencies."
        }
        operatorToolPaths.forEach { toolPath ->
            val tool = project(toolPath)
            check(!appProjectDependencies.contains(toolPath)) {
                "Platform Core app must not compose operator tool $toolPath; it would enter the service artifact."
            }
            check(!tool.plugins.hasPlugin("org.springframework.boot") && tool.tasks.findByName("bootJar") == null) {
                "$toolPath must not apply the Spring Boot plugin or expose a bootJar."
            }
        }
        featureProjects.forEach { featureProject ->
            val featureDependencies = featureProject.declarableProjectDependencies()

            check(!featureProject.plugins.hasPlugin("org.springframework.boot")) {
                "${featureProject.path} must remain a library and must not apply the Spring Boot plugin."
            }
            check(featureProject.tasks.findByName("bootJar") == null) {
                "${featureProject.path} must not expose an executable bootJar deploy unit."
            }
            // Feature modules may depend on foundation modules only. Feature-to-feature and feature-to-app edges fail.
            val featureProjectDependencies = featureDependencies.values.flatten().toSet()
            check(featureProjectDependencies.all { it in foundationProjectPaths }) {
                "${featureProject.path} may depend on Platform Core projects only through foundation modules " +
                        "$foundationProjectPaths; found $featureProjectDependencies."
            }
        }
        foundationProjects.forEach { foundationProject ->
            check(!foundationProject.plugins.hasPlugin("org.springframework.boot")) {
                "${foundationProject.path} must remain a library and must not apply the Spring Boot plugin."
            }
            check(foundationProject.tasks.findByName("bootJar") == null) {
                "${foundationProject.path} must not expose an executable bootJar deploy unit."
            }
            // Foundation must not depend on features or app; it may depend on other foundation modules only.
            val foundationDependencies = foundationProject.declarableProjectDependencies().values.flatten().toSet()
            check(foundationDependencies.all { it in foundationProjectPaths }) {
                "${foundationProject.path} must depend only on foundation modules; found $foundationDependencies."
            }
        }
        check(platformCoreMainClasses.map { it.relativeTo(rootDir).invariantSeparatorsPath }.toSet() ==
                setOf(
                    "app/src/main/java/com/ranikunlabs/platform/core/PlatformCoreApplication.java",
                    "dev-ai-grant-cli/src/main/java/com/ranikunlabs/platform/devaigrant/DevAiGrantCli.java",
                    "identity-transfer-tool/src/main/java/com/ranikunlabs/platform/identity/migration/IdentityTransferOperator.java"
                )) {
            "Platform Core must have exactly one service main in app and only the registered operator mains (dev-ai-grant-cli, identity-transfer-tool); found $platformCoreMainClasses."
        }
    }
}

tasks.named("clean") {
    dependsOn(subprojects.map { "${it.path}:clean" })
}

tasks.named("assemble") {
    dependsOn(subprojects.map { "${it.path}:assemble" })
}

tasks.named("check") {
    dependsOn(subprojects.map { "${it.path}:check" })
    dependsOn(verifyModuleBoundaries)
}

tasks.named("build") {
    dependsOn(subprojects.map { "${it.path}:build" })
}

tasks.register("test") {
    group = "verification"
    description = "Runs tests for all Platform Core modules."
    dependsOn(subprojects.map { "${it.path}:test" })
}
