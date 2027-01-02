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

import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/** Loads a catalog from caller-supplied SDK resources. Feature definitions may come from disk or a jar. */
public final class ManifestCatalog {
    private static final Pattern ID = Pattern.compile("[a-z][a-z0-9_]*");
    private static final Set<String> FILE_KEYS = Set.of("formatVersion", "features");
    private static final Set<String> RULE_KEYS = Set.of("when", "variants", "platforms");

    private ManifestCatalog() {}

    private static boolean isId(Object value) {
        return value instanceof String name && ID.matcher(name).matches();
    }

    private static boolean isText(Object value) {
        return value instanceof String text && !text.isBlank();
    }

    private static boolean isVariant(Object value) {
        return value instanceof String name && ManifestMerger.VARIANTS.contains(name);
    }

    private static boolean isUniqueList(Object value, Predicate<Object> valid) {
        return value instanceof List<?> list && list.stream().allMatch(valid) && new HashSet<>(list).size() == list.size();
    }

    private static void validatePlatforms(Object value, String path, boolean rule) {
        if (!(value instanceof Map<?, ?> scopes) || (rule && scopes.isEmpty())) {
            throw new IllegalArgumentException(path + " must map platforms to build settings.");
        }
        for (var entry : scopes.entrySet()) {
            String location = path + "." + entry.getKey();
            if (!isText(entry.getKey()) || !(entry.getValue() instanceof Map<?, ?> fields) || (rule && fields.isEmpty())) {
                throw new IllegalArgumentException(location + " expects build settings.");
            }
            for (var field : fields.entrySet()) {
                if ("context".equals(field.getKey())) {
                    throw new IllegalArgumentException("Move settings from " + location + ".context directly under " + location + ".");
                }
                if (!(field.getKey() instanceof String key)) throw new IllegalArgumentException(location + " expects string keys.");
                String name = key.replaceFirst("_replace$", "");
                boolean valid = switch (name) {
                    case "libs", "symbols", "dynamicLibs", "frameworks" -> isUniqueList(field.getValue(), ManifestCatalog::isText);
                    default -> ManifestMerger.ORDERED_SETTINGS.contains(name) && field.getValue() instanceof List<?> list
                            && list.stream().allMatch(ManifestCatalog::isText);
                };
                if (!valid) {
                    throw new IllegalArgumentException("Invalid " + location + "." + field.getKey());
                }
                if (fields.containsKey(key + "_replace")) {
                    throw new IllegalArgumentException(location + " cannot specify both " + key + " and " + key + "_replace.");
                }
            }
        }
    }

    // A family can contain a declared architecture, or a rule can narrow a declared family.
    // Check this independently of which public or private SDK targets are installed locally.
    private static boolean overlaps(Set<?> platforms, String scope) {
        if (platforms.isEmpty() || platforms.contains("common") || scope.equals("common")) return true;
        var levels = ManifestMerger.platformLevels(scope);
        for (Object name : platforms) {
            if (levels.contains(name) || ManifestMerger.platformLevels((String) name).contains(scope)) return true;
        }
        return false;
    }

    private static void validateRules(Object value, String path, Set<?> platforms) {
        if (!(value instanceof List<?> rules)) throw new IllegalArgumentException(path + " must be a list.");
        for (int i = 0; i < rules.size(); i++) {
            String location = path + "[" + i + "]";
            if (!(rules.get(i) instanceof Map<?, ?> rule)
                    || !rule.keySet().stream().allMatch(key -> key instanceof String && RULE_KEYS.contains(key))
                    || !rule.containsKey("platforms")) {
                throw new IllegalArgumentException(location + " expects platforms and optional when and variants.");
            }
            validatePlatforms(rule.get("platforms"), location + ".platforms", true);
            for (Object scope : ((Map<?, ?>) rule.get("platforms")).keySet()) {
                if (!overlaps(platforms, (String) scope)) {
                    throw new IllegalArgumentException(location + ".platforms." + scope + " is outside the feature's supported platforms " + platforms);
                }
            }
            if (rule.containsKey("when") && (!(rule.get("when") instanceof Map<?, ?> when)
                    || !when.keySet().stream().allMatch(ManifestCatalog::isId) || !when.values().stream().allMatch(Boolean.class::isInstance))) {
                throw new IllegalArgumentException(location + ".when must map feature IDs to booleans.");
            }
            if (rule.containsKey("variants") && !isUniqueList(rule.get("variants"), ManifestCatalog::isVariant)) {
                throw new IllegalArgumentException(location + ".variants must list supported build variants.");
            }
        }
    }

    // Validate the feature language at the file boundary. Extender checks values against the target SDK.
    private static void validateFeature(Map<?, ?> feature, String path) {
        for (var entry : feature.entrySet()) {
            if (!(entry.getKey() instanceof String key)) throw new IllegalArgumentException(path + " expects string keys.");
            Object value = entry.getValue();
            boolean valid = switch (key) {
                case "id" -> isId(value);
                case "label", "labelKey", "description", "descriptionKey", "category", "exclusiveGroup" -> isText(value);
                case "buildOnly" -> value instanceof Boolean;
                case "dependsOn", "requires", "conflicts", "implementsFeature" -> isUniqueList(value, ManifestCatalog::isId);
                case "variants" -> isUniqueList(value, ManifestCatalog::isVariant);
                case "platforms" -> {
                    validatePlatforms(value, path + ".platforms", false);
                    yield true;
                }
                case "rules" -> true; // Validate after the feature's platforms, regardless of key order.
                default -> throw new IllegalArgumentException(path + " has unknown property '" + key + "'.");
            };
            if (!valid) throw new IllegalArgumentException("Invalid value for " + path + "." + key + ": " + value);
        }
        if (feature.containsKey("rules")) {
            var platforms = feature.get("platforms") instanceof Map<?, ?> map ? map.keySet() : Set.of();
            validateRules(feature.get("rules"), path + ".rules", platforms);
        }
        for (String field : List.of("label", "description")) {
            if (feature.containsKey(field) && feature.containsKey(field + "Key")) {
                throw new IllegalArgumentException(path + " cannot specify both " + field + " and " + field + "Key.");
            }
        }
    }

    @SuppressWarnings("unchecked")
    public static ManifestMerger load(Map<String, Object> sdk, Function<String, Map<String, Object>> readFeature,
                                      Collection<String> targets, Map<String, Map<String, Object>> stockVariants,
                                      UnaryOperator<String> canonicalId) {
        var context = (Map<String, Object>) sdk.get("context");
        Map<String, Map<String, Object>> definitions = new LinkedHashMap<>();
        Map<String, String> locations = new LinkedHashMap<>();
        for (String file : (List<String>) context.get("featureFiles")) {
            Map<String, Object> document;
            try {
                document = readFeature.apply(file);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(file + ".yml: " + e.getMessage(), e);
            }
            if (document == null || !Integer.valueOf(1).equals(document.get("formatVersion"))) {
                throw new IllegalArgumentException(file + ".yml requires formatVersion: 1.");
            }
            for (Object key : document.keySet()) {
                if (!(key instanceof String) || !FILE_KEYS.contains(key)) throw new IllegalArgumentException(file + ".yml has unknown property '" + key + "'.");
            }
            if (!(document.get("features") instanceof List<?> members) || members.isEmpty()) {
                throw new IllegalArgumentException(file + ".yml requires a non-empty features list.");
            }
            for (int index = 0; index < members.size(); index++) {
                String path = file + ".yml features[" + index + "]";
                if (!(members.get(index) instanceof Map<?, ?> member) || !isId(member.get("id"))) {
                    throw new IllegalArgumentException(path + " requires an explicit id matching " + ID + ".");
                }
                String id = (String) member.get("id");
                if (!id.equals(canonicalId.apply(id))) throw new IllegalArgumentException(path + " uses reserved alias '" + id + "'.");
                String previous = locations.putIfAbsent(id, path);
                if (previous != null) {
                    throw new IllegalArgumentException("Duplicate app manifest feature '" + id + "' in " + path + ", first declared in " + previous);
                }
                validateFeature(member, path + " (" + id + ")");
                definitions.put(id, (Map<String, Object>) member);
            }
        }
        return new ManifestMerger(definitions, sdk, targets, stockVariants, canonicalId);
    }
}
