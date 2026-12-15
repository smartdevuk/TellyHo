#!/usr/bin/env bash
set -euo pipefail

project_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cache_dir="${TELLY_HO_AUDIO_CACHE:-${GRADLE_USER_HOME:-/cache}/telly-ho-audio}"
media_version=1.8.1
ffmpeg_version=6.1.7
media_sha=f3fdcb1948a603e992492615f72e29b7bbcc21296658de15b8f74efb80473542
ffmpeg_sha=bda602e66efa78163a8c6d3280b984f75e680d6fe4d521761fa8d72c816e2e08
ndk_dir="${ANDROID_HOME}/ndk/26.1.10909125"
cmake="${ANDROID_HOME}/cmake/3.22.1/bin/cmake"
script_hash="$(sha256sum "${BASH_SOURCE[0]}" | cut -d' ' -f1)"
work_dir="${cache_dir}/${media_version}-${ffmpeg_version}-${script_hash}"
generated="${project_dir}/audio-decoder/build/generated"
mkdir -p "${cache_dir}/downloads" "$work_dir" "$generated" "${project_dir}/dist"

fetch_source() {
    local filename="$1" expected="$2" url="$3"
    local destination="${cache_dir}/downloads/${filename}"
    if [ ! -f "$destination" ]; then
        if [ -f "${project_dir}/dist/${filename}" ]; then
            cp "${project_dir}/dist/${filename}" "$destination"
        else
            curl --fail --location --retry 3 "$url" -o "${destination}.part"
            mv "${destination}.part" "$destination"
        fi
    fi
    echo "$expected  $destination" | sha256sum --check --status
}

fetch_source "media3-${media_version}.tar.gz" "$media_sha" "https://codeload.github.com/androidx/media/tar.gz/refs/tags/${media_version}"
fetch_source "ffmpeg-${ffmpeg_version}.tar.xz" "$ffmpeg_sha" "https://ffmpeg.org/releases/ffmpeg-${ffmpeg_version}.tar.xz"

if [ ! -f "${work_dir}/complete" ]; then
    test -x "${ndk_dir}/toolchains/llvm/prebuilt/linux-x86_64/bin/clang"
    test -x "$cmake"
    mkdir -p "${work_dir}/media" "${work_dir}/ffmpeg" "${work_dir}/jniLibs"
    tar -xzf "${cache_dir}/downloads/media3-${media_version}.tar.gz" --strip-components=1 -C "${work_dir}/media" \
        "media-${media_version}/libraries/decoder_ffmpeg" "media-${media_version}/LICENSE"
    tar -xJf "${cache_dir}/downloads/ffmpeg-${ffmpeg_version}.tar.xz" --strip-components=1 -C "${work_dir}/ffmpeg"
    module="${work_dir}/media/libraries/decoder_ffmpeg/src/main"
    ln -sfn "${work_dir}/ffmpeg" "${module}/jni/ffmpeg"
    # Keep the upstream build reproducible, bounded in memory, and LGPL-only.
    sed -i 's/^JOBS=.*/JOBS=2/; /--disable-everything/a\    --disable-autodetect\n    --disable-gpl\n    --disable-nonfree\n    --disable-version3' "${module}/jni/build_ffmpeg.sh"
    bash "${module}/jni/build_ffmpeg.sh" "$module" "$ndk_dir" linux-x86_64 21 \
        aac ac3 eac3 mp3 mp2 dca truehd vorbis opus flac alac amrnb amrwb pcm_mulaw pcm_alaw
    for abi in armeabi-v7a arm64-v8a x86 x86_64; do
        "$cmake" -S "${module}/jni" -B "${work_dir}/cmake-${abi}" \
            -DCMAKE_TOOLCHAIN_FILE="${ndk_dir}/build/cmake/android.toolchain.cmake" \
            -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-21 -DCMAKE_BUILD_TYPE=Release
        "$cmake" --build "${work_dir}/cmake-${abi}" --parallel 2
        mkdir -p "${work_dir}/jniLibs/${abi}"
        cp "${work_dir}/cmake-${abi}/libffmpegJNI.so" "${work_dir}/jniLibs/${abi}/"
        "${ndk_dir}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip" --strip-unneeded "${work_dir}/jniLibs/${abi}/libffmpegJNI.so"
        "${ndk_dir}/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm" -D "${work_dir}/jniLibs/${abi}/libffmpegJNI.so" \
            | grep 'Java_androidx_media3_decoder_ffmpeg_FfmpegAudioDecoder_ffmpegDecode' >/dev/null
    done
    touch "${work_dir}/complete"
fi

java_dir="${generated}/java/androidx/media3/decoder/ffmpeg"
license_dir="${generated}/assets/licenses"
mkdir -p "$java_dir" "$license_dir" "${generated}/jniLibs"
for source in FfmpegLibrary FfmpegAudioRenderer FfmpegAudioDecoder FfmpegDecoderException; do
    cp "${work_dir}/media/libraries/decoder_ffmpeg/src/main/java/androidx/media3/decoder/ffmpeg/${source}.java" "$java_dir/"
done
cp -r "${work_dir}/jniLibs/." "${generated}/jniLibs/"
cp "${work_dir}/ffmpeg/COPYING.LGPLv2.1" "${license_dir}/FFmpeg-LGPL-2.1.txt"
cp "${work_dir}/ffmpeg/LICENSE.md" "${license_dir}/FFmpeg-LICENSE.txt"
cp "${work_dir}/media/LICENSE" "${license_dir}/Media3-Apache-2.0.txt"
cat > "${license_dir}/software-audio.txt" <<EOF
Telly Ho! software audio decoding uses FFmpeg ${ffmpeg_version} (LGPL-2.1-or-later)
and the AndroidX Media3 ${media_version} FFmpeg decoder module (Apache-2.0).
FFmpeg is built without GPL, nonfree or external codec libraries.
Corresponding source and build instructions: Telly-Ho-audio-sources.zip,
distributed alongside the APK. Sources: https://ffmpeg.org/ and
https://github.com/androidx/media/tree/${media_version}/libraries/decoder_ffmpeg
EOF

# Provide the exact library sources and reproducible build files with the APK.
source_bundle="${work_dir}/source-bundle"
mkdir -p "${source_bundle}/media3" "${source_bundle}/build/scripts" "${source_bundle}/build/audio-decoder/src/main"
cp "${cache_dir}/downloads/ffmpeg-${ffmpeg_version}.tar.xz" "$source_bundle/"
cp -r "${work_dir}/media/libraries/decoder_ffmpeg" "${source_bundle}/media3/"
rm -f "${source_bundle}/media3/decoder_ffmpeg/src/main/jni/ffmpeg"
cp "${work_dir}/media/LICENSE" "${source_bundle}/media3/LICENSE"
cp "${BASH_SOURCE[0]}" "${source_bundle}/build/scripts/"
cp "${project_dir}/Dockerfile" "${source_bundle}/build/"
cp "${project_dir}/audio-decoder/build.gradle.kts" "${source_bundle}/build/audio-decoder/"
cp "${project_dir}/audio-decoder/src/main/AndroidManifest.xml" "${source_bundle}/build/audio-decoder/src/main/"
cp "${license_dir}/software-audio.txt" "${source_bundle}/NOTICE.txt"
cat > "${source_bundle}/build/settings.gradle.kts" <<'EOF'
pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "TellyHoSoftwareAudio"
include(":audio-decoder")
EOF
cat > "${source_bundle}/build/build.gradle.kts" <<'EOF'
plugins { id("com.android.library") version "8.13.2" apply false }
EOF
cat > "${source_bundle}/build/gradle.properties" <<'EOF'
android.useAndroidX=true
org.gradle.jvmargs=-Xmx2g
org.gradle.workers.max=2
EOF
cat > "${source_bundle}/BUILD.txt" <<'EOF'
Build with Docker on Linux, macOS or Windows:
1. docker build -t telly-ho-audio-build build
2. docker run --rm -v <absolute path to build>:/workspace -v telly-ho-audio-cache:/cache telly-ho-audio-build bash scripts/build-audio-decoder.sh
3. docker run --rm -v <absolute path to build>:/workspace -v telly-ho-audio-cache:/cache telly-ho-audio-build gradle :audio-decoder:assembleRelease --no-daemon
The script pins and verifies the official upstream source archives. Media3's full
archive contains unrelated test media; the exact decoder module sources used here
are included under media3/. The FFmpeg source archive is included alongside it.
Compiled shared libraries appear in build/audio-decoder/build/generated/jniLibs.
The AAR appears in build/audio-decoder/build/outputs/aar/.
EOF
rm -f "${project_dir}/dist/Telly-Ho-audio-sources.zip"
(
    cd "$source_bundle"
    zip -q -r "${project_dir}/dist/Telly-Ho-audio-sources.zip" .
)
sha256sum "${project_dir}/dist/Telly-Ho-audio-sources.zip" > "${project_dir}/dist/Telly-Ho-audio-sources.zip.sha256"
echo "Software audio decoder ready: Media3 ${media_version}, FFmpeg ${ffmpeg_version}, four Android ABIs."
