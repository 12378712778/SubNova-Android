import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val hasLocalLlamaCpp = file("src/main/cpp/llama.cpp/CMakeLists.txt").exists()
val hasLocalSherpaAar = file("libs").listFiles()?.any { it.name.endsWith(".aar") } == true

val subnovaArmArch = providers.gradleProperty("subnovaArmArch").orNull?.takeIf { it.isNotBlank() }
    ?: "armv8.6-a+dotprod+fp16+fp16fml+i8mm+bf16+rcpc"
val subnovaKleidiAi = providers.gradleProperty("subnovaKleidiAi").orNull
    ?.trim()
    ?.lowercase()
    ?.takeIf { it.isNotBlank() }
    ?.toBooleanStrictOrNull()
    ?: true
val subnovaLite = providers.gradleProperty("subnovaLite").orNull
    ?.trim()
    ?.lowercase()
    ?.takeIf { it.isNotBlank() }
    ?.toBooleanStrictOrNull()
    ?: false

if (!hasLocalLlamaCpp) {
    logger.warn(
        "SubNova WARNING: app/src/main/cpp/llama.cpp/CMakeLists.txt not found; " +
            "native libsubnova_llama.so will NOT be compiled. " +
            "Clone https://github.com/ggml-org/llama.cpp into app/src/main/cpp/llama.cpp or run build_all_in_one.ps1."
    )
}

val keystoreProps = Properties().apply {
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.exists()) {
        FileInputStream(propsFile).use { load(it) }
    }
}
val releaseKeystoreFile = rootProject.file(
    keystoreProps.getProperty("storeFile")?.takeIf { it.isNotBlank() } ?: "subnova-release.jks"
)
val releaseStorePassword = keystoreProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
    ?: System.getenv("SUBNOVA_STORE_PASSWORD")?.takeIf { it.isNotBlank() }
val releaseKeyAlias = keystoreProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
    ?: System.getenv("SUBNOVA_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val releaseKeyPassword = keystoreProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }
    ?: System.getenv("SUBNOVA_KEY_PASSWORD")?.takeIf { it.isNotBlank() }
val hasReleaseSigningConfig = releaseKeystoreFile.exists() &&
    releaseStorePassword != null &&
    releaseKeyAlias != null &&
    releaseKeyPassword != null

android {
    namespace = "com.subnova.app"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.subnova.app"
        minSdk = 29
        targetSdk = 35
        versionCode = 100
        versionName = if (subnovaLite) "10.0.0-lite" else "10.0.0"
        buildConfigField("boolean", "IS_LITE_EDITION", subnovaLite.toString())

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        if (hasLocalLlamaCpp) {
            externalNativeBuild {
                cmake {
                    arguments += listOf(
                        "-DANDROID_STL=c++_shared",
                        "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
                        "-DBUILD_SHARED_LIBS=OFF",
                        "-DLLAMA_BUILD_COMMON=OFF",
                        "-DLLAMA_BUILD_TESTS=OFF",
                        "-DLLAMA_BUILD_TOOLS=OFF",
                        "-DLLAMA_BUILD_EXAMPLES=OFF",
                        "-DLLAMA_BUILD_SERVER=OFF",
                        "-DLLAMA_BUILD_APP=OFF",
                        "-DLLAMA_BUILD_MTMD=OFF",
                        "-DLLAMA_OPENSSL=OFF",
                        "-DGGML_BUILD_TESTS=OFF",
                        "-DGGML_BUILD_EXAMPLES=OFF",
                        "-DGGML_NATIVE=OFF",
                        "-DGGML_OPENMP=OFF",
                        "-DGGML_LLAMAFILE=OFF",
                        "-DGGML_CPU_REPACK=ON",
                        "-DGGML_BACKEND_DL=OFF",
                        "-DGGML_CPU_ALL_VARIANTS=OFF",
                        "-DGGML_CPU_KLEIDIAI=${if (subnovaKleidiAi) "ON" else "OFF"}",
                        "-DGGML_LTO=ON",
                        "-DGGML_VULKAN=OFF",
                        "-DGGML_CPU_ARM_ARCH=$subnovaArmArch"
                    )
                    val localKleidi = file("src/main/cpp/kleidiai-src")
                    if (localKleidi.exists() && file("src/main/cpp/kleidiai-src/CMakeLists.txt").exists()) {
                        arguments += "-DFETCHCONTENT_SOURCE_DIR_KLEIDIAI=${localKleidi.absolutePath.replace("\\", "/")}"
                    }
                }
            }
        }

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    if (hasLocalLlamaCpp) {
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    }

    signingConfigs {
        if (hasReleaseSigningConfig) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    androidResources {
        noCompress += listOf("onnx", "gguf", "bin", "txt", "part00", "part01", "part02", "part03", "part04", "part05", "part06", "part07", "part08", "part09")
        if (subnovaLite) {
            ignoreAssetsPatterns += listOf(
                "!.svn", "!.git", "!.ds_store", "!*.scc", ".*",
                "<dir>_*", "!CVS", "!thumbs.db", "!picasa.ini", "!*~",
                "!<dir>translator-hq"
            )
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigningConfig) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            pickFirsts += listOf("**/libc++_shared.so")
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("androidx.media3:media3-transformer:1.5.1")
    implementation("androidx.media3:media3-effect:1.5.1")
    implementation("androidx.media3:media3-muxer:1.5.1")
    implementation("androidx.media3:media3-common:1.5.1")
    implementation("androidx.media3:media3-container:1.5.1")

    if (hasLocalSherpaAar) {
        implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))
    } else {
        implementation("com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.5")
    }

    testImplementation("junit:junit:4.13.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
