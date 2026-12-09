// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
}

// Googleドライブ同期によるファイルロック（Unable to delete directory）を防ぐため、
// ビルド出力先（build/）だけをローカルSSD側へ退避する。
val externalBuildRoot = System.getenv("LOCALAPPDATA")
    ?.takeIf { it.isNotBlank() }
    ?.let { file("$it/AndroidBuild/${rootProject.name}") }
    ?: file("${System.getProperty("java.io.tmpdir")}/AndroidBuild/${rootProject.name}")

layout.buildDirectory.set(externalBuildRoot.resolve("root"))
subprojects {
    layout.buildDirectory.set(externalBuildRoot.resolve(project.name))
}
