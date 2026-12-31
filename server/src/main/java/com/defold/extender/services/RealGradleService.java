package com.defold.extender.services;

import com.defold.extender.process.JobFiles;
import com.defold.extender.ExtenderBuildState;
import com.defold.extender.BuildFailedException;
import com.defold.extender.ExtenderException;
import com.defold.extender.ExtenderUtil;
import com.defold.extender.TemplateExecutor;
import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.process.CommandFailedException;
import com.defold.extender.process.ProcessUtils;
import com.defold.extender.process.SandboxPolicy;

import org.json.simple.JSONArray;
import org.json.simple.JSONObject;
import org.json.simple.parser.JSONParser;
import org.json.simple.parser.ParseException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.Resource;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@ConditionalOnProperty(name = "extender.gradle.enabled", havingValue = "true")
public class RealGradleService implements GradleServiceInterface {
    private static final Logger LOGGER = LoggerFactory.getLogger(RealGradleService.class);

    private static final List<String> GRADLE_BLOCKLIST = List.of(
        "buildscript", "apply plugin:", "apply from:",
        "Runtime.getRuntime", "ProcessBuilder", "System.exit",
        "ClassLoader", "Class.forName", "URLClassLoader"
    );
    private static final String GRADLE_USER_HOME = System.getenv("GRADLE_USER_HOME");
    private static final String GRADLE_PLUGIN_VERSION = System.getenv("GRADLE_PLUGIN_VERSION");
    // The JDK directory name carries its version, so it comes from the image rather than from this jar
    private static final String JAVA_HOME = Objects.requireNonNullElseGet(System.getenv("JAVA_HOME"), () -> System.getProperty("java.home"));
    private static final String ARTIFACT_KIND_EXPLODED_AAR = "exploded-aar";
    private static final String ARTIFACT_KIND_JAR = "jar";
    static final String FAILURE_REPORT_SCRIPT_FILENAME = "gradle-failure-report.gradle";
    static final String FAILURE_REPORT_FILENAME = "gradle-failures.json";
    private static final String FAILURE_REPORT_PROPERTY = "extenderFailureReport";

    private final TemplateExecutor templateExecutor = new TemplateExecutor();

    private final String gradleHome;

    private final MeterRegistry meterRegistry;
    private final String buildGradleTemplateContents;
    private final String gradlePropertiesTemplateContents;
    private final String localPropertiesTemplateContents;
    private final String failureReportScriptContents;

    RealGradleService(@Value("classpath:template.build.gradle") Resource buildGradleTemplate,
        @Value("classpath:template.gradle.properties") Resource gradlePropertiesTemplate,
        @Value("classpath:template.local.properties") Resource localPropertiesTemplate,
        @Value("classpath:" + FAILURE_REPORT_SCRIPT_FILENAME) Resource failureReportScript,
        MeterRegistry meterRegistry) throws IOException {
        if (GRADLE_USER_HOME != null) {
            this.gradleHome = GRADLE_USER_HOME;
        } else {
            File f = new File(".gradle");
            this.gradleHome = f.getAbsolutePath();
        }
        Files.createDirectories(Paths.get(this.gradleHome));

        this.meterRegistry = meterRegistry;

        this.buildGradleTemplateContents = ExtenderUtil.readContentFromResource(buildGradleTemplate);
        this.gradlePropertiesTemplateContents = ExtenderUtil.readContentFromResource(gradlePropertiesTemplate);
        this.localPropertiesTemplateContents = ExtenderUtil.readContentFromResource(localPropertiesTemplate);
        this.failureReportScriptContents = ExtenderUtil.readContentFromResource(failureReportScript);

        LOGGER.info("GRADLE service using directory {}", this.gradleHome);
    }

    private Map<String, Object> createJobEnvContext(Map<String, Object> env) {
        Map<String, Object> context = new HashMap<>(env);
        context.putIfAbsent("env.ANDROID_SDK_ROOT", System.getenv("ANDROID_SDK_ROOT"));
        context.putIfAbsent("env.ANDROID_SDK_VERSION", System.getenv("ANDROID_SDK_VERSION"));
        context.putIfAbsent("env.ANDROID_BUILD_TOOLS_VERSION", System.getenv("ANDROID_BUILD_TOOLS_VERSION"));
        return context;
    }

    @Override
    public List<GradleArtifact> resolveDependencies(ExtenderBuildState buildState, Map<String, Object> env, List<File> outputFiles) throws IOException, ExtenderException {
        // cwd -> jobDir
        File workDir = buildState.getJobDir();
        File buildDir = buildState.getBuildDir();
        Map<String, Object> jobEnvContext = createJobEnvContext(env);
        // create build.gradle
        File mainGradleFile = new File(workDir, "build.gradle");
        List<File> gradleFiles = ExtenderUtil.listFilesMatchingRecursive(workDir, "build\\.gradle");
        // This file might exist when testing and debugging the extender using a debug job folder
        gradleFiles.remove(mainGradleFile);
        boolean hasDependencies = createBuildGradleFile(mainGradleFile, gradleFiles, jobEnvContext);

        Files.createDirectories(buildDir.toPath());
        File lockFile = new File(buildDir, "gradle.lockfile");
        File dependencyTreeFile = new File(buildDir, "gradle.dependencytree");
        File artifactManifestFile = new File(buildDir, "gradle-artifacts.json");
        outputFiles.add(lockFile);
        outputFiles.add(dependencyTreeFile);

        if (!hasDependencies) {
            Files.deleteIfExists(artifactManifestFile.toPath());
            JobFiles.writeString(workDir, lockFile, "", StandardCharsets.UTF_8);
            JobFiles.writeString(workDir, dependencyTreeFile, "No Gradle dependencies were declared.\n", StandardCharsets.UTF_8);
            return List.of();
        }

        // create gradle.properties
        File gradlePropertiesFile = new File(workDir, "gradle.properties");
        createGradlePropertiesFile(gradlePropertiesFile, buildState.isUsedJetifier());

        // create local.properties
        File localPropertiesFile = new File(workDir, "local.properties");
        createLocalPropertiesFile(localPropertiesFile, jobEnvContext);

        File failureReportScript = new File(workDir, FAILURE_REPORT_SCRIPT_FILENAME);
        JobFiles.writeString(workDir, failureReportScript, failureReportScriptContents, StandardCharsets.UTF_8);
        File failureReport = new File(buildDir, FAILURE_REPORT_FILENAME);

        // Resolve AGP-processed dependencies and reuse their cache paths directly.
        return resolveGradleArtifacts(workDir, artifactManifestFile, dependencyTreeFile, failureReportScript, failureReport);
    }

    @Override
    public File getGradleHome() {
        return new File(this.gradleHome);
    }

    @Override
    public long getCacheSize() throws IOException {
        return calculateDirectorySize(Paths.get(this.gradleHome));
    }

    // Running builds change the Gradle home, so entries deleted or replaced during the walk are skipped
    static long calculateDirectorySize(Path root) throws IOException {
        AtomicLong size = new AtomicLong();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()) {
                    size.addAndGet(attrs.size());
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
                return skipIfChanged(file, exc);
            }

            @Override
            public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                return exc == null ? FileVisitResult.CONTINUE : skipIfChanged(dir, exc);
            }

            private FileVisitResult skipIfChanged(Path path, IOException exc) throws IOException {
                boolean isChanged = exc instanceof NoSuchFileException || exc instanceof NotDirectoryException;
                if (isChanged && !path.equals(root)) {
                    return FileVisitResult.CONTINUE;
                }
                throw exc;
            }
        });
        // without the root the rest of the walk is skipped entry by entry, which leaves a partial sum
        Files.readAttributes(root, BasicFileAttributes.class);
        return size.get();
    }

    ///////////////////////////////////////////////////////////////////////////////////////////////
    // Private

    private void createGradlePropertiesFile(File gradlePropertiesFile, Boolean useJetifier) throws IOException {
        HashMap<String, Object> envContext = new HashMap<>();
        envContext.put("android-enable-jetifier", useJetifier.toString());
        envContext.put("java-home", JAVA_HOME);
        String contents = templateExecutor.execute(gradlePropertiesTemplateContents, envContext);
        JobFiles.write(gradlePropertiesFile.getParentFile(), gradlePropertiesFile, contents.getBytes());
    }

    private void createLocalPropertiesFile(File localPropertiesFile, Map<String, Object> jobEnvContext) throws IOException {
        HashMap<String, Object> envContext = new HashMap<>();
        envContext.put("android-sdk-root", jobEnvContext.get("env.ANDROID_SDK_ROOT"));
        String contents = templateExecutor.execute(localPropertiesTemplateContents, envContext);
        JobFiles.write(localPropertiesFile.getParentFile(), localPropertiesFile, contents.getBytes());
    }

    private void validateGradleFile(File file) throws IOException, ExtenderException {
        String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
        for (String keyword : GRADLE_BLOCKLIST) {
            if (content.contains(keyword)) {
                throw new BuildFailedException("build.gradle contains disallowed content: '" + keyword + "' in file: " + file.getName());
            }
        }
    }

    private List<String> extractBlockContent(String content, String blockName) {
        List<String> lines = new ArrayList<>();
        Pattern pattern = Pattern.compile("\\b" + blockName + "\\s*\\{");
        Matcher matcher = pattern.matcher(content);
        while (matcher.find()) {
            int braceStart = matcher.end() - 1;
            int depth = 1;
            int pos = braceStart + 1;
            while (pos < content.length() && depth > 0) {
                char c = content.charAt(pos);
                if (c == '{') depth++;
                else if (c == '}') depth--;
                pos++;
            }
            if (depth == 0) {
                String inner = content.substring(braceStart + 1, pos - 1);
                for (String line : inner.split("\n")) {
                    String trimmed = line.trim();
                    if (!trimmed.isEmpty() && !trimmed.startsWith("//")) {
                        lines.add(trimmed);
                    }
                }
            }
        }
        return lines;
    }

    private boolean createBuildGradleFile(File mainGradleFile, List<File> gradleFiles, Map<String, Object> jobEnvContext) throws IOException, ExtenderException {
        List<String> userDependencies = new ArrayList<>();
        List<String> userRepositories = new ArrayList<>();
        for (File file : gradleFiles) {
            validateGradleFile(file);
            String content = new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
            userDependencies.addAll(extractBlockContent(content, "dependencies"));
            userRepositories.addAll(extractBlockContent(content, "repositories"));
        }
        HashMap<String, Object> envContext = new HashMap<>();
        envContext.put("user-dependencies", userDependencies);
        envContext.put("user-repositories", userRepositories);
        envContext.put("compile-sdk-version", jobEnvContext.get("env.ANDROID_SDK_VERSION"));
        envContext.put("build-tools-version", jobEnvContext.get("env.ANDROID_BUILD_TOOLS_VERSION"));
        envContext.put("gradle-plugin-version", GRADLE_PLUGIN_VERSION);
        String contents = templateExecutor.execute(buildGradleTemplateContents, envContext);
        JobFiles.write(mainGradleFile.getParentFile(), mainGradleFile, contents.getBytes());
        return !userDependencies.isEmpty();
    }

    private static String getResourcePackageName(String component, String originalFileName) {
        String[] coordinate = component.split(":", 3);
        if (coordinate.length == 3
                && !coordinate[0].isBlank()
                && !coordinate[1].isBlank()
                && !coordinate[2].isBlank()) {
            // Match the package directory names returned by the pre-AGP-cache implementation.
            return (coordinate[0] + "-" + coordinate[1] + "-" + coordinate[2] + ".aar")
                    .replaceAll("[^A-Za-z0-9._-]", "_");
        }

        String fileName = new File(originalFileName).getName();
        if (fileName.isBlank()) {
            fileName = "dependency.aar";
        }
        if (!fileName.toLowerCase(Locale.ROOT).endsWith(".aar")) {
            fileName += ".aar";
        }

        // Gradle uses incomplete coordinates such as :LocalAar: for flatDir dependencies. The
        // externally visible name is cosmetic, so fall back instead of rejecting a valid build.
        return fileName.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    static List<GradleArtifact> parseGradleArtifacts(File artifactManifest) throws IOException, ExtenderException {
        final Object parsed;
        try {
            parsed = new JSONParser().parse(Files.readString(
                    artifactManifest.toPath(),
                    StandardCharsets.UTF_8));
        } catch (ParseException e) {
            throw new ExtenderException(e, "Invalid Gradle artifact manifest: " + artifactManifest);
        }
        if (!(parsed instanceof JSONArray)) {
            throw new ExtenderException("Gradle artifact manifest must contain a JSON array: " + artifactManifest);
        }

        List<GradleArtifact> artifacts = new ArrayList<>();
        Set<String> seenPaths = new LinkedHashSet<>();
        for (Object value : (JSONArray) parsed) {
            if (!(value instanceof JSONObject)) {
                throw new ExtenderException("Invalid entry in Gradle artifact manifest: " + value);
            }
            JSONObject entry = (JSONObject) value;
            Object componentValue = entry.get("component");
            Object originalFileNameValue = entry.get("originalFileName");
            Object kindValue = entry.get("kind");
            Object pathValue = entry.get("path");
            if (!(componentValue instanceof String)
                    || !(originalFileNameValue instanceof String)
                    || !(kindValue instanceof String)
                    || !(pathValue instanceof String)) {
                throw new ExtenderException(
                        "Gradle artifact entry must contain string component, originalFileName, kind and path fields: "
                                + entry);
            }

            String component = (String) componentValue;
            String originalFileName = (String) originalFileNameValue;
            String kind = (String) kindValue;
            File artifact = new File((String) pathValue).getCanonicalFile();
            GradleArtifact.Kind artifactKind;
            String resourcePackageName = null;
            if (ARTIFACT_KIND_EXPLODED_AAR.equals(kind)) {
                if (!artifact.isDirectory()) {
                    throw new ExtenderException("Gradle exploded AAR does not exist: " + artifact);
                }
                artifactKind = GradleArtifact.Kind.EXPLODED_AAR;
                resourcePackageName = getResourcePackageName(component, originalFileName);
            } else if (ARTIFACT_KIND_JAR.equals(kind)) {
                if (!artifact.isFile() || !artifact.getName().endsWith(".jar")) {
                    throw new ExtenderException("Gradle JAR does not exist: " + artifact);
                }
                artifactKind = GradleArtifact.Kind.JAR;
            } else {
                throw new ExtenderException("Unsupported Gradle artifact kind '" + kind + "': " + artifact);
            }

            if (seenPaths.add(artifact.getAbsolutePath())) {
                artifacts.add(new GradleArtifact(
                        artifact,
                        component,
                        originalFileName,
                        artifactKind,
                        resourcePackageName));
            }
        }
        return artifacts;
    }

    static List<String> getGradleResolveCommand(File failureReportScript, File failureReport) {
        return List.of(
                "gradle",
                "downloadDependencies",
                "dependencies",
                "--configuration",
                "releaseCompileClasspath",
                "--write-locks",
                "--stacktrace",
                "--warning-mode",
                "all",
                "--no-daemon",
                "--init-script",
                failureReportScript.getAbsolutePath(),
                "-P" + FAILURE_REPORT_PROPERTY + "=" + failureReport.getAbsolutePath());
    }

    // Gradle exits with 1 for any failed build; its failure report tells whether the project caused it
    static ExtenderException classifyFailure(ExtenderException e, File failureReport) {
        if (e.getCause() instanceof CommandFailedException failure && failure.isToolError()
                && GradleFailureReport.isUserError(failureReport)) {
            return new BuildFailedException(failure, e.getOutput());
        }
        return e;
    }

    private List<GradleArtifact> resolveGradleArtifacts(
            File cwd,
            File artifactManifest,
            File dependencyTree,
            File failureReportScript,
            File failureReport) throws IOException, ExtenderException {
        long methodStart = System.currentTimeMillis();
        LOGGER.info("Resolving dependencies");
        Files.deleteIfExists(artifactManifest.toPath());
        Files.deleteIfExists(failureReport.toPath());

        // Gradle must reach the Maven repositories and write its dependency cache; every other
        // subprocess in a build runs with the default no-network toolchain policy.
        String log;
        try {
            log = ProcessUtils.execCommand(getGradleResolveCommand(failureReportScript, failureReport), cwd,
                Map.of("GRADLE_USER_HOME", this.gradleHome),
                SandboxPolicy.dependencyResolver(List.of(this.gradleHome)));
        } catch (ExtenderException e) {
            throw classifyFailure(e, failureReport);
        }
        LOGGER.debug("\n" + log);
        JobFiles.writeString(cwd, dependencyTree, log, StandardCharsets.UTF_8);

        if (!artifactManifest.isFile()) {
            throw new ExtenderException("Gradle did not produce its artifact manifest: " + artifactManifest);
        }
        List<GradleArtifact> artifacts = parseGradleArtifacts(artifactManifest);

        MetricsWriter.metricsTimer(meterRegistry, "extender.service.gradle.get", System.currentTimeMillis() - methodStart);
        return artifacts;
    }

}
