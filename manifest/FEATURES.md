# App manifest features

Extender resolves a project's engine features for one architecture and build
variant at a time. This guide describes version 1 of the feature format.
[ManifestCatalog](src/main/java/com/defold/extender/manifest/ManifestCatalog.java)
loads the definitions and
[ManifestMerger](src/main/java/com/defold/extender/manifest/ManifestMerger.java)
resolves the selected features into compiler and linker inputs.

## Which SDK decides?

Extender uses the SDK requested for the build. Bob and the editor use the
same resolver with the SDK inputs bundled in Bob for local previews.
SDK versions can differ in their defaults, features and toolchain settings.

| Input | Purpose |
| --- | --- |
| `extender/build.yml` in the SDK | Lists feature files and engine defaults |
| `extender/features/<name>.yml` | Defines selectable features and their contributions |
| `extender/features/variants/<variant>.yml` | Adjusts defaults for Debug, Release or Headless |
| `_app/app.manifest` in the upload | Supplies the project choices, platform overrides, `context.baseVariant` and optional `buildFeatures` |

The resolver selects features and dependencies before evaluating rules.
It returns the SDK variant and project settings separately. Extender merges
the SDK base, variant, native extensions and project in that order. Plain
manifests without feature choices or build options continue to use the
SDK's prebuilt `extender/variants/<variant>.appmanifest`.

## SDK defaults

List file names without the `.yml` suffix in `context.featureFiles`.
To select a feature by default, add its ID to `context.features`. The
root, `common`, platform family and architecture lists are additive.
Variant presets accept top-level `featuresAdd` and `featuresRemove`.
Only projects can use `featureOverrides`.

This SDK excerpt loads three files and selects OpenGL by default on Linux.

```yaml
context:
    featureFiles: [lua, script, graphics]
    features: [lua, script]
platforms:
    linux:
        context:
            features: [graphics_gl]
```

## Writing a feature file

Group related choices in the same file. Give each independently selectable
part its own ID. For example, this file exposes a Lua API and a library
that native code can also use directly. It assumes the SDK defines `script`.

```yaml
formatVersion: 1
features:
    - id: example_printer
      category: script
      label: Printer
      description: Exposes the printer module to Lua scripts.
      dependsOn: [script]
      requires: [example_printer_library]
      platforms:
          common: {symbols: [printer]}

    - id: example_printer_library
      category: script
      label: Printer library
      description: Links the native printer archive.
      platforms:
          common: {libs: [printer]}
```

Every file has `formatVersion: 1` and a non-empty `features` list. Each
entry needs a unique `id` matching `[a-z][a-z0-9_]*`. Keep IDs stable
when renaming a file or changing labels. Bob reserves its legacy aliases.
Quote strings such as `"off"` or `"yes"` that YAML can interpret as booleans.
Write each platform's settings explicitly. Avoid YAML anchors and aliases
in the SDK feature definitions.

For editor-visible features, choose a `category`, a short `label` and a
one-line `description` for the tooltip. Use `labelKey` or `descriptionKey`
in place of the corresponding literal when a translation is available.
The `internal` category hides a feature in the editor. Categories do not
affect resolution.

## Dependencies and alternatives

A **selected** feature contributes its own settings. A capability is **available**
when a selected feature provides it through its own ID or `implementsFeature`.
For example, selecting `lua51` in `lua.yml` keeps `lua` available to scripts
while the `lua` checkbox is clear.

Use a group name for `exclusiveGroup`. The other fields in this table
take lists of IDs, which can refer to definitions in any loaded file.

| Field | Rule |
| --- | --- |
| `dependsOn` | All listed capabilities must be available. A missing dependency suspends the feature and preserves the user's choice. It resumes when the dependencies return. |
| `requires` | Select these concrete feature IDs while the owner is active. An unavailable or explicitly disabled requirement is an error. |
| `implementsFeature` | Provide the listed capabilities, including any they implement. This alone neither selects nor disables the original features. |
| `exclusiveGroup` | At most one member can be active. A project choice can replace an inherited default. Explicitly selecting two members is an error. Selecting none is valid. |
| `conflicts` | Prohibit a pair of concrete features. Declaring the conflict on either side suffices. |

In the printer example, disabling Script suspends the Lua API. The library
stays linked if the project explicitly selects it or another active feature
requires it. Selecting the library alone never enables the API.

Use the same split for engine functionality. In `sprite.yml`,
`sprite` owns its resource and component registrations. `script_sprite`
depends on both `sprite` and `script`. In `box2d.yml`,
`physics_box2d_v3` depends on `physics` and requires `lib_box2d_v3`.

## Platforms and variants

The feature's top-level `platforms` keys declare support. Use Extender
family and architecture names. An empty entry adds no build settings.

| Feature declaration | Result |
| --- | --- |
| Omit `platforms`, or write `platforms: {}` | All targets |
| `platforms: {osx: {}, arm64-ios: {}}` | macOS and iOS devices |
| `platforms: {linux: {libs: [native]}}` | Linux only, linking `native` |
| `platforms: {common: {}, linux: {libs: [native]}}` | All targets, linking `native` only on Linux |

`variants` defaults to `[debug, release, headless]`. Limiting support
prevents selection outside that list. To make a feature **off by default**
but available for opt-in, remove it in the appropriate variant input.
For example, Headless removes the hardware graphics backends by default.
Every active feature provides its own ID as a capability. An ID such as
`graphics_backend` with `variants: []` has no directly selectable variant.
Hardware backends provide it through `implementsFeature`, so rules can
test for any hardware backend without listing every implementation.

## Conditional rules

The feature's own `platforms` block applies whenever it is selected. Each
entry in `rules` requires a non-empty `platforms` block and optionally
specifies `when` and `variants`. All matching rules apply in declaration
order. A rule can narrow where it contributes settings without changing
the feature's support. The loader rejects a rule for Linux on a feature
that supports only Apple platforms.

Each `when` entry tests a capability. A value of `true` requires it to be
available and `false` requires it to be absent. All tests must pass.
By default the owner must also be selected. These rules from
`sound_decoders.yml` choose an archive only when the Ogg decoder is active.

```yaml
rules:
    - when: {simd: true}
      platforms:
          common: {libs: [decoder_ogg]}
    - when: {simd: false}
      platforms:
          common: {libs: [decoder_ogg_nosimd]}
```

A rule that tests its own ID as `false` is a fallback. It runs when
**no implementation** provides that capability and its other tests pass.
For example, `when: {lua: false}` supplies `lua_null` only when both Lua
runtimes are absent.

Rules inherit the owner's `variants` and may narrow them. A fallback can
explicitly name variants outside that list. `graphics.yml`
uses `variants: []` for `graphics_backend` so it cannot be selected directly.
Its fallback rules supply null graphics when no hardware backend is active.

## Merging build settings

Write fields directly under each platform. The `context` wrapper belongs
in SDK and Extender manifests. All fields below take lists of strings.

| Fields | How they combine |
| --- | --- |
| `libs`, `symbols`, `dynamicLibs`, `frameworks` | Emit a shared name once. Remove it only when its last owner goes away. |
| `defines`, `flags`, `linkFlags` | Preserve argument order and repetitions. Skip defines already supplied by the target SDK. |
| `emscriptenLinkFlags`, `externalJsPorts` | Ordered Web build arguments |
| `excludeLibs`, `excludeSymbols`, `excludeJsLibs` | Explicit Extender filters for inputs supplied elsewhere |

Within **each feature or rule**, append lists in `common` → family →
architecture order. The suffix `_replace` replaces that field's inherited
list in this declaration only. An empty replacement clears it. Specifying
both forms of a field at the same scope is an error.

```yaml
platforms:
    common: {libs: [driver], symbols: [Driver]}
    linux: {libs: [linux_support]}
    arm64-linux: {libs: [arm_support], symbols_replace: [ArmDriver]}
```

On ARM64 Linux this links `driver`, `linux_support` and `arm_support` in
order and registers only `ArmDriver` from this declaration. Other features
and rules retain their own contributions.

The SDK's top-level `linkOrder` positions selected inputs among mandatory
archives and registrations when generating `build.yml`. It never selects
a feature. The resolver reads `common`, the family and the architecture
in order. Repeating a name moves it to the end of that scope's sequence.
Mandatory archives keep their order and repetitions. Optional inputs
without a position go into the generated variant.

Prefer declaring the inputs a feature owns. For example, Metal and Vulkan
can both contribute the Metal framework on macOS. Removing Metal must keep
that framework for Vulkan. Reserve explicit exclusions for inputs outside
the feature's control.

A rule supplies compiler and linker arguments only while it matches the
final selection. For example, the macOS recording features arrange for
the weak ScreenCaptureKit link flag to appear once when either is enabled.
Disabling both drops that flag. A feature cannot undo arbitrary flags
already present in the SDK or stock variant.

## Project overrides

For each ID the last choice wins. The resolver applies choices in this order.

1. SDK defaults for the target.
2. The SDK variant preset.
3. The project's top-level `featuresAdd` and `featuresRemove`.
4. The project's `featureOverrides` for `common`, the family and the architecture, in that order.

Within each override scope, `all` comes before the named variant. Adding
and removing the same ID in a single block is an error.

```yaml
featuresRemove: [simd]
featureOverrides:
    linux:
        release: {featuresAdd: [simd]}
    arm64-linux:
        all: {featuresRemove: [simd]}
```

Here Linux Release uses SIMD on x86-64. The more specific architecture
override keeps it off on ARM64, including Release.

Raw Extender overrides in the project's `platforms` block can change linker
inputs without changing feature availability.

## Build options

Mark a temporary option with `buildOnly: true`. The resolver rejects these
IDs in project choices and variant presets. Bob sends the options for a
single build in the upload's `buildFeatures` list. The resolver applies
them after project choices and before evaluating dependencies and rules.
Their compiler and linker flags follow the project's hand-written flags.

## Checking a change

Run the resolver tests from the Extender repository root with JDK 25.

```sh
./gradlew :manifest:test
```

See the [shared resolver build instructions](../README_CLIENT.md#shared-app-manifest-resolver)
to build the JAR and copy it into Bob. The [Defold SDK examples][examples]
include the JSON schema and the engine's feature definitions. The schema
checks individual files. The resolver also checks references and combinations
across files.

[examples]: https://github.com/defold/defold/tree/535f5738d00e6a5137adea4492e19e9be36b447f/share/extender/features
