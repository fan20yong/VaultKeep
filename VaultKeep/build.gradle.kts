import java.io.File

plugins {
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.androidApplication) apply false
}

// Windows 下若项目位于中文路径，Gradle Test Worker / Android AAPT2 / jpackage 均可能因路径编码异常失败。
// 源码保持在原目录不动，仅将中间 build 目录重定向到纯 ASCII 临时目录以确保零报错构建。
allprojects {
    if (rootDir.absolutePath.any { it.code > 127 }) {
        val asciiBuildRoot = File(System.getProperty("java.io.tmpdir"), "vaultkeep-gradle-build")
        val subName = if (project == rootProject) "root" else project.path.trimStart(':').replace(':', '_')
        layout.buildDirectory.set(File(asciiBuildRoot, subName))
    }
}
