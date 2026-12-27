import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("rust")
}

val tauriProperties = Properties().apply {
    val propFile = file("tauri.properties")
    if (propFile.exists()) {
        propFile.inputStream().use { load(it) }
    }
}

android {
    compileSdk = 35
    buildToolsVersion = "35.0.0"
    namespace = "echo.celestine.app"
    defaultConfig {
        manifestPlaceholders["usesCleartextTraffic"] = "false"
        applicationId = "echo.celestine.app"
        minSdk = 24
        targetSdk = 35
        versionCode = tauriProperties.getProperty("tauri.android.versionCode", "1").toInt()
        versionName = tauriProperties.getProperty("tauri.android.versionName", "1.0")
    }
    buildTypes {
        getByName("debug") {
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            isDebuggable = true
            isJniDebuggable = true
            isMinifyEnabled = false
            packaging {
                jniLibs.keepDebugSymbols.add("*/arm64-v8a/*.so")
                jniLibs.keepDebugSymbols.add("*/armeabi-v7a/*.so")
                jniLibs.keepDebugSymbols.add("*/x86/*.so")
                jniLibs.keepDebugSymbols.add("*/x86_64/*.so")
            }
        }
        getByName("release") {
            // Stage 19: R8 minify DISABLED. Release builds with R8
            // force-closed immediately on the user's phone while
            // debug opened (0.14-0.18). R8 renamed/stripped most
            // AndroidX/Kotlin classes (dex 13 MB -> 2.2 MB, e.g.
            // kotlin.Unit, Intrinsics, ProcessLifecycleOwner gone
            // by name) despite broad keep rules for our/Tauri
            // packages; something reached by JNI/reflection/startup
            // broke. Reliability over size: Rust release+strip
            // still keeps the APK slim (~11 MB vs 126 MB debug).
            // Resource shrinking also OFF (dropped icon densities).
            // Match debug cleartext behaviour too: the Tauri
            // frontend origin is http://tauri.localhost
            // (useHttpsScheme=false), intercepted locally. The
            // update downloader only ever uses https GitHub URLs
            // (validated in UpdateLogic), cleartext or not.
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                *fileTree(".") {
                  include("**/*.pro")
                  exclude("build/**")
                }.files.toTypedArray()
            )
        }
    }
    // Stage 14: keep launcher icon PNGs byte-identical in release
    // (aapt2 crunching changed pixels). The public DSL no longer
    // exposes cruncherEnabled, so set it on the internal impl.
    @Suppress("DEPRECATION")
    aaptOptions {
        javaClass.getMethod("setCruncherEnabled", Boolean::class.javaPrimitiveType)
            .invoke(this, false)
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    packaging {
        resources {
            excludes += listOf("**/*.knm", "nonJvmMain/**", "META-INF/*.kotlin_module", "commonMain/**", "**/default/manifest", "**/*.kotlin_metadata", "META-INF/kotlin-project-structure-metadata.json", "META-INF/*.version", "META-INF/proguard/**")
        }
    }
    buildFeatures {
        buildConfig = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_1_8
    }
}

rust {
    rootDirRel = "../../../"
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.4")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.5.0")
}

apply(from = file("tauri.build.gradle.kts"))

configurations.all {
    resolutionStrategy {
        force("androidx.lifecycle:lifecycle-process:2.8.7")
        force("androidx.lifecycle:lifecycle-runtime:2.8.7")
        force("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
        force("androidx.lifecycle:lifecycle-common:2.8.7")
        force("androidx.lifecycle:lifecycle-viewmodel:2.8.7")
        force("androidx.lifecycle:lifecycle-viewmodel-savedstate:2.8.7")
        force("androidx.lifecycle:lifecycle-livedata-core:2.8.7")
        force("androidx.lifecycle:lifecycle-service:2.8.7")
        force("androidx.lifecycle:lifecycle-livedata:2.8.7")
        force("androidx.lifecycle:lifecycle-common-java8:2.8.7")
        force("androidx.lifecycle:lifecycle-viewmodel-android:2.8.7")
        force("androidx.lifecycle:lifecycle-runtime-android:2.8.7")
        force("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    }
}
