plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    namespace = "app.tellyho.player"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.tellyho.player"
        minSdk = 26
        targetSdk = 36
        versionCode = 26
        versionName = "0.11.0"
        val repositoryId = providers.gradleProperty("updateRepositoryId").orNull.orEmpty()
        require(repositoryId.isEmpty() || repositoryId.toLongOrNull()?.let { it > 0 } == true)
        buildConfigField("String", "UPDATE_REPOSITORY_ID", "\"$repositoryId\"")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    flavorDimensions += "device"
    productFlavors {
        create("mobile") {
            dimension = "device"
            buildConfigField("boolean", "IS_FIRE_TV", "false")
            buildConfigField("boolean", "FIRE_TV_PREVIEW", "false")
        }
        create("fireTv") {
            dimension = "device"
            minSdk = 25
            versionCode = 31
            versionName = "7.8.0"
            buildConfigField("boolean", "IS_FIRE_TV", "true")
            buildConfigField("boolean", "FIRE_TV_PREVIEW", "false")
        }
    }
    signingConfigs {
        create("localRelease") {
            val path = System.getenv("TELLYHO_KEYSTORE")
            if (path != null) {
                storeFile = file(path)
                storePassword = file(System.getenv("TELLYHO_SIGNING_PASSWORD_FILE")).readText().trim()
                keyAlias = "tellyho"
                keyPassword = storePassword
            }
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("localRelease")
            isMinifyEnabled = false
        }
    }
    buildFeatures { compose = true; buildConfig = true }
    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isIncludeAndroidResources = true }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}
androidComponents {
    onVariants(selector().withBuildType("release").withFlavor("device" to "fireTv")) { variant ->
        variant.signingConfig.apply {
            enableV1Signing.set(true)
            enableV2Signing.set(true)
        }
    }
}
dependencies {
    implementation(project(":audio-decoder"))
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    val composeBom = platform("androidx.compose:compose-bom:2025.08.00")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.1")
    implementation("androidx.media3:media3-ui:1.8.1")
    implementation("androidx.work:work-runtime-ktx:2.10.3")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.3.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
    systemProperty("maven.repo.local", File(gradle.gradleUserHomeDir, "robolectric-m2").absolutePath)
    systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2")
}
