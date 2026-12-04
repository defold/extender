#! /bin/sh
set -e

SCRIPT_DIR="$(cd "$(dirname "${0}")"; pwd)"

REGISTRY_REGION=europe-west1-docker.pkg.dev
GCP_PROJECT=extender-426409
REGISTRY_PREFIX=$REGISTRY_REGION/$GCP_PROJECT

DOCKER_REGISTRY=$REGISTRY_PREFIX/extender-public-registry
DOCKER_PS4_PRIVATE_REGISTRY=$REGISTRY_PREFIX/extender-ps4-private-registry
DOCKER_PS5_PRIVATE_REGISTRY=$REGISTRY_PREFIX/extender-ps5-private-registry
DOCKER_NINTENDO_PRIVATE_REGISTRY=$REGISTRY_PREFIX/extender-nintendo-private-registry
DOCKER_XBOX_PRIVATE_REGISTRY=$REGISTRY_PREFIX/extender-xbox-private-registry

MULTI_ARCH="linux/amd64"
[ -n "$NO_ARM64" ] || MULTI_ARCH="$MULTI_ARCH,linux/arm64"

# build env image (shared across Dockerfiles)
echo "Build env image with archs: $MULTI_ARCH"
docker buildx build --network host --load --platform $MULTI_ARCH -t $DOCKER_REGISTRY/extender-build-env:1.2.0 -t $DOCKER_REGISTRY/extender-build-env:latest -f $SCRIPT_DIR/docker/Dockerfile.build-env $SCRIPT_DIR/docker

# base images
echo "Base image with archs: $MULTI_ARCH"
docker buildx build --network host --load --platform $MULTI_ARCH -t $DOCKER_REGISTRY/extender-base-env:1.9.0 -t $DOCKER_REGISTRY/extender-base-env:latest -f $SCRIPT_DIR/docker/Dockerfile.base-env $SCRIPT_DIR/docker

build_android_ndk() {
    image_name=$1
    shift
    docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 \
        "$@" -t "$DOCKER_REGISTRY/extender-${image_name}-env:latest" \
        -f "$SCRIPT_DIR/docker/Dockerfile.android.sdk-env" "$SCRIPT_DIR/docker"
}

REQUESTED="$@"
[ -z "$REQUESTED" ] && REQUESTED="android windows web ps4 ps5 nintendo xbox linux"
for request in $REQUESTED; do
    INSTALL=""
    case $request in
        web)
            INSTALL="emsdk-406"
            ;;
        ps4)
            INSTALL="wine ps4-12500"
            ;;
        ps5)
            INSTALL="wine ps5-12000"
            ;;
        nintendo)
            INSTALL="wine nssdk-2143"
            ;;
        android)
            INSTALL="android android-ndk25_sdk36 android-ndk30_sdk37_2"
            ;;
        android-ndk*)
            INSTALL="android $request"
            ;;
        windows)
            INSTALL="wine winsdk-2022_144435207 winsdk-2026_145136231"
            ;;
        xbox)
            INSTALL="wine winsdk-2026_145136231 xbox-251002"
            ;;
        linux)
            INSTALL="linux"
            ;;
        *)
            INSTALL="$request"
            ;;
    esac
    for install in $INSTALL; do
        echo "Install $install"
        case $install in
        ps4-*)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_PS4_PRIVATE_REGISTRY/extender-${install}-env:latest -f $SCRIPT_DIR/docker/Dockerfile.$(echo $install | sed 's,-,.,')-env $SCRIPT_DIR/docker
            ;;
        ps5-*)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_PS5_PRIVATE_REGISTRY/extender-${install}-env:latest -f $SCRIPT_DIR/docker/Dockerfile.$(echo $install | sed 's,-,.,')-env $SCRIPT_DIR/docker
            ;;
        nssdk-*)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_NINTENDO_PRIVATE_REGISTRY/extender-${install}-env:latest -f $SCRIPT_DIR/docker/Dockerfile.$(echo $install | sed 's,-,.,')-env $SCRIPT_DIR/docker
            ;;
        xbox-*)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_XBOX_PRIVATE_REGISTRY/extender-${install}-env:latest -f $SCRIPT_DIR/docker/Dockerfile.$(echo $install | sed 's,-,.,')-env $SCRIPT_DIR/docker
            ;;
        wine)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_REGISTRY/extender-wine-env:1.11.0 -t $DOCKER_REGISTRY/extender-wine-env:latest -f $SCRIPT_DIR/docker/Dockerfile.wine-env $SCRIPT_DIR/docker
            ;;
        android)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_REGISTRY/extender-android-env:1.10.0 -t $DOCKER_REGISTRY/extender-android-env:latest -f $SCRIPT_DIR/docker/Dockerfile.android-env $SCRIPT_DIR/docker
            ;;
        winsdk-2026_145136231)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_REGISTRY/extender-winsdk-2026_145136231-env:1.4.0 -t $DOCKER_REGISTRY/extender-winsdk-2026_145136231-env:latest -f $SCRIPT_DIR/docker/Dockerfile.winsdk.2026_145136231-env $SCRIPT_DIR/docker
            ;;
        android-ndk25_sdk36)
            build_android_ndk "$install"
            ;;
        android-ndk30_sdk37_2)
            build_android_ndk "$install" --build-arg ANDROID_NDK_VERSION=30 --build-arg ANDROID_NDK_API_VERSION=21 \
                --build-arg ANDROID_SDK_VERSION=37.2 --build-arg ANDROID_BUILD_TOOLS_VERSION=37.0.0
            ;;
        winsdk-*|emsdk-*)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform linux/amd64 -t $DOCKER_REGISTRY/extender-${install}-env:latest -f $SCRIPT_DIR/docker/Dockerfile.$(echo $install | sed 's,-,.,')-env $SCRIPT_DIR/docker
            ;;
        linux)
            DM_PACKAGES_URL=$DM_PACKAGES_URL docker buildx build --network host --load --secret id=DM_PACKAGES_URL --platform $MULTI_ARCH -t $DOCKER_REGISTRY/extender-linux-env:latest -f $SCRIPT_DIR/docker/Dockerfile.linux-env $SCRIPT_DIR/docker
            ;;
        *)
            echo "Unknown"
            exit 1
            ;;
        esac
    done
done
