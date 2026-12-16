import java.util.Properties

plugins {
    id("com.android.application")
}

// подпись релиза: keystore.properties в корне (не в git) — storeFile, storePassword, keyAlias, keyPassword
val signing = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
    Properties().apply { f.inputStream().use { load(it) } }
}

android {
    namespace = "app.fckcensor.android"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.fckcensor.android"
        minSdk = 28
        targetSdk = 34
        versionCode = 6
        versionName = "0.2.0-fork.1"
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (signing != null) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            if (signing != null) signingConfig = signingConfigs.getByName("release")
            // классы LSPatch находят свои ресурсы и друг друга по именам — не сжимаем
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.version", "META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES",
                "META-INF/maven/**", "META-INF/*.kotlin_module", "META-INF/proguard/**", "**/module-info.class",
            )
        }
        // assets/lspatch/so/*.so — это не наши нативные библиотеки, а груз для ЯМ: не трогать
        jniLibs.useLegacyPackaging = false
    }
}

dependencies {
    // движок LSPatch: scripts/fetch-lspatch.sh
    implementation(files("libs/lspatch-core.jar"))
}

// модуль подмены (проект :module) лежит в assets приложения и вшивается в ЯМ при патче
val copyModule by tasks.registering(Copy::class) {
    dependsOn(":module:assembleRelease")
    from(project(":module").layout.buildDirectory.dir("outputs/apk/release")) {
        include("*.apk")
        rename { "module.apk" }
    }
    into(layout.projectDirectory.dir("src/main/assets"))
}
tasks.named("preBuild") { dependsOn(copyModule) }
