plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.kotlinSerialization)
}

val buildVersion = providers.gradleProperty("vaultkeepVersion").get()
val buildNumber = providers.gradleProperty("vaultkeepBuild").get().toInt()
val generateVaultVersion by tasks.registering {
    inputs.property("version", buildVersion)
    inputs.property("number", buildNumber)
    val output = layout.buildDirectory.dir("generated/vaultVersion")
    outputs.dir(output)
    doLast {
        val file = output.get().file("com/vaultkeep/core/VaultVersion.kt").asFile
        file.parentFile.mkdirs()
        file.writeText("""
            package com.vaultkeep.core
            object VaultVersion {
                const val NAME = "$buildVersion"
                const val BUILD = $buildNumber
            }
        """.trimIndent())
    }
}

kotlin {
    sourceSets.main { kotlin.srcDir(generateVaultVersion) }
    jvmToolchain(21)
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api(libs.kotpass)
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    api(libs.okhttp)
    api(libs.zxing.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.sqlite.jdbc)
    testRuntimeOnly(libs.junit.platform.launcher)
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-Dfile.encoding=UTF-8", "-Dsun.jnu.encoding=UTF-8")
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}
