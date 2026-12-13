plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.questhandlab"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.questhandlab"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"

        // Quest 3 ist ein arm64-Geraet
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    // MediaPipe-Modelle muessen unkomprimiert im APK liegen
    androidResources {
        noCompress += listOf("task", "tflite")
    }
}

dependencies {
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
}

// Laedt das Hand-Landmarker-Modell beim Build herunter, falls es fehlt.
val handModelFile = layout.projectDirectory.file("src/main/assets/hand_landmarker.task").asFile
val handModelUrl =
    "https://storage.googleapis.com/mediapipe-models/hand_landmarker/hand_landmarker/float16/1/hand_landmarker.task"

val downloadHandModel by tasks.registering {
    outputs.file(handModelFile)
    doLast {
        if (!handModelFile.exists() || handModelFile.length() < 1_000_000L) {
            handModelFile.parentFile.mkdirs()
            println("Lade hand_landmarker.task herunter ...")
            java.net.URL(handModelUrl).openStream().use { input ->
                handModelFile.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }
}

tasks.named("preBuild") {
    dependsOn(downloadHandModel)
}
