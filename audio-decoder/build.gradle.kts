plugins { id("com.android.library") }

android {
    namespace = "androidx.media3.decoder.ffmpeg"
    compileSdk = 36
    defaultConfig { minSdk = 21 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    sourceSets.getByName("main") {
        java.srcDir(layout.buildDirectory.dir("generated/java"))
        jniLibs.srcDir(layout.buildDirectory.dir("generated/jniLibs"))
        assets.srcDir(layout.buildDirectory.dir("generated/assets"))
    }
}

dependencies {
    api("androidx.media3:media3-decoder:1.8.1")
    implementation("androidx.media3:media3-exoplayer:1.8.1")
    compileOnly("androidx.annotation:annotation-jvm:1.6.0")
    compileOnly("org.checkerframework:checker-qual:3.13.0")
}

val verifyAudioDecoder by tasks.registering {
    doLast {
        val generated = layout.buildDirectory.dir("generated").get().asFile
        listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64").forEach { abi ->
            check(generated.resolve("jniLibs/$abi/libffmpegJNI.so").isFile) {
                "Software audio decoder is missing. Run scripts/build-audio-decoder.sh in the Android Docker build container."
            }
        }
        check(generated.resolve("java/androidx/media3/decoder/ffmpeg/FfmpegAudioRenderer.java").isFile)
        listOf("FFmpeg-LGPL-2.1.txt", "FFmpeg-LICENSE.txt", "Media3-Apache-2.0.txt", "software-audio.txt").forEach { notice ->
            check(generated.resolve("assets/licenses/$notice").isFile) { "Missing software audio licence: $notice" }
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(verifyAudioDecoder) }
