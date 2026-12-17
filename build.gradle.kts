plugins {
    id("com.android.application") version "8.5.2"
    id("org.jetbrains.kotlin.android") version "1.9.24"
}

android {
    namespace = "eu.kanade.tachiyomi.extension.zh.noyacg"
    compileSdk = 34

    defaultConfig {
        applicationId = "eu.kanade.tachiyomi.extension.zh.noyacg"
        minSdk = 21
        targetSdk = 34
        versionCode = 1
        versionName = "1.4.1"
    }

    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.srcDirs("src")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf("META-INF/**", "kotlin/**")
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    compileOnly("com.github.tachiyomiorg:extensions-lib:1.4.2")
    compileOnly("com.github.inorichi.injekt:injekt-core:65b0440")
    compileOnly("io.reactivex:rxjava:1.3.8")
    compileOnly("com.squareup.okhttp3:okhttp:4.12.0")
    compileOnly("androidx.preference:preference-ktx:1.2.1")
}
