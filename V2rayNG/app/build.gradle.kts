import com.android.build.api.variant.BuildConfigField
import com.android.build.api.variant.FilterConfiguration

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    id("com.jaredsburrows.license")
}

android {
    namespace = "com.v2ray.ang"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    // The NDK strips the prebuilt jniLibs, so its version is part of the output
    // bytes. The default is the NDK the F-Droid source build installs; that
    // workflow does not pass -PNDK_VERSION. Play CI does, and selects its own.
    // See docs/reproducible-build.md.
    ndkVersion = providers.gradleProperty("NDK_VERSION").getOrElse("29.0.14206865")

    defaultConfig {
        applicationId = "com.v2ray.ang"
        minSdk = 24
        targetSdk = 37
        versionCode = 770
        versionName = "2.4.10"

        val abiFilterList = providers.gradleProperty("ABI_FILTERS").orNull?.split(';')
        splits {
            abi {
                isEnable = true
                reset()
                if (!abiFilterList.isNullOrEmpty()) {
                    include(*abiFilterList.toTypedArray())
                } else {
                    include(
                        "arm64-v8a",
                        "armeabi-v7a",
                        "x86_64",
                        "x86"
                    )
                }
                isUniversalApk = abiFilterList.isNullOrEmpty()
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Every build of this app ships the Xray core. Utils.isXray() used to
        // infer that from the application ID starting with "com.v2ray.ang",
        // which silently turned it off for any other ID and changed the local
        // proxy ports and inbounds.
        buildConfigField("boolean", "XRAY_CORE", "true")
    }

    buildTypes {
        release {
            // R8 shrinks and optimizes the release build, as F-Droid asked for
            // (fdroiddata!53571), without renaming anything (-dontobfuscate in
            // proguard-rules.pro). What the app reaches by name at runtime, such
            // as Gson-mapped classes and JNI entry points, is kept there too.
            // Resource shrinking stays off.
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions.add("distribution")
    productFlavors {
        create("fdroid") {
            dimension = "distribution"
            // This fork's own ID, not upstream's com.v2ray.ang.fdroid: F-Droid
            // requires forks to use a fresh ID, and sharing upstream's would
            // make the two builds fail to install over each other.
            applicationId = "io.github.acidefluorhydrique.v2rayng"
            buildConfigField("String", "DISTRIBUTION", "\"F-Droid\"")
            // F-Droid clients deliver updates; F-Droid's inclusion policy does
            // not allow an app to fetch its own updates without opt-in.
            buildConfigField("boolean", "UPDATE_CHECK_ENABLED", "false")
            // Upstream's "Promotion" drawer entry opens a third-party page whose
            // address is stored base64-encoded (AppConfig.APP_PROMOTION_URL).
            // This build does not carry it.
            buildConfigField("boolean", "PROMOTION_ENABLED", "false")
            // The app's own requests (subscriptions, geo files, the per-app list) never
            // switch to a direct connection silently: see handler/FetchRoutePolicy.kt.
            buildConfigField("boolean", "STRICT_PROXY_FETCH", "true")
        }
        create("playstore") {
            dimension = "distribution"
            buildConfigField("String", "DISTRIBUTION", "\"Play Store\"")
            buildConfigField("boolean", "UPDATE_CHECK_ENABLED", "true")
            buildConfigField("boolean", "PROMOTION_ENABLED", "true")
            buildConfigField("boolean", "STRICT_PROXY_FETCH", "false")
        }
    }

    sourceSets {
        getByName("main") {
            jniLibs.directories.add("libs")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    androidResources {
        generateLocaleConfig = true
        localeFilters += listOf(
            "en",
            "zh-rCN",
            "zh-rTW",
            "vi",
            "ru",
            "fa",
            "ar",
            "az",
            "bn",
            "bqi-rIR",
            "pt-rBR",
            "pt-rPT",
            "ps"
        )
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // The Android Gradle Plugin otherwise adds the dependency list to the
    // signing block of every signed APK, encrypted with a Google public key,
    // so only Google can read it. F-Droid and IzzyOnDroid flag that block as
    // an opaque blob nobody else can audit.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    testOptions {
        unitTests.all {
            it.useJUnitPlatform()
            // Treat Jupiter discovery warnings as failures: JUnit 4 failed on an invalid @Test
            // method, such as one that returns a value, while Jupiter only warns and skips it.
            // The key is @API(status = EXPERIMENTAL) in JUnit 6; after a JUnit upgrade, check
            // that a temporary `@Test fun probe() = 1` still fails the unit test task.
            it.systemProperty("junit.platform.discovery.issue.severity.critical", "WARNING")
        }
    }

}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

androidComponents {
    onVariants { variant ->
        val isFdroid = variant.productFlavors.any { it.first == "distribution" && it.second == "fdroid" }
        val distribution = if (isFdroid) "F-Droid" else "Play Store"
        checkNotNull(variant.buildConfigFields) { "BuildConfig must be enabled for ${variant.name}" }.put(
            "DISTRIBUTION",
            BuildConfigField("String", "\"$distribution\"", null)
        )
        val distributionSuffix = if (isFdroid) "-fdroid" else ""
        // F-Droid clients offer the highest version code a device can run, and
        // a 64-bit device also runs the 32-bit build, so each 64-bit build ranks
        // above its 32-bit counterpart. Upstream's offsets are the reverse.
        val abiVersionCodes = if (isFdroid) {
            mapOf("armeabi-v7a" to 1, "arm64-v8a" to 2, "x86" to 3, "x86_64" to 4, "universal" to 0)
        } else {
            mapOf("armeabi-v7a" to 2, "arm64-v8a" to 1, "x86" to 4, "x86_64" to 3, "universal" to 0)
        }

        variant.outputs.forEach { output ->
            val abi = output.filters.firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier ?: "universal"
            output.outputFileName.set(output.versionName.map { versionName ->
                "v2rayNG_${versionName}${distributionSuffix}_${abi}.apk"
            })

            val abiVersionCode = abiVersionCodes[abi] ?: return@forEach
            val baseVersionCode = output.versionCode.get()
            // Preserve the published version-code ranges for in-place updates.
            output.versionCode.set(
                if (isFdroid) 5_000_000 + 100 * baseVersionCode + abiVersionCode
                else 4_000_000 + baseVersionCode
            )
        }
    }
}

dependencies {
    // Core Libraries
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar", "*.jar"))))

    // AndroidX Core Libraries
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    // Compose Libraries
    implementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(platform(libs.androidx.compose.bom))

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.tv.material)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.coil.compose)

    debugImplementation(libs.androidx.compose.ui.tooling)

    // Data and Storage Libraries
    implementation(libs.mmkv.static)
    implementation(libs.gson)
    implementation(libs.okhttp)

    // Reactive and Utility Libraries
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)

    // QR Code: CameraX + ZXing
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.compose)
    implementation(libs.core) // zxing core

    // AndroidX Lifecycle and Architecture Components
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.lifecycle.viewmodel.compose)

    // Background Task Libraries
    implementation(libs.work.runtime.ktx)
    implementation(libs.work.multiprocess)

    // Reorderable list
    implementation(libs.reorderable)

    // Testing Libraries
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    testImplementation(libs.mockito.core)
    testImplementation(libs.mockito.kotlin)
    coreLibraryDesugaring(libs.desugar.jdk.libs)
}
