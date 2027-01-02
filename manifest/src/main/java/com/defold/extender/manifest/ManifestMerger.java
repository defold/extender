// Copyright 2020-2026 The Defold Foundation
// Copyright 2014-2020 King
// Copyright 2009-2014 Ragnar Svensson, Christian Murray
// Licensed under the Defold License version 1.0 (the "License"); you may not use
// this file except in compliance with the License.
//
// You may obtain a copy of the License, together with FAQs at
// https://www.defold.com/license
//
// Unless required by applicable law or agreed to in writing, software distributed
// under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR
// CONDITIONS OF ANY KIND, either express or implied. See the License for the
// specific language governing permissions and limitations under the License.

package com.defold.extender.manifest;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.UnaryOperator;

/** Resolves SDK and project feature selections into ordinary Extender platform settings. */
public final class ManifestMerger {
    private final List<String> targets;
    private final Map<String, EngineContext> engines = new LinkedHashMap<>();
    private final UnaryOperator<String> canonicalId;
    private final Map<String, Map<String, Object>> variantInputs;
    private final Map<String, Map<String, Boolean>> presets = new LinkedHashMap<>();
    private final Map<String, Map<String, Selection>> stockSelections = new LinkedHashMap<>();
    private final Map<String, Feature> features;
    private final Map<String, Map<String, Set<String>>> supportedCapabilities = new LinkedHashMap<>();
    private final Map<String, Object> sdkConfiguration;

    public static final List<String> VARIANTS = List.of("debug", "release", "headless");
    // The ordered archive and registration lists in build.yml are generated from these defaults.
    private static final String SDK_BASE_VARIANT = "debug";
    // These are ordered arguments, including deliberate repetitions. Only linker inputs have set semantics.
    static final List<String> ORDERED_SETTINGS = List.of("defines", "flags", "linkFlags", "emscriptenLinkFlags",
            "externalJsPorts", "excludeLibs", "excludeSymbols", "excludeJsLibs");

    public record FeatureInfo(String id, String section, String label, boolean localizedLabel, String description,
                              boolean localizedDescription, Set<String> variants, Set<String> platforms,
                              List<String> dependsOn, List<String> requires, List<String> conflicts, String exclusiveGroup,
                              boolean buildOnly) {
        public boolean supports(String target, String variant) {
            return variants.contains(variant) && supportsPlatform(target);
        }

        private boolean supportsPlatform(String target) {
            return platforms.isEmpty() || !Collections.disjoint(platforms, platformLevels(target));
        }
    }

    // The editor can repair incompatible choices after parsing the selection.
    public static final class IncompatibleFeaturesException extends IllegalArgumentException {
        private IncompatibleFeaturesException(String message) {
            super(message);
        }
    }

    private record EngineContext(Set<String> features, Map<String, Object> inputs) {}

    // Merge scopes within one feature declaration before sharing inputs with other owners.
    private record Contribution(Map<String, List<String>> names, Map<String, List<String>> replacements) {
        @SuppressWarnings("unchecked")
        static Contribution read(Map<String, Map<String, Object>> scopes, String key) {
            var names = new LinkedHashMap<String, List<String>>();
            var replacements = new LinkedHashMap<String, List<String>>();
            String replaceKey = key + "_replace";
            scopes.forEach((scope, fields) -> {
                if (fields.containsKey(key)) names.put(scope, (List<String>) fields.get(key));
                if (fields.containsKey(replaceKey)) replacements.put(scope, (List<String>) fields.get(replaceKey));
            });
            return new Contribution(names, replacements);
        }

        void forEachScope(List<String> levels, String scope, BiConsumer<String, List<String>> add) {
            if (names.isEmpty() && replacements.isEmpty()) return;
            // Start at the most specific replacement, then append any more specific lists.
            int start = levels.size() - 1;
            while (start > 0 && !replacements.containsKey(levels.get(start))) --start;
            for (int i = start; i < levels.size(); ++i) {
                String level = levels.get(i);
                var entries = replacements.getOrDefault(level, names.get(level));
                if (entries == null || entries.isEmpty()) continue;
                int rank = Math.max(i, levels.indexOf(scope));
                // A common list with platform exceptions cannot be uploaded unconditionally.
                String destination = levels.get(rank == 0 && !replacements.isEmpty() ? 1 : rank);
                add.accept(destination, entries);
            }
        }

        void collect(Map<String, String> result, List<String> levels, String scope) {
            forEachScope(levels, scope, (destination, entries) -> {
                for (String item : entries) result.putIfAbsent(item, destination);
            });
        }
    }

    private record Contributions(Contribution libs, Contribution symbols, Contribution dynamicLibs, Contribution frameworks) {
        Contributions(Map<String, Map<String, Object>> source) {
            this(Contribution.read(source, "libs"), Contribution.read(source, "symbols"),
                    Contribution.read(source, "dynamicLibs"), Contribution.read(source, "frameworks"));
        }
    }

    private record PlatformRule(Map<String, Boolean> when, Set<String> variants, Contributions contributions,
                                Map<String, Contribution> settings) {
        @SuppressWarnings("unchecked")
        static PlatformRule read(Map<String, Boolean> when, Set<String> variants, Map<String, Object> source) {
            var platforms = (Map<String, Map<String, Object>>) source.getOrDefault("platforms", Map.of());
            var settings = new LinkedHashMap<String, Contribution>();
            for (String name : ORDERED_SETTINGS) {
                var input = Contribution.read(platforms, name);
                if (!input.names.isEmpty() || !input.replacements.isEmpty()) settings.put(name, input);
            }
            return new PlatformRule(when, variants, new Contributions(platforms), settings);
        }

        Map<String, Object> fragments(Map<String, Object> sdk, List<String> levels, String scope, boolean includeArguments) {
            var changes = new LinkedHashMap<String, Map<String, List<String>>>();
            settings.forEach((name, input) -> input.forEachScope(levels, scope, (destination, values) -> {
                // Filters still remove the SDK libraries in the preset layer, even when a project adds them back.
                if (!includeArguments && !name.startsWith("exclude")) return;
                // A replacement can use the same defines as the SDK on some targets, e.g. Lua 5.1 on Web.
                if ("defines".equals(name) && sdk.get(name) instanceof List<?> provided) {
                    values = new ArrayList<>(values);
                    values.removeAll(provided);
                }
                if (!values.isEmpty()) changes.computeIfAbsent(destination, k -> new LinkedHashMap<>())
                        .computeIfAbsent(name, k -> new ArrayList<>()).addAll(values);
            }));
            return platformContexts(changes);
        }

        boolean matches(String owner, Selection selection) {
            // An explicit false tests absence of the capability, including all its providers.
            if (!Boolean.FALSE.equals(when.get(owner)) && !selection.selected.contains(owner)) return false;
            for (var condition : when.entrySet()) {
                if (selection.available.contains(condition.getKey()) != condition.getValue()) return false;
            }
            return true;
        }
    }

    private record Feature(FeatureInfo info, List<PlatformRule> rules, List<String> implementsFeature) {}

    /** Concrete selections drive linking. Available IDs also include the features those selections implement. */
    public record Selection(Set<String> selected, Set<String> available) {}

    @SuppressWarnings("unchecked")
    public ManifestMerger(Map<String, Map<String, Object>> definitions, Map<String, Object> sdk, Collection<String> targets,
                          Map<String, Map<String, Object>> stockVariants, UnaryOperator<String> canonicalId) {
        this.targets = targets.stream().distinct().sorted().toList();
        if (this.targets.isEmpty()) throw new IllegalArgumentException("Expected at least one Extender architecture.");
        this.canonicalId = canonicalId;
        this.variantInputs = Map.copyOf(stockVariants);
        var context = (Map<String, Object>) sdk.getOrDefault("context", Map.of());
        Map<String, Set<String>> conflicts = new LinkedHashMap<>();
        for (var entry : definitions.entrySet()) {
            String id = entry.getKey();
            if (!(entry.getValue().getOrDefault("conflicts", List.of()) instanceof List<?> declared)) {
                throw new IllegalStateException("conflicts must be a list for feature '" + id + "'.");
            }
            for (Object value : declared) {
                if (!(value instanceof String other) || id.equals(other) || !definitions.containsKey(other)) {
                    throw new IllegalStateException("Invalid conflict for feature '" + id + "': " + value);
                }
                conflicts.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(other);
                conflicts.computeIfAbsent(other, k -> new LinkedHashSet<>()).add(id);
            }
        }
        var sdkPlatforms = (Map<?, ?>) sdk.getOrDefault("platforms", Map.of());
        var ids = engineFeatures(context, "context", definitions.keySet());
        sdkPlatforms.forEach((name, platform) -> {
            if (platform instanceof Map<?, ?> settings && settings.get("context") instanceof Map<?, ?> scoped) {
                var selected = engineFeatures(scoped, "platforms." + name + ".context", definitions.keySet());
                if ("common".equals(name)) ids.addAll(selected);
            }
        });
        // Scope engine features exactly like libs, engineLibs and symbols, once per architecture.
        for (String target : this.targets) {
            var settings = applyPlatformSettings(Map.of("context", context), sdkPlatforms, platformLevels(target));
            var inputs = (Map<String, Object>) settings.get("context");
            var selected = Set.copyOf((List<String>) inputs.getOrDefault("features", List.of()));
            engines.put(target, new EngineContext(selected, inputs));
        }
        // A platform mapping's key order must not affect the order of libraries on another platform.
        ids.addAll(definitions.keySet());
        features = new LinkedHashMap<>();
        for (String id : ids) {
            Map<String, Object> definition = definitions.get(id);
            Set<String> variants = Set.copyOf((Collection<String>) definition.getOrDefault("variants", VARIANTS));
            // Only the feature declares support. Conditional rules can add inputs on a subset of its targets.
            var scopes = ((Map<String, ?>) definition.getOrDefault("platforms", Map.of())).keySet();
            Set<String> platforms = scopes.contains("common") ? Set.of() : Set.copyOf(scopes);
            List<PlatformRule> rules = new ArrayList<>();
            // The feature's own platform block is its unconditional first rule.
            rules.add(PlatformRule.read(Map.of(), variants, definition));
            for (var rule : (List<Map<String, Object>>) definition.getOrDefault("rules", List.of())) {
                Map<String, Boolean> when = new LinkedHashMap<>((Map<String, Boolean>) rule.getOrDefault("when", Map.of()));
                if (!definitions.keySet().containsAll(when.keySet())) {
                    throw new IllegalStateException("Unknown feature in rules for '" + id + "': " + when);
                }
                var ruleVariants = Set.copyOf((Collection<String>) rule.getOrDefault("variants", variants));
                // A fallback for an absent capability can run even if it has no selectable implementation.
                if (!Boolean.FALSE.equals(when.get(id)) && !variants.containsAll(ruleVariants)) {
                    throw new IllegalStateException("Unsupported variant in rules for '" + id + "'.");
                }
                rules.add(PlatformRule.read(when, ruleVariants, rule));
            }
            if (!(definition.getOrDefault("implementsFeature", List.of()) instanceof List<?> implemented)) {
                throw new IllegalStateException("implementsFeature must be a list for feature '" + id + "'.");
            }
            List<String> implementedIds = new ArrayList<>();
            for (Object value : implemented) {
                if (!(value instanceof String other) || !definitions.containsKey(other)) {
                    throw new IllegalStateException("Unknown implementsFeature for '" + id + "': " + value);
                }
                implementedIds.add(other);
            }
            List<String> dependsOn = List.copyOf((List<String>) definition.getOrDefault("dependsOn", List.of()));
            if (!definitions.keySet().containsAll(dependsOn)) {
                throw new IllegalStateException("Unknown feature in dependsOn for '" + id + "': " + dependsOn);
            }
            if (!(definition.getOrDefault("requires", List.of()) instanceof List<?> requires)
                    || !definitions.keySet().containsAll(requires) || requires.contains(id)) {
                throw new IllegalStateException("Invalid requires for feature '" + id + "': " + definition.get("requires"));
            }
            FeatureInfo info = new FeatureInfo(id, (String) definition.get("category"),
                    (String) definition.getOrDefault("labelKey", definition.get("label")), definition.containsKey("labelKey"),
                    (String) definition.getOrDefault("descriptionKey", definition.get("description")), definition.containsKey("descriptionKey"),
                    variants, platforms,
                    dependsOn, List.copyOf((List<String>) requires),
                    List.copyOf(conflicts.getOrDefault(id, Set.of())),
                    (String) definition.get("exclusiveGroup"),
                    Boolean.TRUE.equals(definition.get("buildOnly")));
            features.put(id, new Feature(info, rules, List.copyOf(implementedIds)));
        }
        stockVariants.forEach((variant, source) -> presets.put(variant, presetChoices(source, variant)));
        // A dependent with a common linker fragment can only apply where a provider is possible.
        for (String variant : VARIANTS) {
            var candidates = features.values().stream().map(Feature::info)
                    .filter(info -> info.variants.contains(variant)).map(FeatureInfo::id).toList();
            Map<String, Set<String>> byPlatform = new LinkedHashMap<>();
            for (String target : this.targets) {
                byPlatform.put(target, resolveDependencies(candidates, Map.of(), variant, target).available);
            }
            supportedCapabilities.put(variant, byPlatform);
            Map<String, Selection> stock = new LinkedHashMap<>();
            for (String target : this.targets) stock.put(target, selectFeatures(Map.of(), variant, target, true));
            stockSelections.put(variant, stock);
        }
        sdkConfiguration = expandSdk(sdk);
    }

    /** The base configuration consumed by Extender and by Bob's command preview. */
    public Map<String, Object> sdkConfiguration() {
        return sdkConfiguration;
    }

    // Insert between mandatory inputs without sorting those inputs. In particular a repeated
    // archive may need to occur on both sides of another archive to resolve its references.
    private static List<String> orderedInputs(List<String> mandatory, List<String> selected, Set<String> order) {
        var result = new ArrayList<>(mandatory);
        int position = 0;
        for (String name : order) {
            int existing = result.indexOf(name);
            if (existing >= 0) position = Math.max(position, existing + 1);
            else if (selected.contains(name)) result.add(position++, name);
        }
        return result;
    }

    // Use the unmodified Debug defaults for the base SDK. Inputs with no order hint stay
    // in the generated variant, so new features do not require a separate ordering entry.
    @SuppressWarnings("unchecked")
    private Map<String, Object> expandSdk(Map<String, Object> sdk) {
        if (!sdk.containsKey("linkOrder")) return sdk;
        var result = new LinkedHashMap<>(sdk);
        var order = (Map<String, Map<String, List<String>>>) result.remove("linkOrder");
        var fields = new LinkedHashSet<String>();
        order.values().forEach(scope -> fields.addAll(scope.keySet()));
        var platforms = new LinkedHashMap<>((Map<String, Object>) sdk.get("platforms"));
        result.put("platforms", platforms);
        // Emit ordered lists once per architecture, after combining all inherited scopes.
        result.put("context", withoutFields((Map<String, Object>) sdk.get("context"), fields));
        platforms.replaceAll((scope, settings) -> {
            if (!(settings instanceof Map<?, ?> layer) || !(layer.get("context") instanceof Map<?, ?> context)) return settings;
            var copy = new LinkedHashMap<>((Map<String, Object>) settings);
            copy.put("context", withoutFields((Map<String, Object>) context, fields));
            return copy;
        });
        for (String target : targets) {
            if (!(platforms.get(target) instanceof Map<?, ?> layer)) continue;
            var levels = platformLevels(target);
            var engine = engines.get(target);
            var inputs = new LinkedHashMap<>(engine.inputs);
            var base = featurePlatforms(Map.of(), SDK_BASE_VARIANT, target, true);
            var additions = engineInputs(applyPlatformSettings(Map.of(), base.platforms, levels), inputs, Map.of());
            var enabled = (Map<String, List<String>>) additions.getOrDefault("context", Map.of());
            var settings = new LinkedHashMap<>((Map<String, Object>) layer);
            var context = new LinkedHashMap<>((Map<String, Object>) settings.getOrDefault("context", Map.of()));
            for (String field : fields) {
                var names = new LinkedHashSet<String>();
                for (String scope : levels) {
                    order.getOrDefault(scope, Map.of()).getOrDefault(field, List.of()).forEach(names::addLast);
                }
                String key = field.equals("engineLibs") ? "libs" : field;
                var mandatory = (List<String>) inputs.getOrDefault(field, List.of());
                var values = orderedInputs(mandatory, enabled.getOrDefault(key, List.of()), names);
                if (values.isEmpty()) continue;
                context.put(field, values);
                inputs.put(field, values);
            }
            settings.put("context", context);
            platforms.put(target, settings);
            engines.put(target, new EngineContext(engine.features, inputs));
        }
        return result;
    }

    private static Map<String, Object> withoutFields(Map<String, Object> context, Set<String> fields) {
        var copy = new LinkedHashMap<>(context);
        copy.keySet().removeAll(fields);
        return copy;
    }

    private static Set<String> engineFeatures(Map<?, ?> context, String path, Set<String> known) {
        Set<String> ids = new LinkedHashSet<>();
        if (!context.containsKey("features")) return ids;
        if (!(context.get("features") instanceof List<?> values)) {
            throw new IllegalArgumentException(path + ".features must be a list of feature IDs.");
        }
        for (Object value : values) {
            if (!(value instanceof String id) || !known.contains(id)) {
                throw new IllegalArgumentException("Unknown engine feature '" + value + "' in " + path + ".features.");
            }
            if (!ids.add(id)) {
                throw new IllegalArgumentException("Duplicate engine feature '" + id + "' in " + path + ".features.");
            }
        }
        return ids;
    }

    private static Map<String, Boolean> readChoices(Map<String, ?> source, UnaryOperator<String> canonicalId) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        for (String key : List.of("featuresRemove", "featuresAdd")) {
            if (!source.containsKey(key)) continue;
            if (!(source.get(key) instanceof List<?> ids)) {
                throw new IllegalArgumentException(key + " must be a list of feature names.");
            }
            boolean enabled = key.equals("featuresAdd");
            for (Object value : ids) {
                if (!(value instanceof String name)) {
                    throw new IllegalArgumentException("Unknown app manifest feature in " + key + ": " + value);
                }
                String id = canonicalId.apply(name);
                Boolean previous = result.put(id, enabled);
                if (previous != null && previous != enabled) {
                    throw new IllegalArgumentException("Feature '" + id + "' appears in both featuresAdd and featuresRemove.");
                }
            }
        }
        return result;
    }

    public List<FeatureInfo> getFeatures() {
        return features.values().stream().map(Feature::info).toList();
    }

    /** Preserve build choices in the upload, including IDs introduced by a newer SDK. */
    public static List<String> buildFeatureNames(String option) {
        if (option == null || option.isBlank()) return List.of();
        return java.util.Arrays.stream(option.split(",", -1)).map(String::trim).distinct().toList();
    }

    private Set<String> parseBuildFeatures(List<?> names) {
        Set<String> ids = new LinkedHashSet<>();
        for (Object name : names) {
            if (!(name instanceof String id) || !features.containsKey(id)) {
                throw new IllegalArgumentException("Unknown feature in --build-features: '" + name + "'.");
            }
            if (!features.get(id).info.buildOnly) {
                throw new IllegalArgumentException("Feature '" + id + "' belongs in the app manifest. --build-features accepts build-only options.");
            }
            ids.add(id);
        }
        return ids;
    }

    public static List<String> platformLevels(String arch) {
        return List.of("common", arch.substring(arch.indexOf('-') + 1), arch);
    }

    public boolean hasBuildFeatures(String option, String target, String variant) {
        if (option == null || option.isBlank()) {
            return false;
        }
        return parseBuildFeatures(buildFeatureNames(option)).stream().anyMatch(id -> changesBuild(features.get(id).info, target, variant));
    }

    public boolean enabledByDefault(String id, String target, String variant) {
        return stockSelections.get(variant).get(target).selected.contains(id);
    }

    private boolean changesBuild(FeatureInfo info, String target, String variant) {
        if (target == null) return targets.stream().anyMatch(arch -> changesBuild(info, arch, variant));
        return info.supports(target, variant) && !enabledByDefault(info.id, target, variant);
    }

    private void applySelection(Map<String, Boolean> selections, Map<String, ?> scope) {
        readChoices(scope, canonicalId).forEach((id, enabled) -> {
            String key = enabled ? "featuresAdd" : "featuresRemove";
            var feature = features.get(id);
            if (feature == null) throw new IllegalArgumentException("Unknown app manifest feature in " + key + ": " + id);
            if (feature.info.buildOnly) {
                throw new IllegalArgumentException("Move '" + id + "' from " + key + " to the --build-features build option.");
            }
            selections.put(id, enabled);
        });
    }

    private Selection selectFeatures(Map<String, Boolean> edits, String variant, String target, boolean usePreset) {
        Map<String, Boolean> selections = new LinkedHashMap<>();
        if (usePreset) selections.putAll(presets.getOrDefault(variant, Map.of()));
        selections.putAll(edits);
        Set<String> defaults = engines.get(target).features;
        Set<String> requested = new LinkedHashSet<>();
        for (Feature feature : features.values()) {
            FeatureInfo info = feature.info;
            if (info.supports(target, variant) && selections.getOrDefault(info.id, defaults.contains(info.id))) {
                requested.add(info.id);
            }
        }

        // Replacing a dependency can suspend a choice in another group. Reconsider its original
        // fallback until the active project and preset choices agree with their dependencies.
        Set<String> candidates = requested;
        Set<Set<String>> seen = new LinkedHashSet<>();
        while (seen.add(candidates)) {
            Selection active = resolveDependencies(candidates, selections, variant, target);
            Set<String> editedGroups = new LinkedHashSet<>();
            Set<String> selectedGroups = new LinkedHashSet<>();
            for (String id : active.selected) {
                String group = features.get(id).info.exclusiveGroup;
                if (group == null || !selections.containsKey(id)) continue;
                selectedGroups.add(group);
                if (edits.containsKey(id)) editedGroups.add(group);
            }
            if (selectedGroups.isEmpty() && candidates == requested) return active;
            // Project choices take precedence over a preset, and both take precedence over the SDK.
            Set<String> next = new LinkedHashSet<>(requested);
            next.removeIf(id -> {
                String group = features.get(id).info.exclusiveGroup;
                return (editedGroups.contains(group) && !edits.containsKey(id))
                        || (selectedGroups.contains(group) && !selections.containsKey(id));
            });
            if (next.equals(candidates)) return active;
            candidates = next;
        }
        throw new IncompatibleFeaturesException(target + " / " + variant + ": Cyclic exclusive feature choices.");
    }

    private void addAvailable(Set<String> available, String id) {
        if (available.add(id)) {
            for (String implemented : features.get(id).implementsFeature) {
                addAvailable(available, implemented);
            }
        }
    }

    private Selection resolveDependencies(Collection<String> requested, Map<String, Boolean> explicit, String variant, String target) {
        Set<String> selected = new LinkedHashSet<>();
        Set<String> available = new LinkedHashSet<>();
        Set<String> pending = new LinkedHashSet<>(requested);
        int previous;
        do {
            previous = available.size() + pending.size();
            Set<String> required = new LinkedHashSet<>();
            for (String id : pending) {
                FeatureInfo info = features.get(id).info;
                if (!selected.contains(id) && available.containsAll(info.dependsOn)) {
                    selected.add(id);
                    if (info.supports(target, variant)) {
                        addAvailable(available, id);
                        for (String dependency : info.requires) {
                            if (!Boolean.FALSE.equals(explicit.get(dependency)) && features.get(dependency).info.supports(target, variant)) {
                                required.add(dependency);
                            }
                        }
                    }
                }
            }
            pending.addAll(required);
        } while (available.size() + pending.size() != previous);
        // Missing dependsOn capabilities suspend default and explicit choices. ProjectFeatures retains the edits.
        return new Selection(Collections.unmodifiableSet(selected), Collections.unmodifiableSet(available));
    }

    /** Whether this target supports the feature and can provide its dependsOn capabilities. */
    public boolean isSupported(String id, String target, String variant) {
        var feature = features.get(id).info;
        return feature.supports(target, variant) && supportedCapabilities.get(variant).get(target).containsAll(feature.dependsOn);
    }

    private void validateSelection(Selection selection, String target, String variant) {
        Map<String, String> groups = new LinkedHashMap<>();
        for (String id : selection.selected) {
            FeatureInfo feature = features.get(id).info;
            if (!feature.supports(target, variant)) {
                continue;
            }
            for (String other : feature.conflicts) {
                if (selection.selected.contains(other) && features.get(other).info.supports(target, variant)) {
                    throw new IncompatibleFeaturesException(target + " / " + variant + ": '" + id + "' conflicts with '" + other + "'.");
                }
            }
            for (String required : feature.requires) {
                if (!selection.selected.contains(required) || !selection.available.contains(required)) {
                    throw new IncompatibleFeaturesException(target + " / " + variant
                            + ": '" + id + "' requires '" + required + "', which is disabled or unavailable.");
                }
            }
            if (feature.exclusiveGroup != null) {
                String previous = groups.putIfAbsent(feature.exclusiveGroup, id);
                if (previous != null) {
                    throw new IncompatibleFeaturesException(target + " / " + variant + ": Choose one feature in '"
                            + feature.exclusiveGroup + "': '" + previous + "' and '" + id + "' are both enabled.");
                }
            }
        }
    }

    // Keep the order of linker inputs, including deliberate repetitions in hand-written lists.
    @SuppressWarnings("unchecked")
    private static Map<String, Object> merge(Map<String, Object> base, Map<String, Object> overrides) {
        Map<String, Object> result = new LinkedHashMap<>(base);
        overrides.forEach((key, value) -> {
            Object previous = base.get(key);
            if (value instanceof Map<?, ?>) {
                Map<String, Object> before = previous instanceof Map<?, ?> ? (Map<String, Object>) previous : Map.of();
                result.put(key, merge(before, (Map<String, Object>) value));
            } else if (value instanceof List<?> after) {
                List<Object> combined = previous instanceof List<?> before ? new ArrayList<>(before) : new ArrayList<>();
                combined.addAll(after);
                result.put(key, combined);
            } else {
                result.put(key, value);
            }
        });
        return result;
    }

    private record PlatformChanges(Map<String, Object> platforms, Map<String, Object> buildPlatforms) {}

    private static Map<String, Object> platformContexts(Map<String, Map<String, List<String>>> changes) {
        Map<String, Object> platforms = new LinkedHashMap<>();
        changes.forEach((scope, context) -> platforms.put(scope, Map.of("context", context)));
        return platforms;
    }

    // Retain the first owner's position in the link order, even when several features share an input.
    private static final class LinkInputs {
        private final Map<String, String> libs = new LinkedHashMap<>();
        private final Map<String, String> symbols = new LinkedHashMap<>();
        private final Map<String, String> dynamicLibs = new LinkedHashMap<>();
        private final Map<String, String> frameworks = new LinkedHashMap<>();

        void add(Contributions inputs, List<String> levels, String scope) {
            inputs.libs.collect(libs, levels, scope);
            inputs.symbols.collect(symbols, levels, scope);
            inputs.dynamicLibs.collect(dynamicLibs, levels, scope);
            inputs.frameworks.collect(frameworks, levels, scope);
        }

        private static void emit(Map<String, Map<String, List<String>>> result, String key,
                                 Map<String, String> values, Set<String> retained) {
            values.forEach((value, scope) -> {
                if (!retained.contains(value)) {
                    result.computeIfAbsent(scope, k -> new LinkedHashMap<>())
                            .computeIfAbsent(key, k -> new ArrayList<>()).add(value);
                }
            });
        }

        // The SDK supplies mandatory system dependencies. A preset adds only the optional
        // ones it needs. Projects can remove an optional input when its last owner goes away.
        private static void systemInputs(Map<String, Map<String, List<String>>> changes, String key, String excludeKey,
                                         Map<String, String> active, Map<String, String> stock, Object mandatory, boolean preset) {
            if (mandatory instanceof List<?> names) {
                active.keySet().removeAll(names);
                stock.keySet().removeAll(names);
            }
            emit(changes, key, active, preset ? Set.of() : stock.keySet());
            if (!preset) emit(changes, excludeKey, stock, active.keySet());
        }

        Map<String, Object> changesFrom(LinkInputs stock, boolean preset, Map<String, Object> base) {
            var changes = new LinkedHashMap<String, Map<String, List<String>>>();
            emit(changes, "libs", libs, preset ? Set.of() : stock.libs.keySet());
            emit(changes, "symbols", symbols, preset ? Set.of() : stock.symbols.keySet());
            emit(changes, "excludeLibs", stock.libs, libs.keySet());
            emit(changes, "excludeSymbols", stock.symbols, symbols.keySet());
            systemInputs(changes, "dynamicLibs", "excludeDynamicLibs", dynamicLibs, stock.dynamicLibs, base.get("dynamicLibs"), preset);
            systemInputs(changes, "frameworks", "excludeFrameworks", frameworks, stock.frameworks, base.get("frameworks"), preset);
            return platformContexts(changes);
        }
    }

    private PlatformChanges featurePlatforms(Map<String, Boolean> selections, String variant, String target, boolean preset) {
        return featurePlatforms(selections, variant, target, preset, null);
    }

    private PlatformChanges featurePlatforms(Map<String, Boolean> selections, String variant, String target,
                                             boolean preset, Selection finalSelection) {
        // Generate presets relative to build.yml, then generate project overrides relative to the selected preset.
        String baseVariant = preset ? SDK_BASE_VARIANT : variant;
        Selection stock = preset ? selectFeatures(Map.of(), baseVariant, target, false) : stockSelections.get(variant).get(target);
        Selection enabled = selections.isEmpty() && variant.equals(baseVariant) ? stock : selectFeatures(selections, variant, target, !preset);
        validateSelection(enabled, target, variant);
        var previous = new LinkInputs();
        var current = new LinkInputs();
        Map<String, Object> platforms = Map.of();
        Map<String, Object> buildPlatforms = Map.of();
        var levels = platformLevels(target);
        for (Feature feature : features.values()) {
            var info = feature.info;
            if (!info.supportsPlatform(target)) continue;
            if (info.buildOnly && !Boolean.TRUE.equals(selections.get(info.id))) continue;
            String scope = "common";
            if (!preset && !info.platforms.isEmpty()) {
                scope = info.platforms.contains(levels.get(1)) ? levels.get(1) : target;
            }
            for (PlatformRule rule : feature.rules) {
                boolean before = rule.variants.contains(baseVariant) && rule.matches(info.id, stock);
                if (before) previous.add(rule.contributions, levels, scope);
                if (!rule.variants.contains(variant) || !rule.matches(info.id, enabled)) continue;
                current.add(rule.contributions, levels, scope);
                // Emit a rule's arguments exactly once. Retained rules stay in the SDK layer, new ones
                // go in the project layer. Disabled rules never have to undo flags in a merged list.
                if ((preset || !before) && !rule.settings.isEmpty()) {
                    boolean active = finalSelection == null || rule.matches(info.id, finalSelection);
                    var fragment = rule.fragments(engines.get(target).inputs, levels, scope, active);
                    if (info.buildOnly) buildPlatforms = merge(buildPlatforms, fragment);
                    else platforms = merge(platforms, fragment);
                }
            }
        }
        return new PlatformChanges(merge(current.changesFrom(previous, preset, engines.get(target).inputs), platforms), buildPlatforms);
    }

    // An override can be shared only when every architecture inheriting it agrees.
    private Map<String, Object> sharedFeaturePlatforms(Map<String, Boolean> selections, String variant) {
        Map<String, Object> shared = new LinkedHashMap<>();
        for (String target : targets) {
            var settings = featurePlatforms(selections, variant, target, false).platforms;
            for (String scope : platformLevels(target)) {
                Object value = settings.getOrDefault(scope, Map.of());
                Object previous = shared.putIfAbsent(scope, value);
                if (previous != null && !previous.equals(value)) return null;
            }
        }
        shared.values().removeIf(Map.of()::equals);
        return shared;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Map<String, Map<String, Boolean>>> readScopes(Object overrides, List<String> levels, String variant) {
        if (!(overrides instanceof Map<?, ?> scopes)) {
            throw new IllegalArgumentException("featureOverrides must contain platform names and build variants.");
        }
        Map<String, Map<String, Map<String, Boolean>>> selections = new LinkedHashMap<>();
        for (var scope : scopes.entrySet()) {
            if (levels != null && !levels.contains(scope.getKey())) continue;
            if (!(scope.getKey() instanceof String platform) || !(scope.getValue() instanceof Map<?, ?> variants)) {
                throw new IllegalArgumentException("Expected a platform and build variants in featureOverrides.");
            }
            if (targets.stream().noneMatch(target -> platformLevels(target).contains(platform))) {
                throw new IllegalArgumentException("Unknown platform in featureOverrides: " + platform);
            }
            Map<String, Map<String, Boolean>> byVariant = new LinkedHashMap<>();
            for (var entry : variants.entrySet()) {
                if (variant != null && !"all".equals(entry.getKey()) && !variant.equals(entry.getKey())) continue;
                if (!(entry.getKey() instanceof String name) || !("all".equals(name) || VARIANTS.contains(name))
                        || !(entry.getValue() instanceof Map<?, ?> choices)
                        || !Set.of("featuresAdd", "featuresRemove").containsAll(choices.keySet())) {
                    throw new IllegalArgumentException("Invalid feature overrides for " + platform + " / " + entry.getKey() + ".");
                }
                Map<String, Boolean> values = new LinkedHashMap<>();
                applySelection(values, (Map<String, ?>) choices);
                byVariant.put(name, values);
            }
            selections.put(platform, byVariant);
        }
        return selections;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> applyPlatformSettings(Map<String, Object> settings, Map<?, ?> platforms, List<String> levels) {
        for (String level : levels) {
            if (platforms.containsKey(level)) {
                if (!(platforms.get(level) instanceof Map<?, ?> fragment)) {
                    throw new IllegalArgumentException("Expected app manifest settings for platform '" + level + "'.");
                }
                settings = merge(settings, (Map<String, Object>) fragment);
            }
        }
        return settings;
    }

    /** Parsed project choices. Editing and build-time resolution share the same scope and variant precedence. */
    public final class ProjectFeatures {
        private final Map<String, Boolean> projectChoices = new LinkedHashMap<>();
        private final Map<String, Map<String, Map<String, Boolean>>> overrides;

        private ProjectFeatures(Map<String, Object> manifest) {
            this(manifest, null, null);
        }

        private ProjectFeatures(Map<String, Object> manifest, List<String> levels, String variant) {
            applySelection(projectChoices, manifest);
            overrides = readScopes(manifest.getOrDefault("featureOverrides", Map.of()), levels, variant);
        }

        private void applyScope(Map<String, Boolean> effective, String scope, String variant) {
            if ("common".equals(scope)) effective.putAll(projectChoices);
            var values = overrides.getOrDefault(scope, Map.of());
            effective.putAll(values.getOrDefault("all", Map.of()));
            effective.putAll(values.getOrDefault(variant, Map.of()));
        }

        private Map<String, Boolean> targetChoices(List<String> levels, String variant) {
            Map<String, Boolean> effective = new LinkedHashMap<>();
            for (String scope : levels) applyScope(effective, scope, variant);
            return effective;
        }

        public Selection forTarget(String target, String variant) {
            var edits = targetChoices(platformLevels(target), variant);
            return edits.isEmpty() ? stockSelections.get(variant).get(target) : selectFeatures(edits, variant, target, true);
        }

        /** Return the explicit edits keyed by feature, scope and variant, without inherited or SDK defaults. */
        public Map<String, Map<String, Map<String, Boolean>>> explicitSettings() {
            Map<String, Map<String, Map<String, Boolean>>> settings = new LinkedHashMap<>();
            Set<String> scopes = new LinkedHashSet<>(overrides.keySet());
            scopes.add("common");
            for (String scope : scopes) {
                for (String variant : VARIANTS) {
                    Map<String, Boolean> values = new LinkedHashMap<>();
                    applyScope(values, scope, variant);
                    values.forEach((id, enabled) -> settings.computeIfAbsent(id, k -> new LinkedHashMap<>())
                            .computeIfAbsent(scope, k -> new LinkedHashMap<>()).put(variant, enabled));
                }
            }
            return settings;
        }
    }

    public ProjectFeatures parseSelections(Map<String, Object> manifest) {
        return new ProjectFeatures(manifest);
    }

    /** Keep the SDK preset and project separate so Extender can insert extensions between the two. */
    public record BuildSettings(Map<String, Object> preset, Map<String, Object> project) {}

    /** Resolve one engine job against the selected SDK. Other architectures can have different SDK definitions. */
    public BuildSettings resolveBuild(Map<String, Object> manifest, String variant, String target, List<?> buildFeatures) {
        if (!engines.containsKey(target) || !VARIANTS.contains(variant)) {
            throw new IllegalArgumentException("Unknown target or variant: " + target + " / " + variant);
        }
        var levels = platformLevels(target);
        var choices = new ProjectFeatures(manifest, levels, variant).targetChoices(levels, variant);
        parseBuildFeatures(buildFeatures).forEach(id -> choices.put(id, true));
        var selected = selectFeatures(choices, variant, target, true);
        var stock = featurePlatforms(presets.getOrDefault(variant, Map.of()), variant, target, true, selected);
        var source = variantInputs.getOrDefault(variant, Map.of());
        var preset = targetSettings(stock, levels, rawPlatforms(source), target, true);
        var project = targetSettings(featurePlatforms(choices, variant, target, false), levels, rawPlatforms(manifest), target, false);
        return new BuildSettings(preset, project);
    }

    private static Map<?, ?> rawPlatforms(Map<String, Object> manifest) {
        if (!(manifest.getOrDefault("platforms", Map.of()) instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException("platforms must contain Extender platform settings.");
        }
        return raw;
    }

    public Map<String, Object> resolveTargetSettings(Map<String, Object> manifest, String variant, String target) {
        var levels = platformLevels(target);
        var choices = new ProjectFeatures(manifest, levels, variant).targetChoices(levels, variant);
        return targetSettings(featurePlatforms(choices, variant, target, false), levels, rawPlatforms(manifest), target, false);
    }

    private Map<String, Object> targetSettings(PlatformChanges changes, List<String> levels, Map<?, ?> raw, String target, boolean preset) {
        var settings = applyPlatformSettings(Map.of(), changes.platforms, levels);
        if (preset) {
            var overrides = applyPlatformSettings(Map.of(), raw, levels);
            settings = merge(engineInputs(settings, engines.get(target).inputs, overrides), overrides);
        } else {
            settings = applyPlatformSettings(settings, raw, levels);
        }
        // Per-build compiler and linker flags follow hand-written architecture flags.
        return applyPlatformSettings(settings, changes.buildPlatforms, levels);
    }

    private Map<String, Object> scopedPlatforms(ProjectFeatures choices, String variant, Map<String, Object> raw,
                                                Set<String> buildFeatures, String buildTarget, boolean preset) {
        Map<String, Object> result = new LinkedHashMap<>(raw);
        for (String target : targets) {
            List<String> levels = platformLevels(target);
            var effective = choices.targetChoices(levels, variant);
            if (buildTarget == null || target.equals(buildTarget)) {
                buildFeatures.forEach(id -> effective.put(id, true));
            }
            var settings = targetSettings(featurePlatforms(effective, variant, target, preset), levels, raw, target, preset);
            result.remove("common");
            result.remove(levels.get(1));
            if (!settings.isEmpty()) {
                result.put(target, settings);
            }
        }
        return result;
    }

    public static boolean hasFeatureSelection(Map<String, Object> manifest) {
        return manifest.containsKey("featuresAdd") || manifest.containsKey("featuresRemove") || manifest.containsKey("featureOverrides");
    }

    private Map<String, Boolean> presetChoices(Map<String, Object> source, String variant) {
        if (!VARIANTS.contains(variant)) throw new IllegalArgumentException("Unknown SDK variant: " + variant);
        if (source.containsKey("featureOverrides")) {
            throw new IllegalArgumentException(variant + " SDK preset uses featureOverrides. Stock presets take top-level featuresAdd and featuresRemove.");
        }
        var choices = readChoices(source, UnaryOperator.identity());
        for (var entry : choices.entrySet()) {
            var feature = features.get(entry.getKey());
            if (feature == null) throw new IllegalArgumentException("Unknown SDK feature '" + entry.getKey() + "' in " + variant);
            if (feature.info.buildOnly || entry.getValue() && !feature.info.variants.contains(variant)) {
                throw new IllegalArgumentException("Invalid SDK feature '" + entry.getKey() + "' for " + variant);
            }
        }
        return choices;
    }

    // Keep ordered SDK lists intact, including repeated archives. Add only inputs the SDK doesn't already supply.
    private static Map<String, Object> engineInputs(Map<String, Object> settings, Map<?, ?> base, Map<String, Object> overrides) {
        if (!(settings.get("context") instanceof Map<?, ?> context)) return settings;
        Map<Object, Object> inputs = new LinkedHashMap<>(context);
        // A platform can exclude a common library. Leave explicit includes and patterns to Extender.
        boolean hasIncludes = context.containsKey("includeLibs")
                || overrides.get("context") instanceof Map<?, ?> extra && extra.containsKey("includeLibs");
        for (String key : List.of("libs", "engineLibs", "symbols", "frameworks", "dynamicLibs", "excludeLibs", "excludeSymbols")) {
            if (!(context.get(key) instanceof List<?> values)) continue;
            boolean libraries = key.equals("libs") || key.equals("engineLibs");
            Collection<?> missing = libraries ? new ArrayList<>(values) : new LinkedHashSet<>(values);
            if (libraries && !hasIncludes && context.get("excludeLibs") instanceof List<?> excluded) missing.removeAll(excluded);
            if (base.get(key) instanceof List<?> existing) missing.removeAll(existing);
            if (key.equals("libs") && base.get("engineLibs") instanceof List<?> engineLibs) missing.removeAll(engineLibs);
            if (key.equals("engineLibs") && base.get("libs") instanceof List<?> libs) missing.removeAll(libs);
            if (missing.isEmpty()) inputs.remove(key);
            else inputs.put(key, List.copyOf(missing));
        }
        var result = new LinkedHashMap<>(settings);
        if (inputs.isEmpty()) result.remove("context");
        else result.put("context", inputs);
        return result;
    }

    /** Expand a stock variant against the SDK's base configuration, before any project edits. */
    public Map<String, Object> resolvePreset(Map<String, Object> manifest, String variant) {
        presetChoices(manifest, variant);
        return resolve(manifest, variant, "", null, true);
    }

    public Map<String, Object> resolveManifest(Map<String, Object> manifest, String variant, String buildFeatureOption, String target) {
        return resolve(manifest, variant, buildFeatureOption, target, false);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resolve(Map<String, Object> manifest, String variant, String buildFeatureOption, String target, boolean preset) {
        Set<String> buildFeatures = parseBuildFeatures(buildFeatureNames(buildFeatureOption));
        if (buildFeatures.stream().noneMatch(id -> changesBuild(features.get(id).info, target, variant))) {
            buildFeatures = Set.of();
        }
        if (!preset && buildFeatures.isEmpty() && !hasFeatureSelection(manifest)) {
            return manifest;
        }
        var choices = new ProjectFeatures(manifest);
        Map<String, Object> overrides = new LinkedHashMap<>(manifest);
        overrides.remove("featuresAdd");
        overrides.remove("featuresRemove");
        Map<String, Object> platforms = preset || manifest.containsKey("featureOverrides") || !buildFeatures.isEmpty()
                ? null : sharedFeaturePlatforms(choices.projectChoices, variant);
        if (platforms == null) {
            Object raw = overrides.getOrDefault("platforms", Map.of());
            if (!(raw instanceof Map<?, ?>)) {
                throw new IllegalArgumentException("platforms must contain Extender platform settings.");
            }
            overrides.remove("platforms");
            overrides.remove("featureOverrides");
            platforms = scopedPlatforms(choices, variant, (Map<String, Object>) raw, buildFeatures, target, preset);
        }
        return platforms.isEmpty() ? overrides : merge(Map.of("platforms", platforms), overrides);
    }
}
