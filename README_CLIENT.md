
# Extender Client

Bob bundles the Extender client and the app manifest resolver. Set `DEFOLD` to the path of your Defold checkout.

  1. Build the client

    $ cd client
    $ ../gradlew build

  1. Set `CLIENT_VERSION` to the version just built and copy the client to Bob

    $ cp -v ./build/libs/extender-client-"${CLIENT_VERSION}".jar "$DEFOLD/com.dynamo.cr/com.dynamo.cr.bob/lib/"

The client can report live build progress through an `ExtenderProgressListener` -
see [README_BUILD_PROGRESS.md](/README_BUILD_PROGRESS.md).

## Shared app manifest resolver

Extender resolves feature selections for the engine using the requested
SDK. Bob uses the same Java 25 library for local previews and SDK generation.
Build it from the Extender repository root and copy it into Bob.

```sh
./gradlew :manifest:test :manifest:jar
cp manifest/build/libs/extender-manifest-0.1.0.jar "$DEFOLD/com.dynamo.cr/com.dynamo.cr.bob/lib/"
```

The server packages the same JAR in `BOOT-INF/lib`. The pull request
workflow uploads the standalone JAR as `extender-manifest`. Tagged server
releases include the versioned JAR and the rolling snapshot includes
`extender-manifest-snapshot.jar`.

When updating the version, remove the previous resolver JAR from Bob
and update the file name in Defold's `share/extender/CMakeLists.txt` and
`scripts/test_build_app_manifest.py`. Rebuild Bob and Bob Light.

A feature request in `_app/app.manifest` carries `context.baseVariant`,
project choices (`featuresAdd`, `featuresRemove`, `featureOverrides`),
optional per-build IDs (`buildFeatures`) and manual platform settings.
The server loads `extender/build.yml`, the feature files listed by
`context.featureFiles` in `extender/features/`, and
`extender/features/variants/<variant>.yml` from the SDK. It resolves
the SDK variant and project layers separately so native extension settings
merge in their usual position. Plain manifests still use the prebuilt
`extender/variants/<variant>.appmanifest`.
