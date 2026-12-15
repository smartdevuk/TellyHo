FROM gradle:8.13-jdk17
USER root
RUN apt-get update && apt-get install -y --no-install-recommends curl unzip build-essential xz-utils zip \
    && rm -rf /var/lib/apt/lists/*
ENV ANDROID_HOME=/opt/android-sdk ANDROID_SDK_ROOT=/opt/android-sdk GRADLE_USER_HOME=/cache
RUN mkdir -p /opt/android-sdk/cmdline-tools \
    && curl --fail --location --retry 3 https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip -o /tmp/android-tools.zip \
    && unzip -q /tmp/android-tools.zip -d /tmp/android-tools \
    && mv /tmp/android-tools/cmdline-tools /opt/android-sdk/cmdline-tools/pinned \
    && rm /tmp/android-tools.zip
ENV PATH="/opt/android-sdk/cmdline-tools/pinned/bin:/opt/android-sdk/platform-tools:${PATH}"
RUN yes | sdkmanager --licenses >/dev/null
RUN sdkmanager "platforms;android-36" "build-tools;35.0.0" "platform-tools" >/dev/null
RUN sdkmanager "ndk;26.1.10909125" "cmake;3.22.1" >/dev/null
WORKDIR /workspace
