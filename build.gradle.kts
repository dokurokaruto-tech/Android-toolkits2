// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
}

// Googleドライブ同期フォルダ（D:\Drive\...）によるファイルロックを防ぐため、
// プロジェクトと同一ドライブ直下の同期外フォルダ（例: D:\AndroidBuild\...）へビルド出力先を退避する。
// ※ C:\ と D:\ のように別ドライブにすると AGP の generateDebugUnitTestConfig が相対パス解決に失敗するため同一ルートを使う。
val projectDriveRoot = rootProject.projectDir.toPath().root?.toFile()
val externalBuildRoot = if (projectDriveRoot != null) {
    projectDriveRoot.resolve("AndroidBuild").resolve(rootProject.name)
} else {
    file("${System.getProperty("java.io.tmpdir")}/AndroidBuild/${rootProject.name}")
}

layout.buildDirectory.set(externalBuildRoot.resolve("root"))
subprojects {
    layout.buildDirectory.set(externalBuildRoot.resolve(project.name))
}
