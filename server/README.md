# Server part
Server part consists of a set of Docker containers and standalone instances. The most common setup is:

* **frontend instance** runs in an empty environment and handles all incoming requests and redirects them to remote instances according to `platfrom.sdks.json` mappings that the instance downloads for an engine version. Also handle all access checks.
* **remote instances** exist per platform and platform sdk version. The remote instance run preconfigured Docker images with the necessary environment and produce engine builds for the specific platform and sdk version.
* **standalone instances** are typically used for osx/ios builder instances running on a macOS host. A standalone instance does not use a Docker image and instead have the necessary environment and jar files installed directly on the host.

The extender consists of two parts:
* **app.jar** - the main jar contains all functionality to work with network requests and making engine builds.
* **manifestmerger.jar** - a standalone jar used by app.jar to do platform manifest merging (like merging of *AndroidManifest.xml*, *Info.plist*, *PrivacyInfo.xcprivacy* manifests).

# Docker images
Extender instance should run in preconfigured environment where necessary SDKs, toolchains, environment variables are confgured. For all platforms (except MacOS/iOS) there exists Docker images where everything is set up.

## How to use ready-to-use Docker images
1. Authorize to Google Cloud
   ```sh
   gcloud auth login
   ```
2. Configure Docker to use Artifact registries
   ```sh
   gcloud auth configure-docker europe-west1-docker.pkg.dev
   ```
3. Check that everything set up correctly by pulling base image. Run
   ```sh
   docker pull europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-base-env:latest
   ```

## How to build docker images locally
**IMPORTANT NOTE**: To build multi-platform images you need to switch your Docker installation to use containerd store. Here is official instructions how to do that:
* for Docker desktop - https://docs.docker.com/go/build-multi-platform/
* for Docker engine - https://docs.docker.com/engine/storage/containerd/

Dockerfiles for the currently supported platforms can be found in `server/docker`. Dockerfiles are named according to the platform and sdk version that is used inside. For example, `Dockerfile.emsdk-2011` means that inside Emscripten sdk 2.0.11 will be installed.
The Dockerfiles contain only environment settings (e.g. no app.jar/manifestmerger.jar inside).

All available docker images can be built using the following command, run from the root of this repository:
```sh
DM_PACKAGES_URL=<url_to_packages> ./server/build-docker.sh
```
It's mandatory to provide a `DM_PACKAGES_URL` variable. Otherwise most of containers cannot be built. `DM_PACKAGES_URL` variable should contains url to the location where prebuilt platform sdks are located.

If you don't have all platform sdks (for example, you don't have consoles sdks) you can customize `build-docker.sh` script and remove all unused parts.
By default all built images tagged with `latest` version.

By default for base and Linux docker images used 2 architectures: **linux/amd64** and **linux/arm64**. If you don't want to build arm64 image you can pass `NO_ARM64=1` as part of command to skip it. Example
```sh
NO_ARM64=1 DM_PACKAGES_URL=<url_to_packages> ./server/build-docker.sh
```

### Ubuntu versions and Linux builders
The images are based on Ubuntu 24.04, except for the Visual Studio 2022 builder (`Dockerfile.winsdk.2022_144435207-env`), which stays on older 22.04 images, and the Linux builder of the engines released so far:

| Dockerfile | Image | Ubuntu | Key in `platform.sdks.json` |
| --- | --- | --- | --- |
| `Dockerfile.linux-env` | `extender-linux-env` | 22.04 | `["linux", "latest"]`, `["linux-arm64", "latest"]` |
| `Dockerfile.linux.ubuntu2404-env` | `extender-linux-ubuntu2404-env` | 24.04 | `["linux", "ubuntu2404"]`, `["linux-arm64", "ubuntu2404"]` |

`extender-linux-env` stays on `extender-base-env:1.10.0`, the last Ubuntu 22.04 base image, and `build-docker.sh` does not rebuild it: binaries linked on 24.04 can require a newer glibc than the 22.04 one. To run the `linux` profile with locally built images, pull it first, for both architectures, because the profile starts a service for each:
```sh
docker pull --platform linux/amd64 europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-linux-env:latest
docker pull --platform linux/arm64 europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-linux-env:latest
```

An engine moves to the new builder by changing its `platform.sdks.json`; the router needs the matching keys in `extender.remote-builder.platforms` first, because it falls back to `linux-latest` without them.

To run the Linux integration tests on the 24.04 image before such an engine exists:
```sh
EXTENDER_TEST_LINUX_IMAGE=europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-linux-ubuntu2404-env:latest \
    ./gradlew server:test --tests '*IntegrationTest*' -PtargetPlatforms=x86_64-linux
```

The Ubuntu 24.04 images have no zig. The server has to know that (an unset `ZIG_PATH` used to fail every build), so update the Extender jar before the images.

## How to add new Docker image with new environment
1. Place new Dockerfile in `server/docker` folder. Docker file should have name in format `Dockerfile.<platform>[.<version>]-env` (version can be optional if Dockerfile contains some common stuff for other images).
2. Depends on plaform choose right base image (for `FROM` instruction):
   1. `europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-android-env` for any **Android-based** images
   2. `europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-wine-env` for any **Windows-based** images
   3. `europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-base-env` for the rest of cases
3. Set exact version of base image in `FROM` instruction.
4. Add appropriate command to `server/build-docker.sh` script.
5. Run `server/build-docker.sh` and check that everything is built correctly.

# How to build Extender's applications
```sh
./gradlew server:bootJar
./gradlew manifestmergetool:mainJar
```
That two commands produce 2 jars that will be placed in `server/app` folder. It's ready to use jars without any additional external dependencies.

## How to run locally
Build Extender's jars (called from root directory):
```sh
./gradlew server:bootJar
./gradlew manifestmergetool:mainJar
```
If you don't have locally built images - pull it from registry:
```sh
docker compose -p extender -f server/docker/docker-compose.yml --profile <profile> pull
```
where *profile* can be:
* **all** - runs remote instances for every platform
* **android** - runs frontend instance + remote instances to build Android version
* **web** - runs frontend instance + remote instances to build Web version
* **linux** - runs frontend instance + remote instances to build Linux version
* **windows** - runs frontend instance + remote instances to build Windows version
* **consoles** - runs frontend instance + remote instances to build Nintendo Switch/PS4/PS5 versions (you should have access to private registry)
* **nintendo** - runs frontend instance + remote instances to build Nintendo Switch version (you should have access to private registry)
* **playstation** - runs frontend instance + remote instances to build PS4/PS5 versions (you should have access to private registry)
* **metrics** - runs VictoriaMetrics + Grafana as metrics backend and tool for visualization
Main command
```sh
docker compose -p extender -f server/docker/docker-compose.yml --profile <profile> up --pull never
```

Several profiles can be passed to command line. For example:
```sh
docker compose -p extender -f server/docker/docker-compose.yml --profile android --profile web --profile windows up --pull never
```
Example above runs frontend, Android, Web, Windows instances.

To stop services - Press Ctrl+C if docker compose runs in non-detached mode, or 
```sh
docker compose -p extender down
```
if docker compose was run in detached mode (e.g. '-d' flag was passed to `docker compose up` command).

## Native extension compilation cache

Android and Web builders can keep the static libraries built from extension C and C++ sources and reuse them when the same upload is built again. Enable the cache in each builder's Spring configuration and mount its directory on a persistent volume outside the job directory. Use the same `toolchain-id` across restarts of the same immutable builder environment. Change it when the compiler, system headers, or toolchain environment changes. On Web builders include the Emscripten version and the immutable SDK image/configuration in this ID.

```yaml
extender:
    extension-cache:
        directory: /var/extender/extension-cache
        toolchain-id: ndk25-sdk36-builder-v1
        max-size-bytes: 5368709120
        ttl-hours: 168
        cleanup-interval: 300000
        probe-timeout-millis: 0
        platforms:
            arm64-android: true
            wasm-web: false
            wasm_pthread-web: false
```

Each `platforms` switch defaults to `false`. Set `extender.extension-cache.platforms.<target>` to `true` to enable caching for that exact target. Configuring `directory` and `toolchain-id` also remains necessary. The Android, regular Web, and threaded Web switches operate independently.

The cache applies to `arm64-android`, `wasm-web`, and `wasm_pthread-web` builds using a Defold SDK SHA and supported compiler and archive commands. Regular and threaded Web builds have separate cache keys. Commands using Emscripten ports, include directories outside the job, the SDK and the NDK, or other unsupported inputs use the regular compilation path. A hit copies the cached `.a` into the current job. The key covers all files visible to the compiler, including the whole upload, so a change in one extension compiles the others again too. With `probe-timeout-millis` above its default of 0 the builder also runs the preprocessor, for at most that long per extension. An extension in another upload then finds the archive when the preprocessor gives the same text for it and reads files with the same content, and the match is remembered for the next request. An extension that takes longer is stored for the same upload only. An archive is stored only when its members are exactly the objects compiled for it; otherwise the job keeps the archive and the log says why it was not stored. An extension that uses `__DATE__`, `__TIME__` or `__TIMESTAMP__` is compiled without the cache; when the macro is in a header, only after a first compilation that had to fail. A Web job whose sandboxed `HOME` holds anything but caches uses the regular compilation path. Each job still links its own engine and processes any platform resources.

Enable the cache only together with the process sandbox (`extender.sandbox.enabled`), which keeps the commands of a job out of the cache directory. Keep one builder process per cache volume. Concurrent requests for the same artifact share a compilation. Every archive is stored with its SHA-256, and an entry that does not match is removed and built again. Every `cleanup-interval` milliseconds the builder removes the entries no job used for `ttl-hours`, then the least recently used ones until the cache fits `max-size-bytes`. The cache can grow past that size between two cleanups, so leave some room on the volume. The `Native extension cache:` log lines show per-extension outcomes and elapsed time, and for an extension that was not cached the reason, such as the compiler flag. The metrics are in [README_METRICS.md](README_METRICS.md).

## Structured logging
If you want to see logs in structured form you need to execute docker compose with `STRUCTURED_LOGGING=1` environment variable. For example
```sh
STRUCTURED_LOGGING=1 docker compose -f ./server/docker/docker-compose.yml --profile web up
```
For more information about structured logs: [link](https://newrelic.com/blog/how-to-relic/structured-logging)

## How to run tests
Test can be run from the root directory with
```sh
./gradlew server:test
```
Unless `-PexcludeTags=integration` is passed, this first builds `server:bootJar` and
`manifestmergetool:mainJar` into `server/app/` - the directory the test containers bind-mount.
Both are needed: the containers run `extender.jar`, and `manifestmergetool.jar` is invoked as a
subprocess by the sdk's `manifestMergeCmd` (see `IntegrationTest.buildAndroidLocalAar`). Those two
jars are declared outputs of their tasks, so deleting one from `server/app/` re-runs the task
rather than being silently reported as `UP-TO-DATE`.

During the testing local servers will be run. That's why it necessary to have prebuild docker images. There are two set of services that run:
* **test** - run for integration testing (see *IntegrationTest.java*)
* **auth-test** - run for authentication testing (see *AuthenticationTest.java*)

### On Windows

On a Windows host `./gradlew test` (or `server:test`) does not run the tests locally. It builds
`server/docker/Dockerfile.unit-test` and runs the whole non-integration suite - `:server`,
`:client` and `:manifestmergetool`, with `-PexcludeTags=integration` - inside a Linux container, so
the result matches CI. See `gradle/docker-test.gradle`. Everything is a no-op on Linux and macOS.

The container builds into `build-container/` rather than `build/` (the host Gradle daemon keeps its
own outputs open on Windows), so reports end up in e.g.
`server/build-container/reports/tests/test/index.html`.

Add `-PnoDocker` to run natively instead. This is what you need for the integration and auth tests,
which use Git Bash to drive `scripts/start-test-server.sh`:

```sh
./gradlew server:test -PnoDocker --tests '*IntegrationTest*'
```

### Speeding up local runs (Apple Silicon)

A full `server:test` builds every target across every Defold version and, on an arm64 Mac, runs
those builders emulated. A few opt-in flags cut that down for local iteration. They are all
no-ops in CI, so they do not change what CI runs.

* **Enable Rosetta first.** In Docker Desktop → Settings → General → Virtual Machine Options, use
  *Apple Virtualization framework* with *Use Rosetta for x86_64/amd64 emulation on Apple Silicon*.
  This is a prerequisite, not a tip: the Android and `x86_64-linux` builders can never be arm64
  (their toolchains are x86_64-only), so they always run emulated.

* `-PtargetPlatforms=<list>` — build only these targets, and boot only the builders they need.
  Values: `x86_64-linux`, `armv7-android`, `arm64-android`, `x86_64-android`, `wasm-web`, `x86_64-win32`.
* `-PdefoldVersions=<list>` — which Defold SDK versions to test. `latest`, `ci` (first + last, what
  CI uses), `all`, or a comma list like `1.14.2,1.13.2`.
* `-PreuseStack=true` — leave the docker stack running after the tests and reuse it next time. The
  stack is recreated automatically when `server/app/extender.jar` is rebuilt, so you never test
  stale code. Stop it by hand with `EXTENDER_KEEP_STACK=0 docker compose -p extender-test down`.
* `-PbuildSleepTimeout=500` — poll async build status every 500ms instead of the client default
  5000ms. Every build waits at least one full interval before its first status check, so with fast
  (Rosetta) builders the default turns each ~5s build into a flat 10s.

```sh
# one target, one version - 1 config and 2 containers instead of 36 configs and 8 containers
./gradlew server:test --tests '*IntegrationTest*' -PtargetPlatforms=x86_64-linux -PdefoldVersions=latest \
    -PreuseStack=true -PbuildSleepTimeout=500
```

Downloaded Defold SDKs are kept in an external docker volume (`extender-sdk-cache`) between runs, so
they are fetched once instead of on every run. This is on by default locally and off in CI; set
`EXTENDER_DEV_CACHE=0` to opt out. Remove the cache with `docker volume rm extender-sdk-cache`.

## R8 Android resource shrinking

A Defold SDK can opt into integrated R8 code/resource shrinking with the nullable
`r8ResourceShrinking: true` platform configuration field. Its `r8Cmd` must supply
`--android-resources "{{{android_resources_in}}}" "{{{android_resources_out}}}"`,
and its AAPT2 link command must omit `--proguard`. R8 receives the linked proto
archive and returns the optimized archive under the existing `compiledresources.apk`
name. A missing or invalid optimized archive fails the build.

Extender checks file references in the optimized resource table. As a compatibility
fix for R8 dropping dotted raw filenames (Defold #13398), it restores missing
uncompiled dotted raw resources only when both the input and output tables refer
to the original file. Other missing references fail the build. Resource IDs,
names, and R8's optimized table remain unchanged.

Older SDKs without the capability retain their code-only R8 path and AAPT-generated
keep rules. D8 builds keep their original archive. Resource shrinking uses the same
`_app/app.keep` opt-in as code optimization.

See [the resource regression fixture](test-data/r8-resources/README.md) for portable
unit tests and the full Bob/APK/AAB/device verification script. Deploy compatible
Extender servers before publishing SDKs that enable the new capability.

## How to debug running instance
To enable remote JVM debug need to add following additional options to entrypoint section in `./server/docker/common-services.yml` for `common_builder` service
```
-Xdebug -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005
```
Additionally in `./server/docker/docker-compose.yml` modify `expose` and `ports` of interesting service in following way:
```
    expose:
      - "5005"
    ports:
      - "5005:5005"
```
Rerun docker compose. After that you can attach to running JVM process via `localhost:5005`. For more instructions how to setup remote java debugging read documentation for your IDE. For example:
* IntelliJ - https://medium.com/@klymok.nazariy/how-to-remotely-debug-spring-boot-application-in-docker-compose-in-intellij-e9e4422dafce
* VSCode - https://code.visualstudio.com/docs/java/java-debugging

## How to release new application's versions
To release new extender application version simply need to create an new git tag:
```sh
git tag -a extender-v1.0.0 -m "Initial extender release."
```
and push it to remote repository:
```sh
git push origin extender-v1.0.0
```
It triggers appropriate GitHub workflow that build jar, test, and upload to private Maven repository.

Tags should be in the following format:
* **extender-vX.X.X** - for Extender jar. For example, extender-v2.0.0
* **manifestmergetool-vX.X.X** - for manifest merge tool. For example, manifestmergetool-v1.5.0

For more details see [application workflow](../.github/workflows/application-build.yml).

## Development snapshots
Every push to `dev` that touches Java or Gradle sources rebuilds all three jars and refreshes a
single rolling GitHub pre-release tagged **`dev-snapshot`**. The asset names are stable, so the
download URLs never change:

* https://github.com/defold/extender/releases/download/dev-snapshot/extender-snapshot.jar
* https://github.com/defold/extender/releases/download/dev-snapshot/manifestmergetool-snapshot.jar
* https://github.com/defold/extender/releases/download/dev-snapshot/extender-client-snapshot.jar

The tag is force-moved to the commit it was built from. The release notes name that commit and
list every PR merged since the newest `extender-v*` release, generated by GitHub itself so the
list matches what a real tagged release produces.
The server jar also carries its own provenance - `com.defold.extender.Version` holds `gitVersion`,
`buildTime` and `appVersion` (e.g. `2.15.2-SNAPSHOT`, the next patch after the newest
`extender-v*` tag).

Snapshots are **not** supported releases: they are unsigned, are not published to the Maven
repository, and are verified by unit tests only - the workflow runs with
`-PexcludeTags="integration"`, so the integration and auth suites (which need the full Docker
toolchain stack) only run on tagged releases.

For more details see [snapshot workflow](../.github/workflows/snapshot-release.yml).

## How to change and release new version of Docker image
As an example here is how to change Android NDK25 Docker image.
1. Make changes in `server/docker/Dockerfile.android.ndk25-env` file and save it.
2. Test locally that everything build correctly. Run
   ```sh
   ./server/build-docker.sh
   ```
   or single docker build command 
   ```sh
   DM_PACKAGES_URL=<URL_TO_PACKAGES> docker buildx build --secret id=DM_PACKAGES_URL --platform linux/amd64 -t europe-west1-docker.pkg.dev/extender-426409/extender-public-registry/extender-android-env:latest -f ./server/docker/Dockerfile.android-env ./server/docker
   ```
3. Create new git tag according to the following naming convention:
   `<platform>[.<sdk_version>]-<version>`
   For example, `android.ndk25-1.0.0`. Base part of the tag name should be the same as the middle part of Dockerfile name, e.g. if Dockerfile has name `Dockerfile.XXXX-env` than tag should have name `XXXX-<version>`.
   ```sh
   git tag -a android.ndk25-1.0.0 -m "Initial Android NDK25 Docker image."
   ```
4. Push tag to repository
   ```sh
   git push origin android.ndk25-1.0.0
   ```
Tag push triggers GitHub workflow that build and push the new Docker image to the Docker registry. For more details, see [docker workflow](../.github/workflows/docker-env-build.yml).

In case if new version of base image will be released do not forget to update tag version in `.server/build-socker.sh`.

# Deployment notes

## How to configure remote hosts
Frontend instance should run with configs that contains urls to remote hosts. For example, see `server/configs/application-local-dev-app.yml`.
Keys in `extender.remote-builder.platform` should be formed in the following way: `<platform_name>-<sdk_version>` and the mappings must have the same names as used in https://github.com/defold/defold/blob/generate-platform-sdks-mappings/share/platform.sdks.json. Here's how it works:

1. Frontend instance get a request. The request contains a sha1 matching an engine version and which platform to build.
2. Frontend instance downloads `platform.sdks.json` for the specified engine sha1.
3. Frontend instance looks into `platform.sdks.json` for information according to requested platform. For example, user try to build engine for platform `js-web`. In that case frontend instance found `["emsdk", "3155"]`.
4. Frontend instance search through `extender.remote-builder.platforms` using the keys: `<platform>-<sdk_version>` and `<platform>-latest`. If no mappings was found - frontend instance starts local build (which highly likely will fail because no appropriate environment was configured). For our example frontend instance search for `emsdk-3155` and `emsdk-latest`. 
5. Frontend instance sends a build request to the found server url.

# Testing notes
When runs integration tests on Macos at arm chips - check docker engine configuration. It's better to use `Virtual Machine option` -> `Apple Virtualization framework` with checked `Use Rosetta for x86_64/amd64 emulation on Apple Silicon` checkbox. See [Speeding up local runs](#speeding-up-local-runs-apple-silicon) for the flags that make a local run practical.
