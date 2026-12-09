plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.1.0" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.0" apply false
}

// This project lives in OneDrive, which locks files in build/ while syncing them and breaks the
// build. Build outside the synced folder instead.
val localBuildRoot = System.getenv("LOCALAPPDATA")?.let { file("$it/gradle-builds/AirPlayReceiver") }
if (localBuildRoot != null) {
    allprojects {
        layout.buildDirectory.set(File(localBuildRoot, project.name))
    }
}
