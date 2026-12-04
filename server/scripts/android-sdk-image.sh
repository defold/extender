#!/bin/sh

# Docker build settings shared by local builds and tagged worker releases.
android_sdk_image_settings() {
    case "$1" in
        android-ndk25_sdk36)
            android_sdk_stage=ndk25
            android_sdk_build_args=
            ;;
        android-ndk30_sdk37_2)
            android_sdk_stage=android-sdk
            android_sdk_build_args=$(printf '%s\n' \
                ANDROID_NDK_VERSION=30 \
                ANDROID_SDK_VERSION=37.2 \
                ANDROID_BUILD_TOOLS_VERSION=37.0.0)
            ;;
        *)
            return 1
            ;;
    esac
}
