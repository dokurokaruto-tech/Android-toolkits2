// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
}

// Windows の Google ドライブ同期フォルダ（D:\Drive\...）によるファイルロックを防ぐため、
// ローカル Windows 環境のみプロジェクトと同一ドライブ直下（例: D:\AndroidBuild\...）へビルド出力先を退避する。
// GitHub Actions (CI) や Linux 環境では標準の app/build をそのまま使う。
val isCi = System.getenv("CI").equals("true", ignoreCase = true)
val isWindows = System.getProperty("os.name").orEmpty().contains("Windows", ignoreCase = true)
if (!isCi && isWindows) {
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
}
