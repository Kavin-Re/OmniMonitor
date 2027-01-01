plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.omniguard.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.omniguard.app"
        minSdk = 29
        targetSdk = 36
        // CI counts up, so that an update is always newer than the installed version.
        versionCode = System.getenv("OMNI_VERSION_CODE")?.toIntOrNull()?.takeIf { it > 0 } ?: 1
        // The release workflow passes the version of the tag.
        versionName = (System.getenv("OMNI_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "0.3.0") + "-guard"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    flavorDimensions += "mode"
    productFlavors {
        create("sharedPhone") {
            dimension = "mode"
            applicationId = "com.omniguard.shared"
            versionNameSuffix = "-shared"
            buildConfigField("boolean", "SHARED_PHONE_ONLY", "true")
            resValue("string", "app_name", "OmniGuard Shared")
        }
        create("family") {
            dimension = "mode"
            applicationId = "com.omniguard.app"
            buildConfigField("boolean", "SHARED_PHONE_ONLY", "false")
            resValue("string", "app_name", "OmniGuard")
        }
    }

    // The keystore stays outside the repository. Without these variables the release build is unsigned.
    val releaseKeystore = System.getenv("OMNI_KEYSTORE")
    if (!releaseKeystore.isNullOrBlank()) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystore)
                storePassword = System.getenv("OMNI_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("OMNI_KEY_ALIAS")
                keyPassword = System.getenv("OMNI_KEY_PASSWORD")
            }
        }
        buildTypes.getByName("release").signingConfig = signingConfigs.getByName("release")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        // CI keeps only this output, and the first line of an error does not say where it came from.
        unitTests.all { it.testLogging.exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(project(":core-common"))
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.androidx.work.runtime.ktx)
    testImplementation(libs.androidx.work.testing)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.test.core)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.ui.test.junit4)
    debugImplementation(libs.androidx.ui.test.manifest)
    debugImplementation(libs.androidx.ui.tooling)
}
