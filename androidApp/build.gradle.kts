plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.fireprogram.speakloop"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.fireprogram.speakloop"
        minSdk = 35
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables.useSupportLibrary = true
    }

    signingConfigs {
        val keystoreFile = providers.environmentVariable("SPEAKLOOP_KEYSTORE_FILE").orNull
        val keystorePassword = providers.environmentVariable("SPEAKLOOP_KEYSTORE_PASSWORD").orNull
        val keyAlias = providers.environmentVariable("SPEAKLOOP_KEY_ALIAS").orNull
        val keyPassword = providers.environmentVariable("SPEAKLOOP_KEY_PASSWORD").orNull

        if (listOf(keystoreFile, keystorePassword, keyAlias, keyPassword).all { !it.isNullOrBlank() }) {
            create("personalRelease") {
                storeFile = file(requireNotNull(keystoreFile))
                storePassword = keystorePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    flavorDimensions += "environment"
    productFlavors {
        create("local") {
            dimension = "environment"
            versionNameSuffix = "-local"
            manifestPlaceholders["usesCleartextTraffic"] = "true"
            buildConfigField("String", "API_BASE_URL", "\"http://127.0.0.1:8080\"")
            buildConfigField("boolean", "IS_LOCAL_QA", "true")
            // Only a physical-device evidence run may promote this to release.
            buildConfigField("boolean", "RAW_SELF_PLAYBACK_ENABLED", "true")
        }
        create("prod") {
            dimension = "environment"
            manifestPlaceholders["usesCleartextTraffic"] = "false"
            val prodBaseUrl = providers.gradleProperty("speakloop.prodBaseUrl")
                .orElse("https://speakloop.invalid")
                .get()
            require(prodBaseUrl.startsWith("https://")) {
                "speakloop.prodBaseUrl must use HTTPS"
            }
            buildConfigField("String", "API_BASE_URL", "\"$prodBaseUrl\"")
            buildConfigField("boolean", "IS_LOCAL_QA", "false")
            buildConfigField("boolean", "RAW_SELF_PLAYBACK_ENABLED", "false")
        }
    }

    buildTypes {
        create("qa") {
            initWith(getByName("debug"))
            matchingFallbacks += listOf("debug")
            isDebuggable = true
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("personalRelease")
                ?: signingConfigs.getByName("debug")
        }
        getByName("release") {
            isDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfigs.findByName("personalRelease")?.let { signingConfig = it }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf(
            "/META-INF/{AL2.0,LGPL2.1}",
            "/META-INF/LICENSE*",
            "/META-INF/NOTICE*",
        )
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    ksp {
        arg("room.schemaLocation", "$projectDir/schemas")
        arg("room.incremental", "true")
    }
}

// Keep all test components enabled. Delivery automation invokes only localQa and
// prodRelease; debug-only combinations are not release artifacts.

dependencies {
    implementation(project(":shared:contract"))

    val composeBom = platform(libs.androidx.compose.bom)
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation(libs.androidx.compose.material3)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.client.websockets)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    testImplementation(libs.junit4)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)

    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation("androidx.test:core:1.7.0")
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)

    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    "qaImplementation"(libs.androidx.compose.ui.tooling)
    "qaImplementation"(libs.androidx.compose.ui.test.manifest)
}

// AGP currently materializes the JVM test component from the local debug base
// of the qa build type. Keep the delivery-facing name stable for CI.
tasks.register("testLocalQaUnitTest") {
    group = "verification"
    description = "Runs the unit tests used by the localQa delivery variant."
    dependsOn("testLocalDebugUnitTest")
}
