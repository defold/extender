package com.defold.extender.services;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The report gradle-failure-report.gradle writes when the dependency resolution build fails: for
 * each failure, the exception types behind it (every cause and its superclasses)
 * and the HTTP statuses its repositories answered with.
 */
final class GradleFailureReport {
    private static final Logger LOGGER = LoggerFactory.getLogger(GradleFailureReport.class);

    private static final Set<String> USER_ERROR_TYPES = Set.of(
        // every repository answered that the module version does not exist
        "org.gradle.internal.resolve.ModuleVersionNotFoundException",
        // the module offers no variant the build can use, or the version constraints conflict
        "org.gradle.internal.component.resolution.failure.exception.AbstractResolutionFailureException",
        "org.gradle.internal.resolve.ArtifactNotFoundException",
        // a support library era artifact Jetifier cannot rewrite
        "com.android.tools.build.jetifier.processor.transform.bytecode.AmbiguousStringJetifierException",
        // the build script is a fixed template, so one that does not evaluate fails on the
        // dependencies or repositories an extension put into it
        "org.gradle.api.IllegalDependencyNotation",
        "org.gradle.api.InvalidUserDataException",
        "org.gradle.api.InvalidUserCodeException",
        // a repository whose credentials only the developer's machine has
        "org.gradle.api.internal.provider.MissingValueException",
        // an unknown project or configuration
        "org.gradle.api.UnknownDomainObjectException",
        "org.gradle.internal.typeconversion.TypeConversionException",
        // a syntax error, an unknown method or property
        "groovy.lang.GroovyRuntimeException");

    // a repository that could not be read: Gradle reports a module as missing only when every
    // repository answered, so these never come with a project error that is certain
    private static final Set<String> INFRASTRUCTURE_TYPES = Set.of(
        // the plugins of the template, the errors of an extension's own lines come without it
        "org.gradle.api.ProjectConfigurationException",
        "java.io.IOException");

    private static final String REPOSITORY_FAILURE = "org.gradle.api.resources.ResourceException";
    private static final String HTTP_STATUS_PREFIX = "http-status-";
    // a private repository the extension declares without valid credentials, one removed for good
    private static final Set<String> USER_ERROR_STATUSES = Set.of(HTTP_STATUS_PREFIX + "401", HTTP_STATUS_PREFIX + "410");

    private GradleFailureReport() {}

    /** False when the report is missing or unreadable: the build then failed for some other reason. */
    static boolean isUserError(File report) {
        // the build script holds the extension's lines, which could leave a link here
        if (!Files.isRegularFile(report.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try {
            return isUserError(parse(report));
        } catch (IOException | ParseException e) {
            LOGGER.warn("Unreadable Gradle failure report {}", report, e);
            return false;
        }
    }

    static boolean isUserError(List<Set<String>> failures) {
        return !failures.isEmpty() && failures.stream().allMatch(GradleFailureReport::isUserError);
    }

    private static boolean isUserError(Set<String> types) {
        if (!Collections.disjoint(types, INFRASTRUCTURE_TYPES)) {
            return false;
        }
        if (types.contains(REPOSITORY_FAILURE)) {
            Set<String> statuses = types.stream().filter(type -> type.startsWith(HTTP_STATUS_PREFIX)).collect(Collectors.toSet());
            return !statuses.isEmpty() && USER_ERROR_STATUSES.containsAll(statuses);
        }
        return !Collections.disjoint(types, USER_ERROR_TYPES);
    }

    private static List<Set<String>> parse(File report) throws IOException, ParseException {
        Object parsed = new JSONParser().parse(Files.readString(report.toPath(), StandardCharsets.UTF_8));
        List<Set<String>> failures = new ArrayList<>();
        if (!(parsed instanceof JSONArray entries)) {
            return failures;
        }
        for (Object entry : entries) {
            Set<String> types = new HashSet<>();
            if (entry instanceof JSONObject failure && failure.get("types") instanceof JSONArray names) {
                for (Object name : names) {
                    if (name instanceof String type) {
                        types.add(type);
                    }
                }
            }
            failures.add(types);
        }
        return failures;
    }
}
