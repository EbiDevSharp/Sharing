plugins {
    id("com.android.library")
}

android {
    defaultConfig {
        namespace = "com.ammar.sharing.web"
        compileSdk = 34
    }
    sourceSets {
        getByName("main").assets.directories.add("dist")
    }
}

// Permanent single-file v11 UI: never wipe dist/web_app or run legacy React/Bun/Parcel build.
// Just refresh dist/web_app/files_list.txt (or asset index) if list_web_files.py is present.
tasks.register<Exec>("buildWeb") {
    onlyIf { file("list_web_files.py").exists() }
    commandLine("python", "list_web_files.py")
}

tasks.named("preBuild") {
    dependsOn(tasks.named("buildWeb"))
}
