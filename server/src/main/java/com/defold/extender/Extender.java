package com.defold.extender;

import com.google.common.collect.ImmutableMap;

import org.apache.commons.io.FileUtils;
import org.apache.commons.io.FilenameUtils;
import org.apache.commons.io.filefilter.DirectoryFileFilter;
import org.apache.commons.io.filefilter.RegexFileFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.File;
import java.io.FileFilter;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.List;
import java.util.AbstractMap;
import java.util.Collection;
import java.util.Collections;
import java.util.Enumeration;
import java.util.Set;
import java.util.TreeSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HashMap;
import java.util.Arrays;
import java.util.Locale;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.SortedMap;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import com.defold.extender.process.CommandLineTokenizer;
import com.defold.extender.process.JobFiles;
import com.defold.extender.services.GradleArtifact;
import com.defold.extender.services.GradleService;
import com.defold.extender.services.ResolvedNativeDeps;
import com.defold.extender.services.spm.ResolvedPackages;
import com.defold.extender.services.spm.SwiftPackageManagerService;
import com.defold.extender.services.cocoapods.CocoaPodsService;
import com.defold.extender.services.cocoapods.PodBuildSpec;
import com.defold.extender.services.cocoapods.PodUtils;
import com.defold.extender.services.cocoapods.ResolvedPods;
import com.defold.extender.utils.PodBuildUtil;
import com.defold.extender.utils.VersionUtil;
import com.defold.extender.builders.CSharpBuilder;
import com.defold.extender.cache.ExtensionCompileCache;
import com.defold.extender.cache.ExtensionCompileFingerprint;
import com.defold.extender.cache.NotCacheableException;
import com.defold.extender.cache.NotCacheableException.Reason;
import com.defold.extender.log.LogSanitizer;
import com.defold.extender.log.Markers;
import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.process.CommandLineTokenizer;
import com.defold.extender.process.CommandTimeoutException;
import com.defold.extender.process.ProcessExecutor;
import com.defold.extender.process.ProcessUtils;
import com.defold.extender.progress.BuildStage;
import com.defold.extender.progress.ProgressReporter;

class Extender {
    private static final Logger LOGGER = LoggerFactory.getLogger(Extender.class);
    private final ExtenderBuildState buildState;
    private final String appManifestPath;
    private final Configuration config;                 // build.yml from the defoldsdk
    private final PlatformConfig platformConfig;        // "common", platform, arch-platform from build.yml
    private final PlatformConfig platformVariantConfig; // "common", platform, arch-platform from build_variant.yml
    private final PlatformConfig platformAppConfig;     // "common", platform, arch-platform from game.appmanifest
    private final TemplateExecutor templateExecutor = new TemplateExecutor();
    private final ProcessExecutor processExecutor = new ProcessExecutor();
    private final ProgressReporter progressReporter;
    private final R8Configuration r8Configuration;
    private final ExtensionCompileCache extensionCompileCache;
    private final ExtensionCompileFingerprint extensionCompileFingerprint;
    private MetricsWriter metricsWriter;
    // context flags
    private Boolean needsCSLibraries = false;

    private Map<String, File>                   manifestFiles;
    private Map<String, Map<String, Object>>    manifestConfigs;
    private Map<String, Object>                 mergedAppContext;

    private List<File> extDirs;
    private List<File> manifests;       // The list of ext.manifests found in the upload
    // Android dependencies: a standalone .jar, or an exploded .aar directory in either the local
    // archive layout or AGP's EXPLODED_AAR layout.
    private List<File> androidPackages;
    // the shared Gradle cache the resolved artifacts were exploded into; null until resolve()
    private File gradleCacheDir;
    // Maven AARs keep their legacy externally visible package names even though their content is
    // consumed directly from AGP's transform cache.
    private Map<File, String> androidPackageResourceNames;
    private List<File> outputFiles;
    private ResolvedPods resolvedPods;
    // every resolved dependency manager (CocoaPods, SPM); consumed uniformly
    final List<ResolvedNativeDeps> resolvedNativeDeps = new ArrayList<>();
    private int nameCounter = 0;


    static final String FOLDER_ENGINE_SRC = "src";      // source for the engine library
    static final String FOLDER_PLUGIN_SRC = "pluginsrc";// source for the pipeline/format plugins
    static final String FOLDER_COMMON_SRC = "commonsrc";// common source shared between both types

    static final String APPMANIFEST_FILENAME = "app.manifest";

    private static final String MANIFEST_IOS    = "Info.plist";
    private static final String MANIFEST_OSX    = "Info.plist";
    private static final String MANIFEST_ANDROID= "AndroidManifest.xml";
    private static final String MANIFEST_HTML5  = "engine_template.html";


    // Check that the manifest only contains valid platforms
    private final String[] ALLOWED_MANIFEST_PLATFORMS = new String[] {
        "common",
        "ios", "armv7-ios","arm64-ios","arm64_sim-ios","x86_64-ios",
        "android", "armv7-android","arm64-android","x86_64-android",
        "osx", "x86-osx", "x86_64-osx","arm64-osx",
        "linux", "x86-linux", "x86_64-linux", "arm64-linux",
        "win32", "x86-win32", "x86_64-win32",
        "web", "js-web", "wasm-web", "wasm_pthread-web",
        "nx64", "arm64-nx64",
        "ps4", "x86_64-ps4",
        "ps5", "x86_64-ps5",
    };

    static public class Builder {
        String platform;
        File sdk;
        File jobDirectory;
        File buildDirectory;
        File uploadDirectory;
        Map<String, String> env = new HashMap<String, String>();
        MetricsWriter metricsWriter;
        ProgressReporter progressReporter = ProgressReporter.NOOP;
        R8Configuration r8Configuration = new R8Configuration();
        ExtensionCompileCache extensionCompileCache;
        String sdkVersion;

        public Builder() { }

        public Builder setPlatform(String platform) {
            this.platform = platform;
            return this;
        }

        public Builder setSdk(File sdk) {
            this.sdk = sdk;
            return this;
        }

        public Builder setJobDirectory(File jobDirectory) {
            this.jobDirectory = jobDirectory;
            return this;
        }

        public Builder setBuildDirectory(File buildDirectory) {
            this.buildDirectory = buildDirectory;
            return this;
        }

        public Builder setUploadDirectory(File uploadDirectory) {
            this.uploadDirectory = uploadDirectory;
            return this;
        }

        public Builder setEnv(Map<String, String> env) {
            this.env = env;
            return this;
        }

        public Builder setMetricsWriter(MetricsWriter writer) {
            this.metricsWriter = writer;
            return this;
        }

        public Builder setProgressReporter(ProgressReporter progressReporter) {
            this.progressReporter = progressReporter;
            return this;
        }

        public Builder setR8Configuration(R8Configuration r8Configuration) {
            this.r8Configuration = r8Configuration;
            return this;
        }

        public Builder setExtensionCompileCache(ExtensionCompileCache cache, String sdkVersion) {
            this.extensionCompileCache = cache;
            this.sdkVersion = sdkVersion;
            return this;
        }

        public Extender build() throws IOException, ExtenderException {
            return new Extender(this);
        }
    };

    private Extender(Builder builder) throws IOException, ExtenderException {
        this.metricsWriter = builder.metricsWriter;
        this.progressReporter = builder.progressReporter != null ? builder.progressReporter : ProgressReporter.NOOP;
        this.r8Configuration = builder.r8Configuration;
        this.androidPackages = new ArrayList<>();
        this.androidPackageResourceNames = new HashMap<>();
        this.outputFiles = new ArrayList<>();

        // Read config from SDK
        this.config = Extender.loadYaml(builder.jobDirectory, new File(builder.sdk.getPath() + "/extender/build.yml"), Configuration.class);

        // Read the app manifest from the upload folder
        Collection<File> allFiles = FileUtils.listFiles(builder.uploadDirectory, null, true);
        List<File> appManifests = allFiles.stream().filter(f -> f.getName().equals(APPMANIFEST_FILENAME)).collect(Collectors.toList());
        if (appManifests.size() > 1 ) {
            throw new ExtenderException("Only one app.manifest allowed!");
        }

        AppManifestConfiguration appManifest = null;
        AppManifestConfiguration baseVariantManifest = null;
        String baseVariant = null;

        if (appManifests.isEmpty()) {
            this.appManifestPath = "";
            appManifest = new AppManifestConfiguration();
        } else {
            this.appManifestPath = ExtenderUtil.getRelativePath(builder.uploadDirectory, appManifests.get(0));
            appManifest = Extender.loadYaml(builder.jobDirectory, appManifests.get(0), AppManifestConfiguration.class);

            // An completely empty manifest will yield a null pointer in result from Extender.loadYaml
            appManifest = (appManifest != null) ? appManifest : new AppManifestConfiguration();

            // An manifest with no platform keyword will yield a null-pointer for this.appManifest.platforms
            // This happens if we get a manifest with just the context keyword given.
            if (appManifest.platforms == null) {
                appManifest.platforms = new HashMap<String, AppManifestPlatformConfig>();
            }

            baseVariant = ExtenderUtil.getAppManifestContextString(appManifest, ExtenderBuildState.APPMANIFEST_BASE_VARIANT_KEYWORD, null);
            if (baseVariant != null)
            {
                SandboxedPath.validateName(baseVariant);
                File baseVariantFile = new File(builder.sdk.getPath() + "/extender/variants/" + baseVariant + ".appmanifest");

                if (!baseVariantFile.exists()) {
                    throw new ExtenderException("Base variant " + baseVariant + " not found!");
                }
                LOGGER.info("Using base variant: " + baseVariant);

                baseVariantManifest = Extender.loadYaml(builder.jobDirectory, baseVariantFile, AppManifestConfiguration.class);
            }
        }
        if (config.platforms.get(builder.platform) == null) {
            throw new ExtenderException(String.format("Unsupported platform %s by this sdk", builder.platform));
        }

        // Merge the platform configs from build.yml into a single instance: common -> platform -> arch-platform
        this.platformConfig = new PlatformConfig();
        this.platformConfig.context = new HashMap<>(config.context); // the context from build.yml

        for (String platformAlt : ExtenderUtil.getPlatformAlternatives(builder.platform)) {
            PlatformConfig platformConfigAlt = config.platforms.get(platformAlt);
            if (platformConfigAlt == null)
                continue;

            ExtenderUtil.mergeObjects(this.platformConfig, platformConfigAlt);
        }

        // Merge the variant info into a single config
        this.platformVariantConfig = new PlatformConfig();
        if (baseVariantManifest != null) {
            for (String platformAlt : ExtenderUtil.getPlatformAlternatives(builder.platform)) {
                AppManifestPlatformConfig configAlt = baseVariantManifest.platforms.get(platformAlt);
                if (configAlt == null)
                    continue;
                PlatformConfig platformConfigAlt = ExtenderUtil.createPlatformConfig(configAlt);
                ExtenderUtil.mergeObjects(this.platformVariantConfig, platformConfigAlt);
            }
        }

        // Merge the app manifest info into a single config
        this.platformAppConfig = new PlatformConfig();
        for (String platformAlt : ExtenderUtil.getPlatformAlternatives(builder.platform)) {
            AppManifestPlatformConfig configAlt = appManifest.platforms.get(platformAlt);
            if (configAlt == null) {
                continue;
            }

            PlatformConfig platformConfigAlt = ExtenderUtil.createPlatformConfig(configAlt);
            ExtenderUtil.mergeObjects(this.platformAppConfig, platformConfigAlt);
        }

        LOGGER.info("Using context for platform: {}", builder.platform);

        processExecutor.setCwd(builder.jobDirectory);
        processExecutor.enableJobSessions();

        {
            HashMap<String, Object> envContext = new HashMap<>();
            envContext.put("build_folder", builder.buildDirectory);
            envContext.put("dynamo_home", builder.sdk);
            envContext.put("env.LD_LIBRARY_PATH", "."); // Easier when running a standalone local without such a variable
            // Every SDK refers to one of these for all platforms, but only the macOS builders have zig
            envContext.put("env.ZIG_PATH", "");
            envContext.put("env.ZIG_PATH_0_11", "");

            processExecutor.putEnv("DYNAMO_HOME", builder.sdk.getAbsolutePath());
            String java_home = System.getenv("JAVA_HOME");
            if (java_home != null)
            {
                processExecutor.putEnv("JAVA_HOME", java_home);
            }

            // Make system env variables available for the template execution below.
            for (Map.Entry<String, String> sysEnvEntry : System.getenv().entrySet()) {
                envContext.put("env." + sysEnvEntry.getKey(), sysEnvEntry.getValue());
            }
            // Make custom env variables available for the template execution below.
            for (Map.Entry<String, String> envEntry : builder.env.entrySet()) {
                envContext.put("env." + envEntry.getKey(), envEntry.getValue());
            }

            Set<String> keys = this.platformConfig.env.keySet();
            for (String k : keys) {
                // Older SDKs declare PROGUARD in build.yml. The old command is never
                // used, so do not require the removed ANDROID_PROGUARD environment.
                // TODO: Remove this compatibility workaround after 2027-02-26.
                if (k.equals("PROGUARD")) {
                    continue;
                }
                String v = this.platformConfig.env.get(k);
                v = templateExecutor.execute(v, envContext);
                processExecutor.putEnv(k, v);
            }

            // Get all "custom" env variables for this process executor and make it available
            // for commands later on.
            for (Map.Entry<String, String> envEntry : processExecutor.getEnv().entrySet()) {
                this.platformConfig.context.put("env." + envEntry.getKey(), envEntry.getValue());
            }
        }

        // The allowed symbols are the union of the values from the different "levels": "context: allowedSymbols: [...]" + "context: platforms: arm64-osx: allowedSymbols: [...]"
        List<String> allowedSymbols = ExtenderUtil.mergeLists(platformConfig.allowedSymbols, (List<String>) this.config.context.getOrDefault("allowedSymbols", new ArrayList<String>()) );

        // The user input (ext.manifest + _app/app.manifest) will be checked against this validator
        ExtensionManifestValidator manifestValidator = new ExtensionManifestValidator(new WhitelistConfig(), this.platformConfig.allowedFlags, this.platformConfig.allowedSwiftFlags, allowedSymbols);

        // Validate the top-level app.manifest context (e.g. debugSourcePath) before
        // ExtenderBuildState reads any field from it.
        manifestValidator.validateAppManifestContext(appManifest.context);

        this.buildState = new ExtenderBuildState(builder, appManifest);

        // Make sure the user hasn't input anything invalid in the manifest
        manifestValidator.validate(this.appManifestPath, buildState.uploadDir, this.platformAppConfig.context);
        this.platformAppConfig.context = manifestValidator.resolveManifestPaths(this.platformAppConfig.context, buildState.uploadDir, buildState.jobDir);

        // Collect extension directories (used by both buildEngine and buildClassesDex)
        this.manifests = allFiles.stream().filter(f -> f.getName().equals("ext.manifest")).collect(Collectors.toList());
        this.extDirs = this.manifests.stream().map(File::getParentFile).collect(Collectors.toList());

        // Load and merge manifests
        loadManifests(manifestValidator);
        extensionCompileCache = builder.extensionCompileCache;
        String debugSourcePath = buildState.getDebugSourcePath();
        if (extensionCompileCache != null
                && ("arm64-android".equals(builder.platform) || ExtensionCompileFingerprint.isWebPlatform(builder.platform))
                && extensionCompileCache.enabledForPlatform(builder.platform)
                && builder.sdkVersion != null
                && builder.sdkVersion.matches("[0-9a-fA-F]{40}")
                && System.getenv("DM_DEBUG_JOB_FOLDER") == null
                && (debugSourcePath == null || debugSourcePath.isEmpty())) {
            extensionCompileFingerprint = new ExtensionCompileFingerprint(builder.jobDirectory.toPath(),
                    builder.uploadDirectory.toPath(), builder.sdk.toPath(), builder.sdkVersion,
                    extensionCompileCache.toolchainId(), processExecutor.getEnv(), builder.platform);
        } else {
            extensionCompileFingerprint = null;
        }
    }

    private int getAndIncreaseNameCount() {
        return nameCounter++;
    }

    private String getNameUUID() {
        int c = getAndIncreaseNameCount();
        return String.format("%d", c);
    }

    private File createBuildFile(String name) {
        return new File(buildState.buildDir, name);
    }

    private File uniqueTmpFile(String prefix, String suffix) {
        return createBuildFile(prefix + getNameUUID() + suffix);
    }

    private String executeCommand(String template, Map<String, Object> context) throws ExtenderException {
        String command = templateExecutor.execute(template, context);
        return executeCommandLine(command);
    }

    private String executeCommandLine(String command) throws ExtenderException {
        try {
            if (processExecutor.execute(command) != 0) {
                throw new ExtenderException(processExecutor.getOutput());
            }
        } catch (IOException | InterruptedException e) {
            throw new ExtenderException(e, processExecutor.getOutput());
        }

        return processExecutor.getOutput();
    }

    private static int countLines(String str) {
       String[] lines = str.split("\r\n|\r|\n");
       return lines.length;
    }

    static <T> T loadYaml(File root, File manifest, Class<T> type) throws IOException, ExtenderException {
        String yaml = FileUtils.readFileToString(manifest, Charset.defaultCharset());

        if (yaml.contains("\t")) {
            int numLines = 1 + countLines(yaml.substring(0, yaml.indexOf("\t")));
            throw new ExtenderException(String.format("%s:%d: error: Manifest files are YAML files and cannot contain tabs. Indentation should be done with spaces.", ExtenderUtil.getRelativePath(root, manifest), numLines));
        }

        try {
            return new Yaml(new ExtenderYamlSafeConstructor(new LoaderOptions())).loadAs(yaml, type);
        } catch(YAMLException e) {
            throw new ExtenderException(String.format("%s:1: error: %s", ExtenderUtil.getRelativePath(root, manifest), e.toString()));
        }
    }


    // Resolves all Mustache template variables
    private void resolveVariables(Map<String, Object> context) {
        Set<String> keys = context.keySet();
        for (String k : keys) {
            Object v = context.get(k);
            try {
                if (v instanceof String) {
                    v = templateExecutor.execute((String) v, context);
                } else if (v instanceof List) {
                    v = templateExecutor.execute((List<String>) v, context);
                }
            } catch (Exception e) {
                LOGGER.error(Markers.COMPILATION_ERROR, String.format("Failed to substitute key %s", k));
                throw e;
            }
            context.put(k, v);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> createContext(Map<String, Object> src) throws ExtenderException {
        Map<String, Object> context = new HashMap<>(src); // TODO: Create deep copy

        // Should not be allowed to be overridden by manifests
        context.put("dynamo_home", ExtenderUtil.getRelativePath(buildState.jobDir, buildState.sdk));
        context.put("platform", buildState.fullPlatform);
        context.put("host_platform", buildState.hostPlatform);

        resolveVariables(context);
        return context;
    }

    private List<String> getFrameworks(File dir) {
        List<String> frameworks = new ArrayList<>();
        final String[] platformParts = buildState.fullPlatform.split("-");
        frameworks.addAll(ExtenderUtil.collectDirsByName(new File(dir, "lib" + File.separator + buildState.fullPlatform), ExtenderConst.FRAMEWORK_RE)); // e.g. armv64-ios
        if (platformParts.length == 2) {
            frameworks.addAll(ExtenderUtil.collectDirsByName(new File(dir, "lib" + File.separator + platformParts[1]), ExtenderConst.FRAMEWORK_RE)); // e.g. "ios"
        }
        return frameworks;
    }

    // Get a list of subfolders matching the current platform
    private List<String> getPlatformPaths(File dir) {
        List<String> paths = new ArrayList<>();
        final String[] platformParts = buildState.fullPlatform.split("-");
        File libDir = new File(dir, buildState.fullPlatform);
        if (libDir.exists()) {
            paths.add(libDir.getAbsolutePath());
        }
        if (platformParts.length == 2) {
            File dirShort = new File(dir, platformParts[1]);
            if (dirShort.exists()) {
                paths.add(dirShort.getAbsolutePath());
            }
        }
        return paths;
    }

    private List<String> getFrameworkPaths(File dir) {
        return getPlatformPaths(new File(dir, "lib"));
    }

    private List<String> getExtensionLibJars(File extDir) {
        List<String> jars = new ArrayList<>();
        jars.addAll(ExtenderUtil.collectFilesByPath(new File(extDir, "lib" + File.separator + buildState.fullPlatform), ExtenderConst.JAR_RE)); // e.g. armv7-android
        String[] platformParts = buildState.fullPlatform.split("-");
        if (platformParts.length == 2) {
            jars.addAll(ExtenderUtil.collectFilesByPath(new File(extDir, "lib" + File.separator + platformParts[1]), ExtenderConst.JAR_RE)); // e.g. "android"
        }
        return jars;
    }

    private List<String> getExtensionLibAars(File extDir) {
        List<String> aars = new ArrayList<>();
        aars.addAll(ExtenderUtil.collectFilesByPath(new File(extDir, "lib" + File.separator + buildState.fullPlatform), ExtenderConst.AAR_RE)); // e.g. armv7-android
        String[] platformParts = buildState.fullPlatform.split("-");
        if (platformParts.length == 2) {
            aars.addAll(ExtenderUtil.collectFilesByPath(new File(extDir, "lib" + File.separator + platformParts[1]), ExtenderConst.AAR_RE)); // e.g. "android"
        }
        return aars;
    }

    List<String> getExtensionLocalAarJars(File extDir) throws ExtenderException {
        Set<String> jars = new TreeSet<>();
        File localAarsDir = new File(buildState.buildDir, "local_aars");
        for (String path : getExtensionLibAars(extDir)) {
            File aar = new File(path);
            File unpacked = SandboxedPath.resolve(localAarsDir, extDir.getName() + "-" + aar.getName());
            jars.addAll(R8Builder.getAndroidPackageJars(unpacked));
        }
        return new ArrayList<>(jars);
    }

    private List<String> getAllExtensionsLibJars() {
        List<String> allLibJars = new ArrayList<>();
        for (File extDir : this.extDirs) {
            allLibJars.addAll(getExtensionLibJars(extDir));
        }

        // Where we previously stored the dependencies directly inside the extensions
        // we now use gradle to resolve the dependencies
        for (File f : androidPackages) {
            if (f.isFile() && f.getName().endsWith(".jar"))
                allLibJars.add(f.getAbsolutePath());
            else if (f.isDirectory()) {
                allLibJars.addAll(R8Builder.getAndroidPackageJars(f));
            }
        }

        return allLibJars;
    }

    private List<String> pruneNonExisting(List<String> paths) {
        List<String> existing = new ArrayList<>();
        for (String path : paths) {
            File f = new File(buildState.jobDir + File.separator + path);
            if (f.exists())
                existing.add(path);
        }
        return existing;
    }

    private List<String> getExtLocalIncludeDirs(File dir) {
        List<String> includes = new ArrayList<>();

        includes.add( ExtenderUtil.getRelativePath(buildState.jobDir, new File(dir, "include" + File.separator + buildState.fullPlatform) ) );

        String[] platformParts = buildState.fullPlatform.split("-");
        if (platformParts.length == 2) {
            includes.add( ExtenderUtil.getRelativePath(buildState.jobDir, new File(dir, "include" + File.separator + platformParts[1])));
        }

        includes.add( ExtenderUtil.getRelativePath(buildState.jobDir, new File(dir, "include") ) );
        return includes;
    }

    private List<String> getIncludeDirs(File extDir) {
        List<String> includes = getExtLocalIncludeDirs(extDir);

        includes.add( ExtenderUtil.getRelativePath(buildState.jobDir, new File(buildState.buildDir, extDir.getName())) ); // where we generate source from protobuf files
        includes.add( ExtenderUtil.getRelativePath(buildState.jobDir, buildState.uploadDir) ); //TODO: Do we ever put stuff here? Isn't it more useful to include the build folder?

        // Add the other extensions include folders
        for (File otherExtDir : this.getExtensionFolders()) {
            if (extDir.getName().equals(otherExtDir.getName())) {
                continue;
            }
            includes.addAll(getExtLocalIncludeDirs(otherExtDir));
        }

        return pruneNonExisting(includes);
    }

    private List<String> getPodIncludeDir(PodBuildSpec pod) {
        List<String> result = new ArrayList<>();
        for (File f : pod.includePaths) {
            result.add(f.toString());
        }
        result.add(pod.headerMapFile.toString());

        if (pod.swiftModuleHeader != null) {
            result.add(pod.swiftModuleHeader.toPath().getParent().toString());
        }
        return result;
    }

    // swiftc: https://gist.github.com/enomoto/7f11d57e4add7e702f9f84f34d3a0f8c
    // swift-frontend: https://gist.github.com/palaniraja/b4de1e64e874b68bda9e5236829cd8a6

    private void emitSwiftHeader(PodBuildSpec pod, Map<String, Object> manifestContext, List<String> commands) throws IOException, InterruptedException, ExtenderException {
        List<String> includes = getIncludeDirs(pod.dir);
        includes.addAll(getPodIncludeDir(pod));

        List<String> frameworks = new ArrayList<>();
        frameworks.addAll(collectDepFrameworks());
        List<String> frameworkPaths = new ArrayList<>();
        frameworkPaths.addAll(getFrameworkPaths(pod.dir));
        frameworkPaths.addAll(collectDepFrameworkSearchPaths());

        File sourceListFile = ExtenderUtil.writeSourceFilesListToTmpFile(buildState.jobDir, pod.intermediatedDir, pod.swiftSourceFilePaths);

        Map<String, Object> context = createContext(manifestContext);
        context.put("ext", ImmutableMap.of("includes", includes, "frameworks", frameworks, "frameworkPaths", frameworkPaths));
        context.put("moduleName", pod.moduleName);
        context.put("swiftSourceFiles", String.format("@%s", sourceListFile.getAbsolutePath()));
        context.put("swiftHeaderPath", pod.swiftModuleHeader.toString());
        context.put("swiftVersion", "5");
        context.put("parallelJobs", String.valueOf(Runtime.getRuntime().availableProcessors()));

        String command = templateExecutor.execute(this.platformConfig.emitSwiftHeaderCmd, context);
        commands.add(command);
    }

    private void emitSwiftModule(PodBuildSpec pod, Map<String, Object> manifestContext, List<String> commands) throws IOException, InterruptedException, ExtenderException {
        List<String> includes = getIncludeDirs(pod.dir);
        includes.addAll(getPodIncludeDir(pod));

        List<String> frameworks = new ArrayList<>();
        frameworks.addAll(collectDepFrameworks());
        List<String> frameworkPaths = new ArrayList<>();
        frameworkPaths.addAll(getFrameworkPaths(pod.dir));
        frameworkPaths.addAll(collectDepFrameworkSearchPaths());

        File sourceListFile = ExtenderUtil.writeSourceFilesListToTmpFile(buildState.jobDir, pod.intermediatedDir, pod.swiftSourceFilePaths);

        Map<String, Object> context = createContext(manifestContext);
        context.put("ext", ImmutableMap.of("includes", includes, "frameworks", frameworks, "frameworkPaths", frameworkPaths));
        context.put("moduleName", pod.moduleName);
        context.put("swiftSourceFiles", String.format("@%s", sourceListFile.getAbsolutePath()));
        context.put("swiftModulePath", new File(pod.buildDir, pod.moduleName + ".swiftmodule"));
        context.put("swiftVersion", "5");
        context.put("parallelJobs", String.valueOf(Runtime.getRuntime().availableProcessors()));

        String command = templateExecutor.execute(this.platformConfig.emitSwiftModuleCmd, context);
        commands.add(command);
    }

    void generateSwiftCompatabilityHeaders(PodBuildSpec spec, File podDir) throws IOException {
        LOGGER.debug("Generate Swift compatability header and modulemap for {}", spec.name);
        File podBuildDir = spec.swiftModuleHeader.toPath().getParent().getParent().toFile();

        // copy objc modulemap which Cocopoapods generated
        String podName = spec.name;
        Path sourceModuleMap = Path.of(podDir.toString(), "Target Support Files", podName, String.format("%s.modulemap", podName));
        Path targetModuleMap = Path.of(podBuildDir.toString(), String.format("%s.modulemap", spec.moduleName)); // it's not a bug. Cocoapods installs module map in Target support Files with spec.name but in compiler options it waits spec.moduleName
        JobFiles.copyFile(buildState.jobDir, sourceModuleMap.toFile(), targetModuleMap.toFile());

        // copy umbrella header
        Path sourceUmbrellaHeader = Path.of(podDir.toString(), "Target Support Files", podName, String.format("%s-umbrella.h", podName));
        Path targetUmbrellaHeader = Path.of(podBuildDir.toString(), String.format("%s-umbrella.h", podName));
        JobFiles.copyFile(buildState.jobDir, sourceUmbrellaHeader.toFile(), targetUmbrellaHeader.toFile());

        // append to objc modulemap; targetModuleMap was just created fresh by the copy above,
        // so this goes through the same containment check rather than reopening it directly
        String moduleMapContent = Files.readString(targetModuleMap) + spec.swiftModuleDefinition;
        JobFiles.writeString(buildState.jobDir, targetModuleMap.toFile(), moduleMapContent, StandardCharsets.UTF_8);
    }

    private File addCompileFileSwift(PodBuildSpec pod, int index, File src, Map<String, Object> manifestContext, List<String> commands) throws IOException, InterruptedException, ExtenderException {
        File o = new File(buildState.buildDir, String.format("%s_%d.o", src.getName(), index));

        // remove the primary source file from the set of all source files
        String swiftPrimarySourceFile = src.getAbsolutePath();
        Set<String> swiftSourceFilePaths = new HashSet<>(pod.swiftSourceFilePaths);
        swiftSourceFilePaths.remove(swiftPrimarySourceFile);

        List<String> includes = getIncludeDirs(pod.dir);
        includes.addAll(getPodIncludeDir(pod));

        List<String> frameworks = new ArrayList<>();
        frameworks.addAll(collectDepFrameworks());
        List<String> frameworkPaths = new ArrayList<>();
        frameworkPaths.addAll(collectDepFrameworkSearchPaths());

        File sourceFileList = ExtenderUtil.writeSourceFilesListToTmpFile(buildState.jobDir, pod.intermediatedDir, swiftSourceFilePaths);
        File primarySourceFile = ExtenderUtil.writeSourceFilesListToTmpFile(buildState.jobDir, pod.intermediatedDir, Set.of(swiftPrimarySourceFile));
        Map<String, Object> context = createContext(manifestContext);
        context.put("ext", ImmutableMap.of("includes", includes, "frameworks", frameworks, "frameworkPaths", frameworkPaths));
        context.put("tgt", ExtenderUtil.getRelativePath(buildState.jobDir, o));
        context.put("moduleName", pod.moduleName);
        context.put("swiftPrimarySourceFile", String.format("@%s", primarySourceFile.getAbsolutePath()));
        context.put("swiftSourceFiles", String.format("@%s", sourceFileList.getAbsolutePath()));
        context.put("swiftVersion", "5");
        String command = templateExecutor.execute(this.platformConfig.compileSwiftCmd, context);
        // LOGGER.info("swift-frontend command to compile swift source file: " + command);
        commands.add(command);
        return o;
    }


    private File addCompileFileCpp_Internal(int index, File extDir, File src, Map<String, Object> manifestContext, String cmd, List<String> commands, List<String> additionalIncludes) throws IOException, InterruptedException, ExtenderException {
        List<String> includes = getIncludeDirs(extDir);
        includes.addAll(additionalIncludes);

        File o = new File(buildState.buildDir, String.format("%s_%d.o", src.getName(), index));

        List<String> frameworks = new ArrayList<>();
        frameworks.addAll(getFrameworks(extDir));
        List<String> frameworkPaths = new ArrayList<>(ExtenderUtil.getStringList(manifestContext, ExtensionManifestValidator.FRAMEWORK_SEARCH_PATHS));
        frameworkPaths.addAll(getFrameworkPaths(extDir));
        frameworks.addAll(collectDepFrameworks());
        frameworkPaths.addAll(collectDepFrameworkSearchPaths());

        Map<String, Object> context = createContext(manifestContext);
        context.put("src", ExtenderUtil.getRelativePath(buildState.jobDir, src));
        context.put("tgt", ExtenderUtil.getRelativePath(buildState.jobDir, o));
        context.put("ext", ImmutableMap.of("includes", includes, "frameworks", frameworks, "frameworkPaths", frameworkPaths));

        String command = templateExecutor.execute(cmd, context);
        commands.add(command);
        return o;
    }

    private File addCompileFileCppStatic(int index, File extDir, File src, Map<String, Object> manifestContext, List<String> commands, List<String> additionalIncludes) throws IOException, InterruptedException, ExtenderException {
        return addCompileFileCpp_Internal(index, extDir, src, manifestContext, this.platformConfig.compileCmd, commands, additionalIncludes);
    }

    private File addCompileFileCppShared(int index, File extDir, File src, Map<String, Object> manifestContext, List<String> commands) throws IOException, InterruptedException, ExtenderException {
        return addCompileFileCppShared(index, extDir, src, manifestContext, commands, List.of());
    }

    private File addCompileFileCppShared(int index, File extDir, File src, Map<String, Object> manifestContext, List<String> commands, List<String> additionalIncludes) throws IOException, InterruptedException, ExtenderException {
        return addCompileFileCpp_Internal(index, extDir, src, manifestContext, this.platformConfig.compileCmdCXXSh, commands, additionalIncludes);
    }

    private File addCompileFileZigStatic(int index, File extDir, File src, Map<String, Object> manifestContext, List<String> commands, List<String> additionalIncludes) throws IOException, InterruptedException, ExtenderException {
        return addCompileFileCpp_Internal(index, extDir, src, manifestContext, this.platformConfig.zigCompileCmd, commands, additionalIncludes);
    }

    private File linkCppShared(File extBuildDir, List<String> objs, Map<String, Object> manifestContext, String cmd) throws IOException, InterruptedException, ExtenderException {
        String name = String.format(platformConfig.writeShLibPattern, manifestContext.get("extension_name"));
        File output = new File(extBuildDir, name);

        Map<String, Object> context = createContext(manifestContext);

        Map<String, Object> env = new HashMap<>();
        getProjectPaths(context, env);

        context.put("ext", env);
        context.put("src", objs);
        context.put("tgt", ExtenderUtil.getRelativePath(buildState.jobDir, output));

        executeCommand(cmd, context);

        return output;
    }

    private File compileMain(File maincpp, Map<String, Object> manifestContext) throws IOException, InterruptedException, ExtenderException {
        File o = uniqueTmpFile("main_tmp", ".o");
        Map<String, Object> context = createContext(manifestContext);
        context.put("extension_name", "ENGINE_MAIN");
        context.put("extension_name_upper", "ENGINE_MAIN");
        context.put("src", ExtenderUtil.getRelativePath(buildState.jobDir, maincpp));
        context.put("tgt", ExtenderUtil.getRelativePath(buildState.jobDir, o));
        executeCommand(platformConfig.compileCmd, context);
        return o;
    }

    private List<File> getExtensionManifestFiles() {
        return manifestConfigs.keySet().stream().map(k -> manifestFiles.get(k)).collect(Collectors.toList());
    }

    private List<File> getExtensionFolders() {
        return getExtensionManifestFiles().stream().map(File::getParentFile).collect(Collectors.toList());
    }

    private List<File> generateProtoCxxForEngine(File extDir, Map<String, Object> manifestContext, List<File> protoFiles) throws IOException, InterruptedException, ExtenderException {
        List<File> generated = new ArrayList<>();

        if (platformConfig.protoEngineCxxCmd == null) {
            LOGGER.info("Not supporting .proto files");
            return generated;
        }

        LOGGER.info("Converting .proto to engine .cpp files for extension {}", extDir.getName());

        File extBuildDir = createDir(buildState.buildDir, extDir.getName());

        List<String> includes = getIncludeDirs(extDir);

        for (File protoFile : protoFiles) {

            String name = ExtenderUtil.switchExtension(protoFile.getName(), ".cpp");
            File tgtCpp = new File(extBuildDir, name);

            Map<String, Object> context = createContext(manifestContext);

            context.put("src", ExtenderUtil.getRelativePath(buildState.jobDir, protoFile));
            context.put("ext", ImmutableMap.of("includes", includes));
            context.put("out_dir", extBuildDir);
            executeCommand(platformConfig.protoEngineCxxCmd, context);

            LOGGER.info("Generated {}", tgtCpp);

            generated.add(tgtCpp);
        }
        return generated;
    }

    private List<File> generateProtoSrcForPlugin(File extDir, Map<String, Object> manifestContext, List<File> protoFiles, String language) throws IOException, InterruptedException, ExtenderException {
        List<File> generated = new ArrayList<>();

        File extBuildDir = createDir(buildState.buildDir, extDir.getName());
        List<String> includes = getIncludeDirs(extDir);

        LOGGER.info("Converting .proto to plugin {} files for extension {}", language, extDir.getName());

        String suffix = "";
        if (language.equals("cpp"))
            suffix = ".pb.cc";
        else if (language.equals("java"))
            suffix = ".java";
        else if (language.equals("python"))
            suffix = "_pb2.py";
        else
            throw new ExtenderException("Proto output doesn't support language: " + language);

        for (File protoFile : protoFiles) {

            String name = ExtenderUtil.switchExtension(protoFile.getName(), suffix);
            File tgtFile = new File(extBuildDir, name);

            Map<String, Object> context = createContext(manifestContext);
            context.put("src", ExtenderUtil.getRelativePath(buildState.jobDir, protoFile));
            context.put("ext", ImmutableMap.of("includes", includes));
            context.put("out_dir", extBuildDir);
            context.put("language", language);

            // Adding the source folderpath, so the output relative path gets stripped and the output becomes "extBuildDir/proto_file_name.pb.cc"
            context.put("proto_path", ExtenderUtil.getRelativePath(buildState.jobDir, protoFile.getParentFile()));

            executeCommand(platformConfig.protoPipelineCmd, context);

            LOGGER.info("Generated {}", tgtFile);

            // TODO: The java files are named automatically, so this doesn't work
            if (!language.equals("java")) {
                generated.add(tgtFile);
            }
        }
        return generated;
    }

    private static final String DEFAULT_SWIFT_SOURCE_RE = "(?i).*\\.swift";

    List<File> collectSwiftSourceFiles(File manifest, File extDir, List<File> srcDirs) throws ExtenderException {
        File engineSrc = new File(extDir, FOLDER_ENGINE_SRC);
        if (!ExtenderUtil.isAppleTarget(buildState.fullPlatform) || !srcDirs.contains(engineSrc)) {
            return new ArrayList<>();
        }

        String swiftSourceRe = platformConfig.swiftSourceRe != null ? platformConfig.swiftSourceRe : DEFAULT_SWIFT_SOURCE_RE;
        List<File> swiftFiles = ExtenderUtil.listFiles(engineSrc, swiftSourceRe);
        File[] otherSrcDirs = { new File(extDir, FOLDER_COMMON_SRC), new File(extDir, FOLDER_PLUGIN_SRC) };
        List<File> misplaced = ExtenderUtil.listFiles(otherSrcDirs, swiftSourceRe);

        if (platformConfig.swiftSourceRe == null || platformConfig.compileSwiftModuleCmd == null) {
            if (!swiftFiles.isEmpty() || !misplaced.isEmpty()) {
                File first = !swiftFiles.isEmpty() ? swiftFiles.get(0) : misplaced.get(0);
                throw new ExtenderException(String.format("%s:1: error: Swift sources are not supported by this Defold SDK version, use a newer Defold version",
                    ExtenderUtil.getRelativePath(buildState.uploadDir, first)));
            }
            return swiftFiles;
        }

        if (!misplaced.isEmpty()) {
            throw new ExtenderException(String.format("%s:1: error: Swift sources are only supported in the '%s' folder: %s",
                ExtenderUtil.getRelativePath(buildState.uploadDir, manifest), FOLDER_ENGINE_SRC, ExtenderUtil.getRelativePath(buildState.uploadDir, misplaced.get(0))));
        }
        return swiftFiles;
    }

    // Compiles all Swift sources of an extension as one module into a header, a module and an object file.
    // Runs before the C/ObjC sources, which import the generated <Module>-Swift.h.
    List<String> compileExtensionSwiftFiles(File extDir, Map<String, Object> manifestContext, List<File> swiftFiles) throws IOException, InterruptedException, ExtenderException {
        List<String> objs = new ArrayList<>();
        if (swiftFiles.isEmpty()) {
            return objs;
        }

        final String extensionName = (String)manifestContext.get("extension_name");
        String moduleName = ExtenderUtil.toSwiftModuleName(extensionName);

        File moduleDir = new File(buildState.buildDir, extDir.getName());
        Files.createDirectories(moduleDir.toPath());
        File header = new File(moduleDir, moduleName + "-Swift.h");
        File module = new File(moduleDir, moduleName + ".swiftmodule");
        File o = new File(buildState.buildDir, String.format("%s_%d.o", moduleName, getAndIncreaseNameCount()));

        List<String> sources = new ArrayList<>();
        for (File swiftFile : swiftFiles) {
            sources.add(ExtenderUtil.getRelativePath(buildState.jobDir, swiftFile));
        }

        List<String> bridgingHeaders = new ArrayList<>();
        File bridgingHeader = new File(new File(extDir, FOLDER_ENGINE_SRC), moduleName + "-Bridging-Header.h");
        if (bridgingHeader.isFile()) {
            bridgingHeaders.add(ExtenderUtil.getRelativePath(buildState.jobDir, bridgingHeader));
        }

        // The module of a package can't be imported below the minimum OS version of the package
        Map<String, Object> minVersionContext = new HashMap<>(manifestContext);
        putDepMinVersion(minVersionContext);
        Map<String, Object> context = createContext(minVersionContext);

        List<String> includes = new ArrayList<>((List<String>)context.getOrDefault(ExtensionManifestValidator.SWIFT_INCLUDE_PATHS, new ArrayList<String>()));
        includes.addAll(getIncludeDirs(extDir));
        includes.addAll(collectDepAdditionalIncludePaths());
        includes.addAll(collectDepSwiftIncludePaths());
        List<String> frameworkPaths = new ArrayList<>((List<String>)context.getOrDefault(ExtensionManifestValidator.FRAMEWORK_SEARCH_PATHS, new ArrayList<String>()));
        frameworkPaths.addAll(getFrameworkPaths(extDir));
        frameworkPaths.addAll(collectDepFrameworkSearchPaths());

        // -I does not find a <Module>.modulemap, and importing a package needs the C and Objective-C
        // modules of the package, also the ones that an imported Swift module only depends on
        List<String> swiftFlags = new ArrayList<>(ExtenderUtil.getStringList(context, "swiftFlags"));
        for (String moduleMap : collectDepSwiftModuleMaps()) {
            swiftFlags.add("-Xcc");
            swiftFlags.add("-fmodule-map-file=" + moduleMap);
        }
        File macroPlugins = swiftMacroPluginDir(context);
        if (macroPlugins != null) {
            swiftFlags.add("-plugin-path");
            swiftFlags.add(CommandLineTokenizer.escapeWhitespace(macroPlugins.getPath()));
        }

        context.put("swiftFlags", swiftFlags);
        context.put("moduleName", moduleName);
        context.put("swiftSourceFiles", sources);
        context.put("swiftBridgingHeaders", bridgingHeaders);
        context.put("swiftDefines", ExtenderUtil.toSwiftDefines((List<String>)context.getOrDefault("defines", new ArrayList<String>())));
        context.put("swiftHeaderPath", ExtenderUtil.getRelativePath(buildState.jobDir, header));
        context.put("swiftModulePath", ExtenderUtil.getRelativePath(buildState.jobDir, module));
        context.put("tgt", ExtenderUtil.getRelativePath(buildState.jobDir, o));
        context.put("ext", ImmutableMap.of("includes", includes, "frameworkPaths", frameworkPaths));

        progressReporter.compileBatchBegin(extensionName, swiftFiles.size());
        executeCommandLine(templateExecutor.execute(platformConfig.compileSwiftModuleCmd, context));
        for (int i = 0; i < swiftFiles.size(); ++i) {
            progressReporter.fileCompiled(extensionName);
        }

        objs.add(ExtenderUtil.getRelativePath(buildState.jobDir, o));
        return objs;
    }

    // swiftc finds the macro plugins of the SDK frameworks (SwiftUIMacros for @State) only next to an
    // SDK inside Xcode.app, so the toolchain package carries them in the layout of Xcode:
    // <Developer>/Platforms/<Platform>.platform beside <Developer>/Toolchains/XcodeDefault.xctoolchain.
    // Simulators use the plugins of the device platform.
    private File swiftMacroPluginDir(Map<String, Object> context) {
        Object toolchain = context.get("swiftToolchain");
        if (toolchain == null) {
            return null;
        }
        Path realToolchain;
        try {
            realToolchain = Path.of(toolchain.toString()).toRealPath();
        } catch (IOException e) {
            LOGGER.warn("Cannot resolve the Swift toolchain {}", LogSanitizer.sanitize(toolchain.toString()));
            return null;
        }
        Path toolchainsDir = realToolchain.getParent();
        if (toolchainsDir == null || !toolchainsDir.endsWith("Developer/Toolchains")) {
            LOGGER.warn("The Swift toolchain {} is outside of the layout of Xcode, the macros of the SDK frameworks are unavailable", LogSanitizer.sanitize(realToolchain.toString()));
            return null;
        }
        Path developerDir = toolchainsDir.getParent();
        String platformName = ExtenderUtil.isIOSTarget(buildState.fullPlatform) ? "iPhoneOS" : "MacOSX";
        File plugins = developerDir.resolve("Platforms/" + platformName + ".platform/Developer/usr/lib/swift/host/plugins").toFile();
        if (!plugins.isDirectory()) {
            LOGGER.warn("No Swift macro plugins at {}, the macros of the SDK frameworks are unavailable", LogSanitizer.sanitize(plugins.getPath()));
            return null;
        }
        return plugins;
    }

    private record ExtensionObjectCommands(List<String> objects, List<String> commands) {}

    private ExtensionObjectCommands planExtensionSourceFiles(File extDir, Map<String, Object> manifestContext, List<File> srcFiles) throws IOException, InterruptedException, ExtenderException {
        List<String> objs = new ArrayList<>();
        List<String> commands = new ArrayList<>();

        List<String> additionalIncludes = collectDepAdditionalIncludePaths();
        for (File src : srcFiles) {
            final int i = getAndIncreaseNameCount();

            File o = null;
            if (ExtenderUtil.matchesFile(src, platformConfig.sourceRe)) {
                o = addCompileFileCppStatic(i, extDir, src, manifestContext, commands, additionalIncludes);
            }
            // Added in 1.4.9
            else if (platformConfig.zigSourceRe != null && ExtenderUtil.matchesFile(src, platformConfig.zigSourceRe)) {
                o = addCompileFileZigStatic(i, extDir, src, manifestContext, commands, additionalIncludes);
            }

            if (o == null) {
                throw new ExtenderException(String.format("Source file '%s' didn't match a source builder.", src));
            }
            objs.add(ExtenderUtil.getRelativePath(buildState.jobDir, o));
        }
        return new ExtensionObjectCommands(objs, commands);
    }

    private void compileExtensionSourceFiles(String extensionName, List<String> commands) throws IOException, InterruptedException, ExtenderException {
        progressReporter.compileBatchBegin(extensionName, commands.size());
        ProcessExecutor.executeCommands(processExecutor, commands, () -> progressReporter.fileCompiled(extensionName)); // in parallel
    }

    // compile the source files of a pod and return a list of object files
    private List<String> compilePodSourceFiles(PodBuildSpec pod, Map<String, Object> manifestContext) throws IOException, InterruptedException, ExtenderException {
        // clean up flags from context
        Map<String, Object> trimmedContext = ExtenderUtil.mergeContexts(manifestContext, new HashMap<>());
        trimmedContext.put("flags", new ArrayList<String>());
        trimmedContext.remove(ExtensionManifestValidator.FRAMEWORK_SEARCH_PATHS);

        // create contexts per supported language
        // add pod flags and defines
        Map<String, Object> podContextC = new HashMap<>();
        Map<String, Object> podContextCpp = new HashMap<>();
        Map<String, Object> podContextObjC = new HashMap<>();
        Map<String, Object> podContextObjCpp = new HashMap<>();
        Map<String, Object> podContextSwift = new HashMap<>();

        podContextC.put("flags", new ArrayList<String>(pod.flags.c));
        podContextC.put("defines", new ArrayList<String>(pod.defines));
        podContextCpp.put("flags", new ArrayList<String>(pod.flags.cpp));
        podContextCpp.put("defines", new ArrayList<String>(pod.defines));
        podContextObjC.put("flags", new ArrayList<String>(pod.flags.objc));
        podContextObjC.put("defines", new ArrayList<String>(pod.defines));
        podContextObjCpp.put("flags", new ArrayList<String>(pod.flags.objcpp));
        podContextObjCpp.put("defines", new ArrayList<String>(pod.defines));
        podContextSwift.put("swiftFlags", new ArrayList<String>(pod.flags.swift));

        // get the final contexts per supported language
        Map<String, Object> mergedContextWithPodsForC = ExtenderUtil.mergeContexts(trimmedContext, podContextC);
        Map<String, Object> mergedContextWithPodsForCpp = ExtenderUtil.mergeContexts(trimmedContext, podContextCpp);
        Map<String, Object> mergedContextWithPodsForObjC = ExtenderUtil.mergeContexts(trimmedContext, podContextObjC);
        Map<String, Object> mergedContextWithPodsForObjCpp = ExtenderUtil.mergeContexts(trimmedContext, podContextObjCpp);
        Map<String, Object> mergedContextWithPodsForSwift = ExtenderUtil.mergeContexts(trimmedContext, podContextSwift);

        List<String> objs = new ArrayList<>();

        if (!pod.swiftSourceFiles.isEmpty()) {
            // Add -enable-experimental-feature AccessLevelOnImport
            // There are a lot of extensions with Swift code that seem to require this
            // flag. Perhaps swiftFlags should be added as a new field in ext.manifest?
            // https://github.com/swiftlang/swift-evolution/blob/main/proposals/0409-access-level-on-imports.md
            List<String> swiftFlags = (List<String>)mergedContextWithPodsForSwift.get("swiftFlags");
            List<String> updatedSwiftFlags = new ArrayList<String>(swiftFlags);
            updatedSwiftFlags.add("-enable-experimental-feature");
            updatedSwiftFlags.add("AccessLevelOnImport");
// ******************************** Added for backward comapatibility *****************************************
// ******************************** Remove after 6 month ******************************************************
            for (File path : pod.frameworkSearchPaths) {
                updatedSwiftFlags.add(String.format("-F%s", path.toString()));
            }
            if (resolvedPods.useFrameworks()) {
                updatedSwiftFlags.add(String.format("-F%s", pod.buildDir.toString()));
            }
// ************************************************************************************************************
            mergedContextWithPodsForSwift.put("swiftFlags", updatedSwiftFlags);

            // generate headers from swift files
            List<String> emitSwiftHeaderCommands = new ArrayList<>();
            LOGGER.info("emit swift header");
            emitSwiftHeader(pod, mergedContextWithPodsForSwift, emitSwiftHeaderCommands);
// ******************************** Added for backward comapatibility *****************************************
// ******************************** Remove after 6 month ******************************************************
            for (int i = 0; i < emitSwiftHeaderCommands.size(); ++i) {
                String cmd = emitSwiftHeaderCommands.get(i);
                cmd = cmd.replaceAll("-DSWIFT_PACKAGE", "");
                emitSwiftHeaderCommands.set(i, cmd);
            }
// ************************************************************************************************************
            ProcessExecutor.executeCommands(processExecutor, emitSwiftHeaderCommands); // in parallel

            // generate swift module from swift files
            List<String> emitSwiftModuleCommands = new ArrayList<>();
            LOGGER.info("emit swift module");
            emitSwiftModule(pod, mergedContextWithPodsForSwift, emitSwiftModuleCommands);
// ******************************** Added for backward comapatibility *****************************************
// ******************************** Remove after 6 month ******************************************************
            for (int i = 0; i < emitSwiftModuleCommands.size(); ++i) {
                String cmd = emitSwiftModuleCommands.get(i);
                cmd = cmd.replaceAll("-DSWIFT_PACKAGE", "");
                emitSwiftModuleCommands.set(i, cmd);
            }
// ************************************************************************************************************
            ProcessExecutor.executeCommands(processExecutor, emitSwiftModuleCommands); // in parallel

            // compile swift source files one by one
            List<String> compileSwiftCommands = new ArrayList<>();
            for (File src : pod.swiftSourceFiles) {
                final int i = getAndIncreaseNameCount();
                File o = addCompileFileSwift(pod, i, src, mergedContextWithPodsForSwift, compileSwiftCommands);
                String objPath = ExtenderUtil.getRelativePath(buildState.jobDir, o);
                objs.add(objPath);
            }
            LOGGER.info("compiling {} swift files", compileSwiftCommands.size());
// ******************************** Added for backward comapatibility *****************************************
// ******************************** Remove after 6 month ******************************************************
            for (int i = 0; i < compileSwiftCommands.size(); ++i) {
                String cmd = compileSwiftCommands.get(i);
                cmd = cmd.replaceAll("-DSWIFT_PACKAGE", "");
                compileSwiftCommands.set(i, cmd);
            }
// ************************************************************************************************************
            progressReporter.compileBatchBegin(pod.name, compileSwiftCommands.size());
            ProcessExecutor.executeCommands(processExecutor, compileSwiftCommands, () -> progressReporter.fileCompiled(pod.name)); // in parallel

            generateSwiftCompatabilityHeaders(pod, resolvedPods.getCurrentPodsDirectory());
        }

        List<String> commands = new ArrayList<>();
        for (File src : pod.sourceFiles) {
            String extension = FilenameUtils.getExtension(src.getAbsolutePath());
            final int i = getAndIncreaseNameCount();
            File o = null;
            // use the correct context depending on the source file language
            if (extension.equals("c")) {
                o = addCompileFileCppStatic(i, pod.dir, src, mergedContextWithPodsForC, commands, getPodIncludeDir(pod));
            }
            else if (extension.equals("m")) {
                o = addCompileFileCppStatic(i, pod.dir, src, mergedContextWithPodsForObjC, commands, getPodIncludeDir(pod));
            }
            else if (extension.equals("mm")) {
                o = addCompileFileCppStatic(i, pod.dir, src, mergedContextWithPodsForObjCpp, commands, getPodIncludeDir(pod));
            }
            else {
                o = addCompileFileCppStatic(i, pod.dir, src, mergedContextWithPodsForCpp, commands, getPodIncludeDir(pod));
            }
            String objPath = ExtenderUtil.getRelativePath(buildState.jobDir, o);
            objs.add(objPath);
        }
        LOGGER.info("compiling {} source files", commands.size());
        progressReporter.compileBatchBegin(pod.name, commands.size());
        ProcessExecutor.executeCommands(processExecutor, commands, () -> progressReporter.fileCompiled(pod.name)); // in parallel

        return objs;
    }

    void buildPodAsFramework(PodBuildSpec spec, String targetPlatform, File targetSupportFileDir) throws ExtenderException, IOException, InterruptedException {
        // Collect resource bundles
        List<File> resourceBundles = ResolvedPods.createPodResourceBundles(spec, spec.buildDir, targetPlatform, buildState.getJobDir());

        if (PodUtils.hasSourceFiles(spec)) {
            Map<String, Collection<File>> enumeratedFiles = new HashMap<>();
            String podName = spec.name;
            // Create output folder and output framework folder
            File frameworkDir = new File(spec.buildDir, String.format("%s.framework", spec.moduleName));
            frameworkDir.mkdirs();
            File frameworkHeaders = new File(frameworkDir, "Headers");
            File frameworkModules = new File(frameworkDir, "Modules");

            String frameworkHeadersDirPath = frameworkHeaders.toString();
            // Collect headers
            for (File header : spec.publicHeaders) {
                JobFiles.copyFileToDirectory(buildState.jobDir, header, frameworkHeaders);
                PodBuildUtil.putFileNameIntoVFS(enumeratedFiles, frameworkHeadersDirPath, header);
            }

            // copy first time
            File sourceModuleMap = Path.of(targetSupportFileDir.toString(), podName, String.format("%s.modulemap", podName)).toFile();
            JobFiles.copyFile(buildState.jobDir, sourceModuleMap, new File(frameworkModules, "module.modulemap"));
            PodBuildUtil.putFileNameIntoVFS(enumeratedFiles, frameworkModules.toString(), sourceModuleMap);

            File sourceUmbrellaHeader = Path.of(targetSupportFileDir.toString(), podName, String.format("%s-umbrella.h", podName)).toFile();
            JobFiles.copyFileToDirectory(buildState.jobDir, sourceUmbrellaHeader, frameworkHeaders);
            PodBuildUtil.putFileNameIntoVFS(enumeratedFiles, frameworkHeadersDirPath, sourceUmbrellaHeader);

            PodBuildUtil.generateVFSOverlay(buildState.jobDir, spec, enumeratedFiles);
            // Compile library
            File library = buildPodLibrary(spec);

            JobFiles.copyFile(buildState.jobDir, library, new File(frameworkDir, spec.moduleName));

            // copy from generateSwiftCompatabilityHeader
            if (spec.swiftModuleHeader != null && spec.swiftModuleHeader.exists()) {
                JobFiles.copyFileToDirectory(buildState.jobDir, spec.swiftModuleHeader, frameworkHeaders);
                // copy the second time because during generating swift compatibility header modulemap was updated
                File updatedModuleMap = new File(spec.buildDir, String.format("%s.modulemap", spec.moduleName));
                JobFiles.copyFile(buildState.jobDir, updatedModuleMap, new File(frameworkModules, "module.modulemap"));
            }

            // Copy swift module 
            File swiftModule = new File(spec.buildDir, spec.moduleName + ".swiftmodule");
            if (swiftModule.exists()) {
                File targetSwiftModuleDir = new File(frameworkModules, spec.moduleName + ".swiftmodule");
                File targetSwiftModuleName = new File(targetSwiftModuleDir, String.format("%s.swiftmodule", PodUtils.swiftModuleNameFromPlatform(targetPlatform)));
                JobFiles.copyFile(buildState.jobDir, swiftModule, targetSwiftModuleName);
            }
            // 4.2. Copy modulemap
            for (File bundle : resourceBundles) {
                JobFiles.copyDirectoryToDirectory(buildState.jobDir, bundle, frameworkDir);
            }
            Set<File> resources = new HashSet<>();
            ResolvedPods.addPodResources(spec, resources);
            for (File res : resources) {
                JobFiles.copyFileToDirectory(buildState.jobDir, res, frameworkDir);
            }

            // copy Info.plist
            File sourceInfoPlist = Path.of(targetSupportFileDir.toString(), podName, String.format("%s-Info.plist", podName)).toFile();
            PodBuildUtil.generatedInfoPlistFromTemplate(buildState.jobDir, sourceInfoPlist, Map.of(
                "PODS_DEVELOPMENT_LANGUAGE", "en",
                "EXECUTABLE_NAME", spec.moduleName,
                "PRODUCT_BUNDLE_IDENTIFIER", String.format("org.cocoapods.%s", spec.moduleName),
                "PRODUCT_NAME", spec.moduleName,
                "CURRENT_PROJECT_VERSION", "1"

            ), new File(frameworkDir, "Info.plist"));

            // 5. Sign framework
            ProcessUtils.execCommand(List.of(
                "/usr/bin/codesign",
                "--force",
                "--sign",
                "-",
                "--timestamp=none",
                "--generate-entitlement-der",
                frameworkDir.getAbsolutePath()
            ), buildState.getJobDir(), null);
        }
    }

    /*
     * @return resultLib File Result static/dynamic library or null is no source files
     */
    File buildPodLibrary(PodBuildSpec spec) throws ExtenderException, IOException, InterruptedException {
        LOGGER.info("buildPods - compiling pod source files for {}", spec.name);
        // The source files of each pod will be compiled and built as a library.
        // We use the same mechanism as when building the extension and create a
        // manifest context for each pod
        Map<String, Object> manifestContext = new HashMap<>();
        manifestContext = ExtenderUtil.mergeContexts(manifestContext, this.platformConfig.context);
        manifestContext = ExtenderUtil.mergeContexts(manifestContext, this.platformVariantConfig.context);
        manifestContext.put("extension_name", spec.name);
        manifestContext.put("extension_name_upper", spec.name.toUpperCase());
        manifestContext.put("osMinVersion", resolvedPods.getPlatformMinVersion());
        manifestContext.put("env.IOS_VERSION_MIN", resolvedPods.getPlatformMinVersion());

        // Compile pod source files
        List<String> objs = compilePodSourceFiles(spec, manifestContext);
        if (!objs.isEmpty()) {
            // Create c++ library
            File lib = new File(spec.buildDir ,String.format(platformConfig.writeLibPattern, manifestContext.get("extension_name") + "_" + getNameUUID()));
            Map<String, Object> context = createContext(manifestContext);
            context.put("tgt", lib);
            context.put("objs", objs);
            LOGGER.info("creating library {} from {} objects", lib.getName(), objs.size());
            executeCommand(platformConfig.libCmd, context);
            return lib;
        }
        return null;
    }

    // build the source files of each resolved pod file into a library
    private List<File> buildPods() throws IOException, InterruptedException, ExtenderException {
        List<File> outputFiles = new ArrayList<>();
        if (resolvedPods == null) {
            LOGGER.info("buildPods - no pods");
            return outputFiles;
        }

        boolean asFramework = resolvedPods.useFrameworks();
        LOGGER.info("buildPods - compiling pod source file as {}", asFramework ? "frameworks" : "libraries");
        for (PodBuildSpec pod : resolvedPods.getPodSpecs()) {
            PodBuildUtil.generateHeaderMap(pod, buildState.getJobDir());
            if (asFramework) {
                buildPodAsFramework(pod, buildState.fullPlatform, resolvedPods.getTargetSupportFilesDir());
            } else {
                buildPodLibrary(pod);
            }
        }

        return outputFiles;
    }

    private List<File> buildNativeDepsArtifacts() throws IOException, InterruptedException, ExtenderException {
        List<File> outputFiles = new ArrayList<>();
        if (resolvedNativeDeps.isEmpty()) {
            return outputFiles;
        }

        LOGGER.info("buildNativeDepsArtifacts - adding resources to build output");
        File resourcesBuildDir = new File(buildState.buildDir, "resources");
        Files.createDirectories(resourcesBuildDir.toPath());
        File frameworksBuildDir = new File(buildState.buildDir, "frameworks");
        Files.createDirectories(frameworksBuildDir.toPath());

        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            for (File resourceFile : deps.getResources()) {
                // the resources of every dependency manager are flattened into one directory,
                // so a pod and a Swift package can vendor the same name - overwrite and report
                // it instead of failing the build on the second copy
                File resourceDest = new File(resourcesBuildDir, resourceFile.getName());
                boolean collision = resourceDest.exists();
                if (collision) {
                    LOGGER.warn("buildNativeDepsArtifacts - duplicate resource {}, overwriting", resourceFile.getName());
                    if (resourceDest.isDirectory() != resourceFile.isDirectory()) {
                        FileUtils.forceDelete(resourceDest);
                    }
                }
                if (resourceFile.isFile()) {
                    JobFiles.copyFile(buildState.jobDir, resourceFile, resourceDest);
                } else {
                    resourceDest.mkdirs();
                    JobFiles.copyDirectory(buildState.jobDir, resourceFile, resourceDest, null);
                }
                if (!collision) {
                    outputFiles.add(resourceDest);
                }
            }

            outputFiles.addAll(deps.createResourceBundles(resourcesBuildDir, buildState.fullPlatform));

            for (File framework : deps.getDynamicFrameworks()) {
                // copy framework and filter out certain files and folders
                LOGGER.info("buildNativeDepsArtifacts - adding {}", framework.getName());
                File frameworkDestDir = new File(frameworksBuildDir, framework.getName());
                JobFiles.copyDirectory(buildState.jobDir, framework, frameworkDestDir, new FileFilter() {
                    @Override
                    public boolean accept(File pathname) {
                        String name = pathname.getName();
                        return !name.equals("Headers")
                            && !name.equals("Modules");
                    }
                });
                outputFiles.add(frameworkDestDir);
            }

            File lockFile = deps.getLockFile();
            if (lockFile != null) {
                LOGGER.info("buildNativeDepsArtifacts - adding {} to build output", lockFile.getName());
                File destLockFile = new File(buildState.buildDir, lockFile.getName());
                JobFiles.copyFile(buildState.jobDir, lockFile, destLockFile);
                outputFiles.add(destLockFile);
            }
        }

        return outputFiles;
    }

    private File getStaticLibraryFile(Map<String, Object> manifestContext, File libraryOut) {
        if (libraryOut != null)
            return libraryOut;
        return createBuildFile(String.format(platformConfig.writeLibPattern, manifestContext.get("extension_name") + "_" + getNameUUID()));
    }

    private List<File> buildExtensionInternal_Cpp(File manifest, Map<String, Object> manifestContext, List<File> srcFiles, List<File> swiftFiles, File libraryOut) throws IOException, InterruptedException, ExtenderException {
        LOGGER.info("buildExtensionInternal_Cpp");

        File extDir = manifest.getParentFile();

        // Compile extension source files
        List<String> objs = new ArrayList<>();
        objs.addAll(compileExtensionSwiftFiles(extDir, manifestContext, swiftFiles));
        ExtensionObjectCommands compilePlan = planExtensionSourceFiles(extDir, manifestContext, srcFiles);
        objs.addAll(compilePlan.objects());

        // Create c++ library
        File libCpp = getStaticLibraryFile(manifestContext, libraryOut);

        Map<String, Object> context = createContext(manifestContext);
        context.put("tgt", libCpp);
        context.put("objs", objs);
        String extensionName = (String) manifestContext.get("extension_name");
        boolean cacheable = extensionCompileFingerprint != null && swiftFiles.isEmpty() && !srcFiles.isEmpty();
        Optional<ExtensionCacheBypass> bypass = cacheable
                ? buildCachedExtension(extensionName, compilePlan, srcFiles, libCpp, context) : Optional.empty();
        if (!cacheable || bypass.isPresent()) {
            compileExtensionSourceFiles(extensionName, compilePlan.commands());
            executeCommand(platformConfig.libCmd, context);
        }
        // Counted only now: an extension that does not compile says nothing about the cache.
        bypass.ifPresent(reason -> metricsWriter.measureExtensionCacheRequest(buildState.fullPlatform, "bypass",
                reason.reason().label(), reason.millis()));

        List<File> out = new ArrayList<>();
        out.add(libCpp);
        return out;
    }

    private record ExtensionCacheBypass(Reason reason, long millis) {}

    /** Builds or restores the archive, unless it returns why the extension has to take the regular compilation path. */
    private Optional<ExtensionCacheBypass> buildCachedExtension(String extensionName, ExtensionObjectCommands plan, List<File> sources,
            File archive, Map<String, Object> archiveContext) throws IOException, InterruptedException, ExtenderException {
        long start = System.nanoTime();
        List<String> archiveArgs;
        try {
            archiveArgs = CommandLineTokenizer.parse(templateExecutor.execute(platformConfig.libCmd, archiveContext));
        } catch (IllegalArgumentException e) {
            return bypassExtensionCache(extensionName, Reason.COMMAND, "unreadable archive command", start);
        }
        // Thin archives or custom archive commands can keep references to task-local objects.
        String archiver = ExtensionCompileFingerprint.isWebPlatform(buildState.fullPlatform)
                ? "(?:.*/)?emar" : "(?:.*/)?(?:[A-Za-z0-9_]+-)*ar";
        if (archiveArgs.size() != plan.objects().size() + 3 || !archiveArgs.getFirst().matches(archiver)
                || !archiveArgs.get(1).equals("rcs") || !archiveArgs.get(2).equals(archive.toString())
                || !archiveArgs.subList(3, archiveArgs.size()).equals(plan.objects()) || !archive.getName().endsWith(".a")) {
            return bypassExtensionCache(extensionName, Reason.COMMAND, "archive command", start);
        }
        // Route debug and macro paths consistently through the temporary job-directory boundary.
        String prefix = CommandLineTokenizer.escapeWhitespace(buildState.jobDir.getAbsolutePath());
        List<String> commands = plan.commands().stream()
                .map(command -> command + " -ffile-prefix-map=" + prefix + "=. -fdebug-compilation-dir=.")
                .toList();
        ExtensionCompileFingerprint.Keys keys;
        try {
            keys = extensionCompileFingerprint.keys(extensionName, commands, plan.objects(),
                    sources.stream().map(File::toPath).toList(), archiveArgs.getFirst() + " rcs");
        } catch (NotCacheableException e) {
            return bypassExtensionCache(extensionName, e.reason(), e.getMessage(), start);
        } catch (IOException e) {
            LOGGER.debug("Could not fingerprint native extension {}", extensionName, e);
            return bypassExtensionCache(extensionName, Reason.IO_ERROR, null, start);
        }
        JobFiles.requireWithin(buildState.jobDir, archive.getParentFile());
        OptionalLong compileMillis = extensionCompileCache.restore(keys.family(), keys.direct(), archive.toPath());
        if (compileMillis.isPresent()) {
            reportCachedExtension(extensionName, commands.size(), new ExtensionCompileCache.Result(
                    ExtensionCompileCache.Outcome.DIRECT_HIT, compileMillis.getAsLong(), null), start);
            return Optional.empty();
        }

        // Empty when the preprocessor ran out of time. The compilation can still seed a hit for exactly
        // the same inputs then.
        Optional<ExtensionProbe> probe;
        try {
            probe = preprocessExtension(keys);
        } catch (NotCacheableException e) {
            return bypassExtensionCache(extensionName, e.reason(), e.getMessage(), start);
        }

        int logged = processExecutor.getOutput().length();
        try {
            ExtensionCompileCache.Result result = extensionCompileCache.buildOrRestore(keys.family(), keys.direct(),
                    probe.map(ExtensionProbe::key).orElse(null), archive.toPath(),
                    () -> compileWithDependencyCheck(extensionName, commands, plan.objects(), keys, probe, archive, archiveContext));
            reportCachedExtension(extensionName, commands.size(), result, start);
            return Optional.empty();
        } catch (IOException e) {
            if (probe.isEmpty() && mayBeTimeDependent(e)) {
                // The errors of -Werror=date-time are not errors of the extension.
                processExecutor.truncateLog(logged);
                return bypassExtensionCache(extensionName, Reason.TIME_OR_INCLUDE_MARKER, "time-dependent source", start);
            }
            throw e;
        }
    }

    // Whether -Werror=date-time may have failed the compilation, also when the compiler said so in output that was cut.
    private static boolean mayBeTimeDependent(IOException e) {
        return !(e instanceof CommandTimeoutException) && e.getMessage() != null
                && (e.getMessage().contains("-Wdate-time]") || e.getMessage().contains(ProcessExecutor.OUTPUT_TRUNCATED));
    }

    private void reportCachedExtension(String extensionName, int sourceCount, ExtensionCompileCache.Result result, long start) {
        // What the cache cost the job: the compilation it ran would have taken place anyway.
        long overhead = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) - (result.restored() ? 0 : result.compileMillis());
        if (result.restored()) {
            progressReporter.compileBatchBegin(extensionName, sourceCount);
            for (int i = 0; i < sourceCount; i++) {
                progressReporter.fileCompiled(extensionName);
            }
            metricsWriter.measureExtensionCacheSaved(buildState.fullPlatform, result.compileMillis());
        }
        logExtensionCache(extensionName, switch (result.outcome()) {
            case DIRECT_HIT -> "direct hit";
            case EFFECTIVE_HIT -> "effective hit";
            case STORED -> "compiled";
            case NOT_STORED -> "compiled, not stored, " + result.reason().label();
        }, start);
        metricsWriter.measureExtensionCacheRequest(buildState.fullPlatform, result.outcome().name().toLowerCase(Locale.ROOT),
                result.reason() == null ? "none" : result.reason().label(), overhead);
    }

    private Optional<ExtensionCacheBypass> bypassExtensionCache(String extensionName, Reason reason, String detail, long start) {
        logExtensionCache(extensionName, "not cached, " + reason.label()
                + (detail == null ? "" : ": " + LogSanitizer.sanitize(detail)), start);
        return Optional.of(new ExtensionCacheBypass(reason, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)));
    }

    // An entry may depend only on what its key covers, so nothing that an earlier command of the job
    // left at an output path may reach the compiler or the archiver.
    private Reason compileAndArchive(String extensionName, List<String> commands, List<String> objects,
            File archive, Map<String, Object> archiveContext) throws IOException, InterruptedException, ExtenderException {
        for (String object : objects) {
            JobFiles.deleteIfExists(buildState.jobDir, new File(buildState.jobDir, object));
        }
        compileExtensionSourceFiles(extensionName, commands);
        JobFiles.deleteIfExists(buildState.jobDir, archive);
        executeCommand(platformConfig.libCmd, archiveContext);
        return ExtensionCompileCache.holdsExactly(archive.toPath(), objects) ? null : Reason.UNEXPECTED_MEMBERS;
    }

    private Reason compileWithDependencyCheck(String extensionName, List<String> commands, List<String> objects,
            ExtensionCompileFingerprint.Keys keys, Optional<ExtensionProbe> probe, File archive, Map<String, Object> archiveContext)
            throws IOException, InterruptedException, ExtenderException {
        List<Path> dependencies = new ArrayList<>();
        try {
            List<String> checkedCommands = new ArrayList<>();
            for (String command : commands) {
                Path depfile = Files.createTempFile(buildState.buildDir.toPath(), "extension-deps-", ".d");
                dependencies.add(depfile);
                checkedCommands.add(command + (probe.isEmpty() ? " -Werror=date-time" : "") + " -MD -MT extender -MF "
                        + CommandLineTokenizer.escapeWhitespace(depfile.toAbsolutePath().toString()));
            }
            Reason reason = compileAndArchive(extensionName, checkedCommands, objects, archive, archiveContext);
            if (reason != null) {
                return reason;
            }
            // The effective key stands for the files the preprocessor read, and some may have come or gone since,
            // such as an object of this extension.
            List<SortedMap<String, String>> compiled = extensionCompileFingerprint.readFiles(keys, dependencies);
            return probe.isEmpty() || probe.get().files().equals(compiled) ? null : Reason.UNCOVERED_HEADER;
        } catch (NotCacheableException e) {
            return e.reason();
        } finally {
            dependencies.forEach(this::deleteTemporary);
        }
    }

    private void deleteTemporary(Path file) {
        try {
            JobFiles.deleteIfExists(buildState.jobDir, file.toFile());
        } catch (IOException e) {
            LOGGER.debug("Could not remove {}", file, e);
        }
    }

    private void logExtensionCache(String extension, String result, long start) {
        long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String message = String.format("Native extension cache: %s %s (%d ms)", extension, result, millis);
        LOGGER.info(message);
        processExecutor.putLog(message + "\n");
    }

    private record ExtensionProbe(String key, List<SortedMap<String, String>> files) {}

    /** Returns nothing when the preprocessor takes longer than the cache allows. */
    private Optional<ExtensionProbe> preprocessExtension(ExtensionCompileFingerprint.Keys keys)
            throws InterruptedException, NotCacheableException {
        long timeout = extensionCompileCache.probeTimeoutMillis();
        if (timeout <= 0) {
            return Optional.empty();
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        List<Path> outputs = new ArrayList<>();
        List<Path> dependencies = new ArrayList<>();
        try {
            List<Callable<Void>> probes = new ArrayList<>();
            for (List<String> probe : keys.probes()) {
                Path output = Files.createTempFile(buildState.buildDir.toPath(), "extension-preprocess-", ".i");
                outputs.add(output);
                Path depfile = Files.createTempFile(buildState.buildDir.toPath(), "extension-deps-", ".d");
                dependencies.add(depfile);
                probes.add(() -> {
                    long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remaining <= 0) {
                        throw new TimeoutException("Extension preprocessing budget expired");
                    }
                    ProcessExecutor executor = new ProcessExecutor(processExecutor.getSandbox());
                    executor.setCwd(buildState.jobDir);
                    executor.putEnv(processExecutor.getEnv());
                    executor.setPolicy(processExecutor.getPolicy());
                    executor.setCommandTimeout(remaining);
                    List<String> args = new ArrayList<>(probe);
                    args.addAll(List.of("-MD", "-MT", "extender", "-MF", depfile.toAbsolutePath().toString()));
                    args.add("-Werror=date-time");
                    args.add("-o");
                    args.add(output.toAbsolutePath().toString());
                    executor.execute(args);
                    return null;
                });
            }
            int parallelism = Math.min(probes.size(), Runtime.getRuntime().availableProcessors());
            try (var pool = Executors.newFixedThreadPool(parallelism)) {
                for (var future : pool.invokeAll(probes)) {
                    future.get();
                }
            }
            if (System.nanoTime() >= deadline) {
                return Optional.empty();
            }
            List<SortedMap<String, String>> files = extensionCompileFingerprint.readFiles(keys, dependencies);
            return Optional.of(new ExtensionProbe(extensionCompileFingerprint.effective(keys, outputs, files), files));
        } catch (ExecutionException e) {
            LOGGER.debug("Could not preprocess extension for semantic cache lookup", e);
            Throwable cause = e.getCause();
            if (cause instanceof CommandTimeoutException || cause instanceof TimeoutException) {
                return Optional.empty();
            }
            throw new NotCacheableException(cause instanceof IOException failure && mayBeTimeDependent(failure)
                    ? Reason.TIME_OR_INCLUDE_MARKER : Reason.PROBE_FAILED, null);
        } catch (IOException e) {
            LOGGER.debug("Could not preprocess extension for semantic cache lookup", e);
            throw new NotCacheableException(Reason.IO_ERROR, null);
        } finally {
            dependencies.forEach(this::deleteTemporary);
            outputs.forEach(this::deleteTemporary);
        }
    }

    private List<File> buildExtensionInternal_CSharp(File manifest, Map<String, Object> manifestContext, File libraryOut) throws IOException, InterruptedException, ExtenderException {
        LOGGER.info("buildExtensionInternal_CSharp");

        List<File> out = new ArrayList<>();

        if (libraryOut != null) {
            // TODO: Allow to set the actual output artifact path or name (i.e. libCpp.getAbsolutePath())
            throw new ExtenderException(String.format("%s:1: error: We currently don't support merging or building two library files at the same time!", ExtenderUtil.getRelativePath(buildState.uploadDir, manifest)));
        }

        // Create static library
        File library = getStaticLibraryFile(manifestContext, libraryOut);
        String name = library.getName();
        name = name.substring(0, name.lastIndexOf('.'));

        File extDir = manifest.getParentFile();

        File sdkDir = new File(buildState.sdk, "sdk");
        File sdkCsDir = new File(sdkDir, "cs");
        File sdkCsdmSDKDir = new File(sdkCsDir, "dmsdk");
        // The Defold SDK is granted read-only and is shared between jobs, but MSBuild writes obj/
        // beside every project it restores, including one reached through a ProjectReference. The
        // dmsdk project is self-contained source (no project reference of its own, nothing outside
        // its directory), so the job builds against a copy inside its own build directory.
        File jobSdkCsdmSDKDir = new File(buildState.jobDir, "cs-dmsdk");
        // an earlier command of this job may have left a link here, or nested inside here; the
        // copy would write through it, so every destination entry is checked against jobDir
        JobFiles.copyDirectory(buildState.jobDir, buildState.sdk, sdkCsdmSDKDir, jobSdkCsdmSDKDir, null);
        File sdkProject = new File(jobSdkCsdmSDKDir, "dmsdk.csproj");

        Map<String, Object> context = createContext(manifestContext);

        // Make sure the engine libraries aren't starting with "lib" (i.e. "libextension" -> "extension")
        List<String> libs = (List<String>)context.get("engineLibs");
        if (ExtenderUtil.isWindowsTarget(buildState.fullPlatform))
        {
            libs = new ArrayList<>();
            for (String lib : (List<String>)context.get("engineLibs")) {
                if (lib.startsWith("lib"))
                    lib = lib.substring(3);
                libs.add(lib);
            }
        }

        CSharpBuilder csBuilder = new CSharpBuilder(processExecutor, templateExecutor, context);
        csBuilder.setSdkProject(sdkProject);
        csBuilder.setSourceDirectory(extDir);
        csBuilder.setOutputDirectory(new File(buildState.buildDir, extDir.getName()));
        csBuilder.setEngineLibraries(libs);
        csBuilder.setOutputFile(library);
        csBuilder.setOutputName(name);
        csBuilder.setPlatform(buildState.fullPlatform);
        out.addAll(csBuilder.build());
        return out;
    }

    private List<File> buildExtensionInternal(File manifest, Map<String, Object> manifestContext, List<File> srcDirs, File libraryOut) throws IOException, InterruptedException, ExtenderException {
        LOGGER.info("buildExtensionInternal");

        File extDir = manifest.getParentFile();

        // Gather all the source files
        List<File> srcFiles = ExtenderUtil.listFiles(srcDirs, platformConfig.sourceRe);

        // Added in 1.4.9
        if (platformConfig.zigSourceRe != null)
            srcFiles.addAll(ExtenderUtil.listFiles(srcDirs, platformConfig.zigSourceRe));

        // Generate C++ files first (output into the source folder)
        List<File> protoFiles = ExtenderUtil.listFiles(srcDirs, ExtenderConst.PROTO_RE);
        List<File> generated = generateProtoCxxForEngine(extDir, manifestContext, protoFiles);
        if (!protoFiles.isEmpty() && generated.isEmpty()) {
            throw new ExtenderException(String.format("%s:1: error: Protofiles didn't generate any output engine cpp files!", ExtenderUtil.getRelativePath(buildState.uploadDir, protoFiles.get(0)) ));
        }
        srcFiles.addAll(generated);

        // Added in 1.9.+
        List<File> srcCSFiles = new ArrayList<>();
        if (platformConfig.csSourceRe != null) {
            srcCSFiles.addAll(ExtenderUtil.listFiles(srcDirs, platformConfig.csSourceRe));
        }

        List<File> swiftFiles = collectSwiftSourceFiles(manifest, extDir, srcDirs);

        if (srcFiles.isEmpty() && srcCSFiles.isEmpty() && swiftFiles.isEmpty()) {
            throw new ExtenderException(String.format("%s:1: error: Extension has no source!", ExtenderUtil.getRelativePath(buildState.uploadDir, manifest) ));
        }

        List<File> outputFiles = new ArrayList<>();
        if (!srcFiles.isEmpty() || !swiftFiles.isEmpty())
            outputFiles.addAll(buildExtensionInternal_Cpp(manifest, manifestContext, srcFiles, swiftFiles, libraryOut));
        if (!srcCSFiles.isEmpty())
        {
            this.needsCSLibraries = true; // If we need to link, we need the static libraries
            outputFiles.addAll(buildExtensionInternal_CSharp(manifest, manifestContext, libraryOut));
        }
        return outputFiles;
    }

    private List<File> buildExtension(File manifest, Map<String, Object> manifestContext) throws IOException, InterruptedException, ExtenderException {
        LOGGER.info("buildExtension");
        File extDir = manifest.getParentFile();
        List<File> srcDirs = new ArrayList<>();
        srcDirs.add(new File(extDir, FOLDER_COMMON_SRC));
        srcDirs.add(new File(extDir, FOLDER_ENGINE_SRC));
        return buildExtensionInternal(manifest, manifestContext, srcDirs, null);
    }

    private List<File> buildLibrary(File manifest, Map<String, Object> manifestContext) throws IOException, InterruptedException, ExtenderException {
        LOGGER.info("buildLibrary");
        List<File> srcDirs = new ArrayList<>();
        srcDirs.add(buildState.uploadDir);
        String libName = String.format(platformConfig.writeLibPattern, manifestContext.get("extension_name"));
        return buildExtensionInternal(manifest, manifestContext, srcDirs, new File(buildState.buildDir, libName));
    }

    private List<File> buildPipelineExtension(File manifest, Map<String, Object> manifestContext) throws IOException, InterruptedException, ExtenderException {
        if (platformConfig.protoEngineCxxCmd == null) {
            LOGGER.info("This SDK version doesn't support compiling plugins!");
            return new ArrayList<File>();
        }

        File extDir = manifest.getParentFile();
        File extBuildDir = createDir(buildState.buildDir, extDir.getName());
        File[] srcDirs = { new File(extDir, FOLDER_COMMON_SRC), new File(extDir, FOLDER_PLUGIN_SRC) };

        List<File> protoFiles = ExtenderUtil.listFiles(srcDirs, ExtenderConst.PROTO_RE);

        List<File> outputFiles = new ArrayList<>();

        // ***************************************************************************
        // C++
        {
            List<File> srcFiles = ExtenderUtil.listFiles(srcDirs, platformConfig.sourceRe);

            if (srcFiles.isEmpty()) {
                LOGGER.info("No C++ source found for plugin. Skipping {}", extDir);
            } else {
                // We leave the C++ protobuf support for a later date
                // since the Java support is fully adequate, and also provides better error handling.
                //List<File> generatedFiles = generateProtoSrcForPlugin(extDir, manifestContext, protoFiles, "cpp");
                List<File> generatedFiles = new ArrayList<>();

                srcFiles.addAll(generatedFiles);

                List<String> objs = new ArrayList<>();
                List<String> commands = new ArrayList<>();

                // Compile C++ source into object files
                int i = getAndIncreaseNameCount();
                for (File src : srcFiles) {
                    File o = addCompileFileCppShared(i, extDir, src, manifestContext, commands);
                    objs.add(ExtenderUtil.getRelativePath(buildState.jobDir, o));
                    i++;
                }
                ProcessExecutor.executeCommands(processExecutor, commands); // in parallel

                File sharedLibrary = linkCppShared(extBuildDir, objs, manifestContext, platformConfig.linkCmdCXXSh);
                outputFiles.add(sharedLibrary);
            }

            // produce a shared library
        }

        // ***************************************************************************
        // Java
        {
            List<File> srcFiles = ExtenderUtil.listFiles(srcDirs, platformConfig.javaSourceRe);

            if (srcFiles.isEmpty()) {
                LOGGER.info("No Java source found for plugin. Skipping {}", extDir);
            } else {
                generateProtoSrcForPlugin(extDir, manifestContext, protoFiles, "java");
                List<File> generatedFiles = ExtenderUtil.listFiles(extBuildDir, platformConfig.javaSourceRe);

                srcFiles.addAll(generatedFiles);

                File sourcesListFile = new File(extBuildDir, "sources.txt");

                // Write source paths to sources.txt
                StringBuilder sourcesList = new StringBuilder();
                for (File javaFile : srcFiles) {
                    sourcesList.append(javaFile.getAbsolutePath()).append('\n');
                }
                JobFiles.writeString(buildState.jobDir, sourcesListFile, sourcesList.toString(), Charset.defaultCharset());

                File classesDir = new File(extBuildDir, "classes");
                Files.createDirectories(classesDir.toPath());

                {
                    Map<String, Object> context = createContext(manifestContext);

                    String classPath = classesDir.getAbsolutePath();
                    List<String> extraPaths = ExtenderUtil.getStringList(context, "javaPipelineClasspath");
                    for (String path : extraPaths) {
                        classPath += ":" + path;
                    }

                    context.put("classesDir", classesDir.getAbsolutePath());
                    context.put("classPath", classPath);
                    context.put("sourcesListFile", sourcesListFile.getAbsolutePath());
                    executeCommand(ExtenderUtil.sanitizeJavacCmd(platformConfig.javacCmd), context);
                }

                // Collect all classes into a Jar file
                Map<String, Object> context = createContext(manifestContext);
                File outputJar = new File(extBuildDir, String.format("plugin%s.jar", manifestContext.get("extension_name")));

                context.put("outputJar", outputJar.getAbsolutePath());
                context.put("classesDir", classesDir.getAbsolutePath());
                executeCommand(platformConfig.jarCmd, context);

                outputFiles.add(outputJar);
            }
        }

        // ***************************************************************************
        // Python
        {
            if (!protoFiles.isEmpty()) {
                List<File> generatedFiles = generateProtoSrcForPlugin(extDir, manifestContext, protoFiles, "python");
                outputFiles.addAll(generatedFiles);
            }
        }

        return outputFiles;
    }

    private List<String> patchLibs(List<String> libs) {
        if (libs == null) {
            return new ArrayList<>();
        }
        return libs;
    }

    private void getProjectPaths(Map<String, Object> mainContext, Map<String, Object> env) throws ExtenderException, IOException {
        Collection<String> extLibs = new HashSet<>();
        Collection<String> extShLibs = new HashSet<>();
        Collection<String> extLibPaths = new HashSet<>(Arrays.asList(buildState.buildDir.toString()));
        Collection<String> extFrameworks = new HashSet<>();
        Collection<String> extFrameworkPaths = new HashSet<>(Arrays.asList(buildState.buildDir.toString()));
        Collection<String> extJsLibs = new HashSet<>();

        extShLibs.addAll(ExtenderUtil.collectFilesByName(buildState.buildDir, platformConfig.shlibRe));
        extLibs.addAll(ExtenderUtil.collectFilesByName(buildState.buildDir, platformConfig.stlibRe));

        extFrameworks.addAll(collectDepFrameworks());
        extFrameworks.addAll(collectDepBuiltFrameworks());
        extFrameworkPaths.addAll(collectDepFrameworkSearchPaths());
        extFrameworkPaths.addAll(ExtenderUtil.getStringList(mainContext, ExtensionManifestValidator.FRAMEWORK_SEARCH_PATHS));
        extLibs.addAll(collectDepStaticLibraries());
        extLibPaths.addAll(collectDepLibrarySearchPaths());

        for (File extDir : this.extDirs) {
            File libDir = new File(extDir, "lib" + File.separator + buildState.fullPlatform); // e.g. arm64-ios

            if (libDir.exists()) {
                extLibPaths.add(libDir.toString());
                extFrameworkPaths.add(libDir.toString());
            }

            extShLibs.addAll(ExtenderUtil.collectFilesByName(libDir, platformConfig.shlibRe));
            extLibs.addAll(ExtenderUtil.collectFilesByName(libDir, platformConfig.stlibRe));
            extJsLibs.addAll(ExtenderUtil.collectFilesByPath(libDir, ExtenderConst.JS_RE));

            extFrameworks.addAll(getFrameworks(extDir));

            String[] platformParts = buildState.fullPlatform.split("-");
            if (platformParts.length == 2) {
                File libCommonDir = new File(extDir, "lib" + File.separator + platformParts[1]); // e.g. ios

                if (libCommonDir.exists()) {
                    extLibPaths.add(libCommonDir.toString());
                    extFrameworkPaths.add(libCommonDir.toString());
                }

                extShLibs.addAll(ExtenderUtil.collectFilesByName(libCommonDir, platformConfig.shlibRe));
                extLibs.addAll(ExtenderUtil.collectFilesByName(libCommonDir, platformConfig.stlibRe));
                extJsLibs.addAll(ExtenderUtil.collectFilesByPath(libCommonDir, ExtenderConst.JS_RE));
                extFrameworkPaths.addAll(getFrameworkPaths(extDir));
            }
        }

        extShLibs = ExtenderUtil.pruneItems( extShLibs, ExtenderUtil.getStringList(mainContext, "includeDynamicLibs"), ExtenderUtil.getStringList(mainContext, "excludeDynamicLibs"));
        extLibs = ExtenderUtil.pruneItems( extLibs, ExtenderUtil.getStringList(mainContext, "includeLibs"), ExtenderUtil.getStringList(mainContext, "excludeLibs"));
        extJsLibs = ExtenderUtil.pruneItems( extJsLibs, ExtenderUtil.getStringList(mainContext, "includeJsLibs"), ExtenderUtil.getStringList(mainContext, "excludeJsLibs"));

        // This is a workaround due to a linker crash when the helpshift "Support" library is in front of the Facebook extension (not certain of this though)

        // TODO: Check it one more time
        // Collections.sort(extLibs, Collections.reverseOrder());

        env.put("libs", extLibs);
        env.put("dynamicLibs", extShLibs);
        env.put("libPaths", extLibPaths);

        if (ExtenderUtil.isAppleTarget(buildState.fullPlatform)) {
            env.put("frameworks", extFrameworks);
            env.put("frameworkPaths", extFrameworkPaths);
        }

        if (ExtenderUtil.isWebTarget(buildState.fullPlatform)) {
            env.put("jsLibs", extJsLibs);
        }
    }

    // Copies the Swift runtime libraries that the OS of the minimum version does not have, and that the
    // linked engine or a dynamic library embedded next to it refers to, next to the engine. The bundler
    // puts them into the application.
    void copySwiftRuntimeLibraries(Map<String, Object> linkContext, File exe, List<String> dynamicLibs) throws IOException, ExtenderException {
        Map<String, Object> context = createContext(linkContext);
        String target = (String)context.get("swiftSdkTarget");
        String sdkSettings = (String)context.get("swiftSdkSettings");
        String toolchain = (String)context.get("swiftToolchain");
        String minOsVersion = (String)context.get("osMinVersion");
        if (target == null || sdkSettings == null || toolchain == null || minOsVersion == null) {
            LOGGER.warn("Not checking the Swift runtime libraries: the platform does not describe its Swift SDK");
            return;
        }

        List<File> binaries = new ArrayList<>();
        binaries.add(exe);
        for (String dynamicLib : dynamicLibs) {
            binaries.add(new File(dynamicLib));
        }
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            for (File framework : deps.getDynamicFrameworks()) {
                binaries.add(frameworkBinary(framework));
            }
        }
        // The frameworks an extension supplies are linked as they are, and a dynamic one is
        // the only binary that refers to the libraries its own Swift code needs.
        for (File extDir : this.extDirs) {
            for (String libDir : getFrameworkPaths(extDir)) {
                for (String name : ExtenderUtil.collectDirsByName(new File(libDir), ExtenderConst.FRAMEWORK_RE)) {
                    File binary = frameworkBinary(new File(libDir, name + ".framework"));
                    if (binary.isFile()) {
                        binaries.add(binary);
                    }
                }
            }
        }

        int logLength = processExecutor.getOutput().length();
        for (File binary : binaries) {
            context.put("src", ExtenderUtil.getRelativePath(buildState.jobDir, binary));
            executeCommand(platformConfig.listSwiftRuntimeLibsCmd, context);
        }
        List<File> referenced = SwiftRuntimeLibraries.parseToolOutput(processExecutor.getOutput().substring(logLength));
        if (referenced.isEmpty()) {
            return;
        }

        SwiftRuntimeLibraries support = SwiftRuntimeLibraries.fromSdkSettings(new File(sdkSettings), target);
        if (support == null) {
            LOGGER.warn("Not checking the Swift runtime libraries: {} has no Swift support information for {}",
                    LogSanitizer.sanitize(sdkSettings), LogSanitizer.sanitize(target));
            return;
        }

        for (File library : support.select(referenced, minOsVersion)) {
            LOGGER.info("Adding Swift runtime library {} for the minimum OS version {}", library.getName(), minOsVersion);
            JobFiles.copyFileToDirectory(buildState.jobDir, new File(toolchain), library, buildState.buildDir);
        }
    }

    private static File frameworkBinary(File framework) {
        return new File(framework, framework.getName().replace(".framework", ""));
    }

    private List<File> linkEngine(List<String> symbols, Map<String, Object> linkContext, File resourceFile) throws IOException, InterruptedException, ExtenderException {
        LOGGER.info("Linking engine");

        File maincpp = new File(buildState.buildDir , "main.cpp");

        List<String> extSymbols = new ArrayList<>();
        extSymbols.addAll(symbols);

        Map<String, Object> mainContext = createContext(linkContext);

        extSymbols = ExtenderUtil.pruneItems( extSymbols, ExtenderUtil.getStringList(mainContext, "includeSymbols"), ExtenderUtil.getStringList(mainContext, "excludeSymbols") );

        List<String> cppSymbols = ExtenderUtil.pruneItems( ExtenderUtil.getStringList(mainContext, "symbols"), ExtenderUtil.getStringList(mainContext, "includeSymbols"), ExtenderUtil.getStringList(mainContext, "excludeSymbols"));
        mainContext.put("symbols", ExtenderUtil.makeUnique(cppSymbols));
        mainContext.put("ext", ImmutableMap.of("symbols", ExtenderUtil.makeUnique(extSymbols)));

        String main = templateExecutor.execute(config.main, mainContext);
        JobFiles.writeString(buildState.jobDir, maincpp, main, Charset.defaultCharset());

        File mainObject = compileMain(maincpp, linkContext);

        String writeExePattern = platformConfig.writeExePattern;
        File exe = new File(buildState.buildDir, writeExePattern);

        List<String> objects = new ArrayList<>();
        objects.add(ExtenderUtil.getRelativePath(buildState.jobDir, mainObject));
        if (resourceFile != null) { // For Win32 targets
            objects.add(ExtenderUtil.getRelativePath(buildState.jobDir, resourceFile));
        }

        Map<String, Object> env = new HashMap<>();
        getProjectPaths(mainContext, env);

        Map<String, Object> context = createContext(linkContext);
        context.put("src", objects);
        context.put("tgt", ExtenderUtil.getRelativePath(buildState.jobDir, exe));
        context.put("ext", env);

        // WINE->clang transition pt1: in the transition period from link.exe -> lld, we want to make sure we can write "foo" as opposed to "foo.lib"
        context.put("libs", patchLibs((List<String>) context.get("libs")));
        context.put("extLibs", patchLibs((List<String>) context.get("extLibs")));
        context.put("engineLibs", patchLibs((List<String>) context.get("engineLibs")));

        if (this.needsCSLibraries) {
            CSharpBuilder.updateContext(buildState.fullPlatform, buildState.buildDir, context);
            // The NativeAOT runtime archives go on the link line, and they live in whichever NuGet
            // cache resolved them - the instance-wide one when it is warm, the job's own otherwise.
            // The link runs under the toolchain policy, which knows about neither.
            processExecutor.setPolicy(processExecutor.getPolicy().withReadOnlyPaths(
                    List.of(CSharpBuilder.getNativePath(buildState.fullPlatform, buildState.buildDir).toString())));
        }

        List<String> commands = platformConfig.linkCmds; // Used by e.g. the Switch platform

        if (platformConfig.linkCmds == null) {
            commands = new ArrayList<>();
            commands.add(platformConfig.linkCmd);
        }

        for (String template : commands) {
            String command = templateExecutor.execute(template, context);

            // WINE->clang transition pt2: Replace any redundant ".lib.lib"
            LOGGER.info(command);
            command = command.replace(".lib.lib", ".lib").replace(".Lib.lib", ".lib").replace(".LIB.lib", ".lib");

            processExecutor.execute(command);
        }

        // Extract symbols
        if (buildState.isNeedSymbols()) {
            LOGGER.info("Extracting symbols");
            String symbolCmd = platformConfig.symbolCmd;
            if (symbolCmd != null && !symbolCmd.isBlank()) {
                Map<String, Object> symbolContext = createContext(linkContext);
                symbolContext.put("src", ExtenderUtil.getRelativePath(buildState.jobDir, exe));

                executeCommand(symbolCmd, symbolContext);
            }
        }
        else {
            LOGGER.info("Skipping extraction of symbols");
        }

        // collect dynamic libraries and copy to result folder
        List<String> dynamicLibsPathes = new ArrayList<>();
        for (File extDir : this.extDirs) {
            File libDir = new File(extDir, "lib" + File.separator + buildState.fullPlatform); // e.g. arm64-ios
            dynamicLibsPathes.addAll(ExtenderUtil.collectFilePathesByName(libDir, platformConfig.shlibRe));

            String[] platformParts = buildState.fullPlatform.split("-");
            if (platformParts.length == 2) {
                File libCommonDir = new File(extDir, "lib" + File.separator + platformParts[1]); // e.g. ios

                dynamicLibsPathes.addAll(ExtenderUtil.collectFilePathesByName(libCommonDir, platformConfig.shlibRe));
            }
        }

        for (String filepath : dynamicLibsPathes) {
            JobFiles.copyFileToDirectory(buildState.jobDir, new File(filepath), buildState.buildDir);
        }

        // Also without Swift sources in the extensions: a package, a pod or a prebuilt library can have Swift code
        if (platformConfig.listSwiftRuntimeLibsCmd != null) {
            copySwiftRuntimeLibraries(linkContext, exe, dynamicLibsPathes);
        }

        // Collect output/binaries
        String zipContentPattern = platformConfig.zipContentPattern;
        if (zipContentPattern == null) {
            zipContentPattern = writeExePattern;
        }

        // If we wish to grab the symbols, prepend the pattern (E.g. to "(.*dSYM)|(dmengine)")
        if (buildState.isNeedSymbols()) {
            String symbolsPattern = platformConfig.symbolsPattern;
            if (symbolsPattern != null && !symbolsPattern.isBlank()) {
                zipContentPattern = symbolsPattern + "|" + zipContentPattern;
            }
        }

        zipContentPattern = zipContentPattern + "|" + platformConfig.shlibRe;

        final Pattern p = Pattern.compile(zipContentPattern);
        List<File> outputFiles = Arrays.asList(buildState.buildDir.listFiles(new FileFilter(){
            @Override
            public boolean accept(File file) {
                return p.matcher(file.getName()).matches();
            }
        }));

        return outputFiles;
    }

    private List<File> getAndroidAssetsFolders() {
        List<File> assetDirs = new ArrayList<>();
        assetDirs.addAll(androidPackages.stream()
                                         .map(f -> new File(f, "assets"))
                                         .collect(Collectors.toList()));
        return assetDirs.stream()
                            .filter(f -> f.isDirectory())
                            .collect(Collectors.toList());
    }

    private List<File> getAndroidJniFolders() {
        List<File> jniDirs = new ArrayList<>();
        jniDirs.addAll(androidPackages.stream()
                                         .map(f -> new File(f, "jni"))
                                         .collect(Collectors.toList()));
        return jniDirs.stream()
                            .filter(f -> f.isDirectory())
                            .collect(Collectors.toList());
    }

    private List<String> getAndroidResourceFolders(String platform) {
        List<File> packageDirs = new ArrayList<>();

        // Resources uploaded by the client as pre-resolved packages. New feature from 1.2.165.
        // This is optional: an extension may ship only a local .aar (see androidPackages below)
        // and no "packages" directory at all, so we must not short-circuit when it is absent.
        File packageDir = new File(buildState.uploadDir, "packages");
        if (packageDir.exists()) {
            File[] uploadedPackages = packageDir.listFiles(File::isDirectory);
            if (uploadedPackages != null) {
                for (File dir : uploadedPackages) {
                    File resDir = ExtenderUtil.getAndroidResourceFolder(dir);
                    if (resDir != null) {
                        packageDirs.add(resDir);
                    }
                }
            }
        }

        // find all extension directories
        for (File extensionFolder : getExtensionFolders()) {
            for (String platformAlt : ExtenderUtil.getPlatformAlternatives(platform)) {
                File f = new File(extensionFolder, "res/" + platformAlt + "/res");
                if (!f.exists() || !f.isDirectory()) {
                    continue;
                }
                File resDir = ExtenderUtil.getAndroidResourceFolder(f);
                if (resDir != null) {
                    packageDirs.add(resDir);
                }
            }
        }

        // we add all packages (even non-directories)
        packageDirs.addAll(androidPackages.stream()
                                         .map(f -> new File(f, "res"))
                                         .collect(Collectors.toList()));

        return packageDirs.stream()
                        .filter(f -> f.isDirectory())
                        .map(File::getAbsolutePath)
                        .collect(Collectors.toList());
    }


    private static File createDir(File parent, String child) throws IOException {
        File dir = new File(parent, child);
        dir.mkdirs();
        return dir;
    }

    static String getCompiledResourceDirectoryName(int index, File resourceDirectory) {
        File packageDirectory = resourceDirectory.getParentFile();
        String packageName = packageDirectory == null ? "resources" : packageDirectory.getName();
        String safePackageName = packageName.replaceAll("[^A-Za-z0-9._-]", "_");
        return String.format("%04d-%s", index, safePackageName);
    }

    static List<String> getReturnedResourcePackageNames(
            List<String> resourceDirectories,
            Map<File, String> preferredPackageNames) throws IOException {
        List<String> baseNames = new ArrayList<>();
        for (String resourceDirectory : resourceDirectories) {
            File packageDirectory = new File(resourceDirectory).getParentFile();
            String preferredName = packageDirectory == null
                    ? null
                    : preferredPackageNames.get(packageDirectory.getCanonicalFile());
            baseNames.add(preferredName != null
                    ? preferredName
                    : packageDirectory == null ? "resources" : packageDirectory.getName());
        }
        Set<String> reservedNames = new HashSet<>(baseNames);
        Set<String> assignedNames = new HashSet<>();
        List<String> result = new ArrayList<>();

        for (int index = 0; index < baseNames.size(); index++) {
            String baseName = baseNames.get(index);
            if (assignedNames.add(baseName)) {
                // Preserve the existing externally visible package name whenever possible.
                result.add(baseName);
                continue;
            }

            String candidate = String.format("%s-%04d", baseName, index);
            int retry = 1;
            while (reservedNames.contains(candidate) || !assignedNames.add(candidate)) {
                candidate = String.format("%s-%04d-%d", baseName, index, retry++);
            }
            result.add(candidate);
        }
        return result;
    }

    /**
    * Compile android resources into "flat" files
    * https://developer.android.com/studio/build/building-cmdline#compile_and_link_your_apps_resources
    */
    private File compileAndroidResources(List<String> resourceDirectories, Map<String, Object> mergedAppContext) throws ExtenderException {
        LOGGER.info("Compiling Android resources");

        File outputDirectory = new File(buildState.buildDir, "compiledResources");
        outputDirectory.mkdirs();
        try {
            Map<String, Object> context = createContext(mergedAppContext);
            int resourceDirectoryIndex = 0;
            for (String resDir : resourceDirectories) {
                File resourceDirectory = new File(resDir);
                String packageName = getCompiledResourceDirectoryName(
                        resourceDirectoryIndex++,
                        resourceDirectory);

                // Keep one output directory per input. Different Maven groups may publish AARs
                // with the same filename, while AGP's exploded directory names omit the group.
                File packageDirectoryOut = createDir(outputDirectory, packageName);
                context.put("outputDirectory", packageDirectoryOut.getAbsolutePath());

                // iterate over the directories in the res directory of the package
                for (File resourceTypeDir : resourceDirectory.listFiles(File::isDirectory)) {
                    // compile each resource file to a .flat file
                    for (File resourceFile : resourceTypeDir.listFiles()) {
                        context.put("resourceFile", resourceFile.getAbsolutePath());

                        executeCommand(platformConfig.aapt2compileCmd, context);
                    }
                }
            }
        } catch (IOException e) {
            throw new ExtenderException(e, "Compiling Android resources");
        }

        return outputDirectory;
    }

    private Map<String, File> linkAndroidResources(File compiledResourcesDir, Map<String, Object> mergedAppContext) throws ExtenderException {
        LOGGER.info("Linking Android resources");

        Map<String, Object> context = createContext(mergedAppContext);
        Map<String, File> files = new HashMap<>();

        try {
            // write compiled resource list to a txt file
            StringBuilder sb = new StringBuilder();
            for (File packageDir : compiledResourcesDir.listFiles(File::isDirectory)) {
                for (File file : packageDir.listFiles()) {
                    if (file.getAbsolutePath().endsWith(".flat")) {
                        sb.append(file.getAbsolutePath() + " ");
                    }
                }
            }
            File resourceList = new File(buildState.buildDir, "compiledresources.txt");
            JobFiles.writeString(buildState.jobDir, resourceList, sb.toString(), Charset.defaultCharset());
            context.put("resourceListFile", resourceList.getAbsolutePath());

            // extra packages
            List<String> extraPackages = getExtraPackagesFromAndroidPackages();
            if (mergedAppContext.containsKey("aaptExtraPackages")) {
                extraPackages.addAll((List<String>)mergedAppContext.get("aaptExtraPackages"));
            }
            if (!extraPackages.isEmpty()) {
                String extraPackagesString = String.join(":", extraPackages);
                context.put("extraPackages", extraPackagesString);
                LOGGER.info("Extra packages {}", extraPackagesString);
            }

            File manifestFile = new File(buildState.buildDir, MANIFEST_ANDROID);
            context.put("manifestFile", manifestFile.getAbsolutePath());

            File resourceIdsFile = new File(buildState.buildDir, "resource_ids.txt");
            context.put("resourceIdsFile", resourceIdsFile.getAbsolutePath());

            File outputJavaDirectory = createDir(buildState.buildDir, "out_java");
            context.put("outJavaDirectory", outputJavaDirectory.getAbsolutePath());

            File outApkFile = new File(buildState.buildDir, "compiledresources.apk");
            context.put("outApkFile", outApkFile.getAbsolutePath());

            File aaptKeepRules = new File(buildState.buildDir, "aapt-generated.keep");
            context.put("aaptKeepRules", aaptKeepRules.getAbsolutePath());
            boolean useR8 = R8Builder.isRequested(buildState.uploadDir);
            context.put("useR8", useR8);

            files.put("resourceIdsFile", resourceIdsFile);
            files.put("outApkFile", outApkFile);
            files.put("outJavaDirectory", outputJavaDirectory);
            files.put("aaptKeepRules", aaptKeepRules);

            executeCommand(platformConfig.aapt2linkCmd, context);
        } catch (IOException e) {
            throw new ExtenderException(e, "Linking Android resources");
        }

        return files;
    }

    // https://manpages.debian.org/jessie/aapt/aapt.1.en.html
    private File generateRJava(List<String> resourceDirectories, Map<String, Object> mergedAppContext) throws ExtenderException {
        File rJavaDir = new File(buildState.uploadDir, "_app/rjava");
        if (rJavaDir.exists()) {
            LOGGER.info("Using pre-existing R.java files");
            return rJavaDir;
        }

        LOGGER.info("Generating R.java files");

        // From 1.2.165
        rJavaDir = new File(buildState.buildDir, "rjava");
        try {
            Files.createDirectories(rJavaDir.toPath());
        } catch (IOException e) {
            throw new ExtenderException(e, "Failed to create " + rJavaDir.getAbsolutePath());
        }

        if (platformConfig.rjavaCmd == null) {
            LOGGER.info("No rjavaCmd found. Skipping");
            return rJavaDir;
        }

        Map<String, Object> context = createContext(mergedAppContext);
        if (mergedAppContext.containsKey("aaptExtraPackages")) {
            context.put("extraPackages", String.join(":", (List<String>)mergedAppContext.get("aaptExtraPackages")));
        }

        // Use the merged manifest
        File manifestFile = new File(buildState.buildDir, MANIFEST_ANDROID);
        context.put("manifestFile", manifestFile.getAbsolutePath());
        context.put("outputDirectory", rJavaDir.getAbsolutePath());
        context.put("resourceDirectories", resourceDirectories);

        executeCommand(platformConfig.rjavaCmd, context);

        return rJavaDir;
    }

    private File buildRJar(File rJavaDir) throws ExtenderException {
        try {
            // Collect all *.java files
            Collection<File> files = FileUtils.listFiles(rJavaDir, new RegexFileFilter(platformConfig.javaSourceRe), DirectoryFileFilter.DIRECTORY);

            if (!files.isEmpty()) {
                LOGGER.info("Building Android resources (R.java).");

                // Create temp directories
                File tmpDir = uniqueTmpFile("tmp", "rjava");

                // <tmpDir>/classes - Output folder for compiling R.java files into classes
                File classesDir = new File(tmpDir, "classes");
                Files.createDirectories(classesDir.toPath());

                // <tmpDir>/R.jar - Jar file containing all R.classes
                File outputJar = new File(tmpDir, "R.jar");

                // <tmpDir>/sources.txt - Text file listing all R.java source paths, used by javac command
                File sourcesListFile = new File(tmpDir, "sources.txt");

                // Write source paths to sources.txt
                StringBuilder sourcesList = new StringBuilder();
                for (File javaFile : files) {
                    sourcesList.append(javaFile.getAbsolutePath()).append('\n');
                }
                JobFiles.writeString(buildState.jobDir, sourcesListFile, sourcesList.toString(), Charset.defaultCharset());

                // Compile sources into class files
                Map<String, Object> context = createContext(mergedAppContext);
                context.put("classesDir", classesDir.getAbsolutePath());
                context.put("classPath", classesDir.getAbsolutePath());
                context.put("sourcesListFile", sourcesListFile.getAbsolutePath());
                executeCommand(ExtenderUtil.sanitizeJavacCmd(platformConfig.javacCmd), context);

                // Collect all classes into a Jar file
                context = createContext(mergedAppContext);
                context.put("outputJar", outputJar.getAbsolutePath());
                context.put("classesDir", classesDir.getAbsolutePath());
                executeCommand(platformConfig.jarCmd, context);

                return outputJar;
            }
        } catch (IOException e) {
            throw new ExtenderException(e, "Building Android resources (R.java)");
        }

        return null;
    }

    // Returns the compiled extension jar together with its R8 rules/protection context.
    private Map.Entry<File, R8Builder.ExtensionContext> buildJavaExtension(File manifest, Map<String, Object> manifestContext, File rJar) throws ExtenderException {
        try {
            // Collect all Java source files
            File extDir = manifest.getParentFile();
            File srcDir = new File(extDir, "src");
            Collection<File> javaSrcFiles = new ArrayList<>();
            if (srcDir.isDirectory()) {
                javaSrcFiles = FileUtils.listFiles(srcDir, null, true);
                javaSrcFiles = ExtenderUtil.filterFiles(javaSrcFiles, platformConfig.javaSourceRe);
            }

            List<String> extensionLibJars = getExtensionLibJars(extDir);
            extensionLibJars.addAll(getExtensionLocalAarJars(extDir));
            R8Builder.ExtensionContext r8Context = R8Builder.createExtensionContext(
                    extDir,
                    extensionLibJars,
                    platformConfig.r8RuleSourceRe);

            // Rules can apply to a base extension with no Java sources, and a jar-only
            // extension still needs a protection context when it has no rules.
            if (javaSrcFiles.size() == 0 && r8Context.ruleFiles.isEmpty() && extensionLibJars.size() == 0) {
                LOGGER.info("No Java sources. Skipping");
                return null;
            }

            LOGGER.info("Building Java sources with extension source {}", buildState.uploadDir);

            // Create temp working directory, which will include;
            // * classes/    - Output directory of javac compilation
            // * sources.txt - Text file with list of Java sources
            // * output.jar  - Resulting Jar file with all compiled Java classes
            // The temporary working directory should be removed when done.
            File tmpDir = uniqueTmpFile("tmp", "javac");

            if (javaSrcFiles.size() == 0) {
                // Preserve the context even when this extension has no compiled jar.
                File r8FakeJar = new File(tmpDir, R8Builder.RULES_WITHOUT_JAR);
                return new AbstractMap.SimpleEntry<File, R8Builder.ExtensionContext>(r8FakeJar, r8Context);
            }

            File classesDir = new File(tmpDir, "classes");
            Files.createDirectories(classesDir.toPath());

            File sourcesListFile = new File(tmpDir, "sources.txt");

            File outputJar = new File(tmpDir, "output.jar");

            // Add all Java file paths to the sources.txt file
            StringBuilder sourcesList = new StringBuilder();
            for (File javaSrc : javaSrcFiles) {
                sourcesList.append(javaSrc.getAbsolutePath()).append('\n');
            }
            JobFiles.writeString(buildState.jobDir, sourcesListFile, sourcesList.toString(), Charset.defaultCharset());

            // Compile sources into class files
            Map<String, Object> context = createContext(manifestContext);
            context.put("classesDir", classesDir.getAbsolutePath());
            String classPath = srcDir.getAbsolutePath() + ":" + classesDir.getAbsolutePath();
            if (rJar != null) {
                classPath += ":" + rJar.getAbsolutePath();
            }

            // We want to include all jars from all extensions to have the possibility
            // of creation base (core) extensions that contain only jars.
            // For example, firebase-core for firebase-analytics and firebase-push
            List<String> allLibJars = getAllExtensionsLibJars();
            for (String jarPath : allLibJars) {
                classPath += ":" + jarPath;
            }

            context.put("classPath", classPath);
            context.put("sourcesListFile", sourcesListFile.getAbsolutePath());
            executeCommand(ExtenderUtil.sanitizeJavacCmd(platformConfig.javacCmd), context);

            // Collect all classes into a Jar file
            context = createContext(manifestContext);
            context.put("outputJar", outputJar.getAbsolutePath());
            context.put("classesDir", classesDir.getAbsolutePath());
            executeCommand(platformConfig.jarCmd, context);

            return new AbstractMap.SimpleEntry<File, R8Builder.ExtensionContext>(outputJar, r8Context);

        } catch (IOException e) {
            throw new ExtenderException(e, "Building java extension");
        }
    }

    private Map<String, R8Builder.ExtensionContext> buildJava(File rJar) throws ExtenderException {
        Map<String, R8Builder.ExtensionContext> builtJars = new HashMap<>();

        if (rJar != null) {
            builtJars.put(rJar.getAbsolutePath(), null);
        }

        List<String> symbols = getSortedKeys(manifestConfigs.keySet());
        for (String extensionSymbol : symbols) {
            Map<String, Object> extensionContext = manifestConfigs.get(extensionSymbol);
            File extensionManifest = manifestFiles.get(extensionSymbol);

            Map.Entry<File, R8Builder.ExtensionContext> javaExtensionsEntry = buildJavaExtension(extensionManifest, extensionContext, rJar);
            if (javaExtensionsEntry != null) {
                builtJars.put(javaExtensionsEntry.getKey().getAbsolutePath(), javaExtensionsEntry.getValue());
            }
        }
        return builtJars;
    }

    // returns:
    //   all jar files from each extension, as well as the engine defined jar files
    private List<String> getAllJars(Map<String, R8Builder.ExtensionContext> extensionJarMap) throws ExtenderException {
        List<String> includeJars = ExtenderUtil.getStringList(mergedAppContext, "includeJars");
        List<String> excludeJars = ExtenderUtil.getStringList(mergedAppContext, "excludeJars");

        List<String> extensionJars = getAllExtensionsLibJars();

        extensionJars.addAll(R8Builder.getCompiledJars(extensionJarMap));

        Map<String, Object> context = createContext(mergedAppContext);
        List<String> allJars = ExtenderUtil.pruneItems( (List<String>)context.get("engineJars"), includeJars, excludeJars);
        allJars.addAll( ExtenderUtil.pruneItems( extensionJars, includeJars, excludeJars) );
        return allJars;
    }

    public void validateManifestPlatforms(ManifestConfiguration manifestConfig) throws ExtenderException {
        if (manifestConfig.platforms == null) {
            return;
        }

        Set<String> manifestPlatforms = new HashSet<>(manifestConfig.platforms.keySet());
        manifestPlatforms.removeAll(Arrays.asList(ALLOWED_MANIFEST_PLATFORMS));
        if (!manifestPlatforms.isEmpty()) {
            throw new ExtenderException(String.format("Extension %s contains invalid platform(s): %s. Allowed platforms: %s", manifestConfig.name, manifestPlatforms.toString(), Arrays.toString(ALLOWED_MANIFEST_PLATFORMS)));
        }
    }

    public static Map<String, Object> getManifestContext(String platform, ManifestConfiguration manifestConfig) throws ExtenderException {
        if (manifestConfig.platforms == null) {
            return new HashMap<>();
        }

        ManifestPlatformConfig manifestPlatformConfig = manifestConfig.platforms.get(platform);
        if (manifestPlatformConfig != null && manifestPlatformConfig.context != null) {
            return manifestPlatformConfig.context;
        }
        return new HashMap<>();
    }

    private File buildMainDexList(List<String> jars) throws ExtenderException {

        // Find the engine libraries (**/share/java/*.jar)
        List<String> mainListJars = ExtenderUtil.filterStrings(jars, ExtenderConst.ENGINE_JAR_RE);

        if (mainListJars.isEmpty()) {
            throw new ExtenderException("Regex failed to find any engine jars: " + ExtenderConst.ENGINE_JAR_RE);
        }

        List<String> mainClassNames = new ArrayList<String>();

        for (String jarFile : mainListJars) {
            try {
                List<String> entries = ZipUtils.getEntries(jarFile);
                Collections.sort(entries); // make comparisons easier

                mainClassNames.addAll( entries );
            } catch (IOException e) {
                throw new ExtenderException(e, "Failed to read the class names from " + jarFile);
            }
        }

        // Only keep the .class files
        mainClassNames = ExtenderUtil.filterStrings(mainClassNames, "(?:.*)\\.class$");

        File mainList = new File(buildState.buildDir, "main_dex_list.txt");

        // Create the main dex list in R8 keep-rule form. Additional info: https://github.com/defold/extender/issues/393
        List<String> keepRules = mainClassNames.stream()
                .map(classFile -> String.format("-keep class %s { *; }", classFile.replace("/", ".").replace(".class", "")))
                .collect(Collectors.toList());
        try {
            StringBuilder mainListContents = new StringBuilder();
            for (String rule : keepRules) {
                mainListContents.append(rule).append(System.lineSeparator());
            }
            JobFiles.writeString(buildState.jobDir, mainList, mainListContents.toString(), Charset.defaultCharset());
        } catch (IOException e) {
            throw new ExtenderException(e, "Failed to write to " + mainList.getAbsolutePath());
        }
        return mainList;
    }

    private File[] buildClassesDex(List<String> jars, File mainDexList) throws ExtenderException {
        LOGGER.info("Building classes.dex with extension source {}", buildState.uploadDir);

        // The empty list is also present for backwards compatability with older build.yml
        List<String> empty_list = new ArrayList<>();

        Map<String, Object> context = createContext(mergedAppContext);
        context.put("classes_dex_dir", buildState.buildDir.getAbsolutePath());
        context.put("jars", jars);
        context.put("engineJars", empty_list);
        context.put("mainDexList", mainDexList.getAbsolutePath());
        // Always bound, also for engines that don't send it, so that a build.yml referencing
        // '--min-api {{minAndroidSdkVersion}}' can never render the flag without its argument.
        context.put("minAndroidSdkVersion", buildState.getMinAndroidSdkVersion());

        // replace parameter name because '--main-dex-list' is deprecated and reported as error
        // we can't change command format for older version of engine so replace parameter here.
        // Remove when old versions won't be supported.
        platformConfig.dxCmd = platformConfig.dxCmd.replace("--main-dex-list", "--main-dex-rules");
        executeCommand(platformConfig.dxCmd, context);

        File[] classes = ExtenderUtil.listFilesMatching(buildState.buildDir, "^classes(|[0-9]+)\\.dex$");
        return classes;
    }

    private File buildWin32Resources(Map<String, Object> mergedAppContext) throws ExtenderException {
        Map<String, Object> context = createContext(mergedAppContext);
        File resourceFile = new File(buildState.buildDir, "dmengine.res");
        context.put("tgt", ExtenderUtil.getRelativePath(buildState.jobDir, resourceFile));

        String command = templateExecutor.execute(platformConfig.windresCmd, context);
        if (command.isEmpty()) {
            return null;
        }
        try {
            LOGGER.info("Creating .res file");
            processExecutor.execute(command);
        } catch (IOException | InterruptedException e) {
            throw new ExtenderException(e, processExecutor.getOutput());
        }

        return resourceFile;
    }

    private void loadManifests(ExtensionManifestValidator validator) throws IOException, ExtenderException {
        // Creates the contexts for each stage: extension and app
        //  extension context: merge(platform, variant, extension, app)
        //  app context:       merge(platform, variant, extensions, app)

        manifestConfigs = new HashMap<>();
        manifestFiles = new HashMap<>();

        Map<String, Object> debugContext = new HashMap<>();
        String debugSourcePath = buildState.getDebugSourcePath();
        if (debugSourcePath != null && !debugSourcePath.isEmpty()) {
            List<String> flags = new ArrayList<>(List.of(
                String.format("-fdebug-compilation-dir=%s", debugSourcePath),
                "-fdebug-prefix-map=upload=extensions",
                "-fdebug-prefix-map=build=generated"
            ));
            debugContext.put("flags", flags);
        }

        HashMap<String, ManifestConfiguration> _manifestConfigs = new HashMap<>();
        for (File manifest : this.manifests) {
            ManifestConfiguration manifestConfig = Extender.loadYaml(buildState.jobDir, manifest, ManifestConfiguration.class);

            if (manifestConfig == null) {
                throw new ExtenderException("Missing manifest file: " + manifest.getAbsolutePath());
            }
            SandboxedPath.validateName(manifestConfig.name);
            validateManifestPlatforms(manifestConfig);
            _manifestConfigs.put(manifestConfig.name, manifestConfig);
            manifestFiles.put(manifestConfig.name, manifest);
        }

        List<String> symbols = getSortedKeys(_manifestConfigs.keySet());
        for (String extensionSymbol : symbols) {
            File manifest = manifestFiles.get(extensionSymbol);
            String relativePath = ExtenderUtil.getRelativePath(buildState.uploadDir, manifest);

            ManifestConfiguration manifestConfig = _manifestConfigs.get(extensionSymbol);

            Map<String, Object> manifestContext = new HashMap<>();
            manifestContext = ExtenderUtil.mergeContexts(manifestContext, this.platformConfig.context);
            manifestContext = ExtenderUtil.mergeContexts(manifestContext, this.platformVariantConfig.context);

            for (String platformAlternative : ExtenderUtil.getPlatformAlternatives(buildState.fullPlatform)) {
                Map<String, Object> ctx = getManifestContext(platformAlternative, manifestConfig);
                validator.validate(relativePath, manifest.getParentFile(), ctx);
                ctx = validator.resolveManifestPaths(ctx, manifest.getParentFile(), buildState.jobDir);

                manifestContext = ExtenderUtil.mergeContexts(manifestContext, ctx);
            }

            manifestContext = ExtenderUtil.mergeContexts(manifestContext, this.platformAppConfig.context);

            // Apply any global settings to the context
            manifestContext.put("extension_name", manifestConfig.name);
            manifestContext.put("extension_name_upper", manifestConfig.name.toUpperCase());

            manifestContext = ExtenderUtil.mergeContexts(manifestContext, debugContext);

            manifestConfigs.put(extensionSymbol, manifestContext);
        }

        // Now create the app context
        mergedAppContext = new HashMap<>();
        mergedAppContext = ExtenderUtil.mergeContexts(mergedAppContext, this.platformConfig.context);
        mergedAppContext = ExtenderUtil.mergeContexts(mergedAppContext, this.platformVariantConfig.context);

        for (String extensionSymbol : symbols) {
            ManifestConfiguration manifestConfig = _manifestConfigs.get(extensionSymbol);
            for (String platformAlternative : ExtenderUtil.getPlatformAlternatives(buildState.fullPlatform)) {
                Map<String, Object> ctx = getManifestContext(platformAlternative, manifestConfig);
                ctx = validator.resolveManifestPaths(ctx, manifestFiles.get(extensionSymbol).getParentFile(), buildState.jobDir);
                mergedAppContext = ExtenderUtil.mergeContexts(mergedAppContext, ctx);
            }
        }
        // The final link context is a merge of the app manifest and the extension contexts
        mergedAppContext = ExtenderUtil.mergeContexts(mergedAppContext, this.platformAppConfig.context);

        // Since the defines variable is dependent on these
        // It's easier to add them here than to curate the context before sending it to each build function
        // (e.g. building java doesn't require the C++ defines)
        mergedAppContext.put("extension_name", "unknown");
        mergedAppContext.put("extension_name_upper", "UNKNOWN");

        mergedAppContext.put("dynamo_home", ExtenderUtil.getRelativePath(buildState.jobDir, buildState.sdk));
        mergedAppContext.put("platform", buildState.fullPlatform);
        mergedAppContext.put("host_platform", buildState.getHostPlatform());

        mergedAppContext = ExtenderUtil.mergeContexts(mergedAppContext, debugContext);
    }

    public Map<String, Object> getPlatformContext() {
        return this.platformConfig.context;
    }

    public Map<String, Object> getPlatformVariantContext() {
        return this.platformVariantConfig.context;
    }

    public Map<String, Object> getAppContext() {
        return this.platformVariantConfig.context;
    }

    public Map<String, Object> getMergedExtensionContext(String name) {
        return this.manifestConfigs.get(name);
    }

    public Map<String, Object> getMergedAppContext() {
        return this.mergedAppContext;
    }

    private List<String> getSortedKeys(Set<String> keyset) {
        String[] keys = keyset.toArray(new String[keyset.size()]);
        Arrays.sort(keys);
        return new ArrayList<String>(Arrays.asList(keys));
    }

    private boolean shouldBuildArtifact(String artifact) {
        List<String> artifacts = Arrays.asList(buildState.getBuildArtifacts().split(","));
        return artifacts.contains(artifact);
    }

    private boolean shouldBuildEngine() {
        return buildState.getBuildArtifacts().isEmpty() || shouldBuildArtifact("engine");
    }
    private boolean shouldBuildPlugins() {
        return shouldBuildArtifact("plugins");
    }
    private boolean shouldBuildLibrary() {
        return shouldBuildArtifact("library");
    }

    private List<File> buildLibraries() throws ExtenderException {
        System.out.printf("buildLibrary\n");

        if (!shouldBuildLibrary()) {
            return new ArrayList<>();
        }
        LOGGER.info("Building library for platform {} with extension source {}", buildState.fullPlatform, buildState.uploadDir);

        List<File> outputFiles = new ArrayList<>();
        try {
            List<String> symbols = getSortedKeys(manifestConfigs.keySet());
            for (String extensionSymbol : symbols) {
                Map<String, Object> extensionContext = manifestConfigs.get(extensionSymbol);
                File manifest = manifestFiles.get(extensionSymbol);

                // TODO: Thread this step
                outputFiles.addAll(buildLibrary(manifest, extensionContext));
            }

            metricsWriter.measureBuildTarget("library");
            return outputFiles;
        } catch (IOException | InterruptedException e) {
            throw new ExtenderException(e, processExecutor.getOutput());
        }
    }

    private List<File> buildEngine() throws ExtenderException {
        if (!shouldBuildEngine()) {
            return new ArrayList<>();
        }
        LOGGER.info("Building engine for platform {} with extension source {}", buildState.fullPlatform, buildState.uploadDir);

        List<File> outputFiles = new ArrayList<>();
        try {
            progressReporter.stage(BuildStage.COMPILING, "Building pods");
            outputFiles.addAll(buildPods());
            outputFiles.addAll(buildNativeDepsArtifacts());

            // An easy way to disable building an extension, is if the symbol name is
            // disabled at the .appmanifest level
            List<String> excludeSymbols = ExtenderUtil.getStringList(mergedAppContext, "excludeSymbols");

            // Not sure what the best way to do this is, but

            List<String> symbols = getSortedKeys(manifestConfigs.keySet());
            for (String extensionSymbol : symbols) {
                if (excludeSymbols.contains(extensionSymbol)) {
                    LOGGER.info("Skipping extension {} due to excludeSymbols in app manifest", extensionSymbol);
                    continue;
                }

                Map<String, Object> extensionContext = manifestConfigs.get(extensionSymbol);
                File manifest = manifestFiles.get(extensionSymbol);

                progressReporter.stage(BuildStage.COMPILING, extensionSymbol);
                // TODO: Thread this step
                outputFiles.addAll(buildExtension(manifest, extensionContext));
            }

            File resourceFile = null;
            if (buildState.fullPlatform.endsWith("win32")) {
                resourceFile = buildWin32Resources(mergedAppContext);
            }

            Map<String, Object> nativeDepsContext = new HashMap<>();
            if (!resolvedNativeDeps.isEmpty()) {
                nativeDepsContext.put("frameworks", collectDepFrameworks());
                nativeDepsContext.put("weakFrameworks", collectDepWeakFrameworks());
                nativeDepsContext.put("libs", collectDepStaticLibraries());
                nativeDepsContext.put("linkFlags", collectDepLinkFlags());
                putDepMinVersion(nativeDepsContext);
            }
            Map<String, Object> mergedAppContextWithPods = ExtenderUtil.mergeContexts(mergedAppContext, nativeDepsContext);
            mergedAppContextWithPods.put("linkFlags", ExtenderUtil.removeDuplicateRpaths(ExtenderUtil.getStringList(mergedAppContextWithPods, "linkFlags")));

            progressReporter.stage(BuildStage.LINKING, "Linking engine");
            outputFiles.addAll(linkEngine(symbols, mergedAppContextWithPods, resourceFile));

            metricsWriter.measureBuildTarget("engine");
            return outputFiles;
        } catch (IOException | InterruptedException e) {
            throw new ExtenderException(e, processExecutor.getOutput());
        }
    }

    private boolean isDesktopPlatform(String platform) {
        return platform.contains("osx")
            || platform.contains("linux")
            || platform.contains("win32");
    }

    // Supported from 1.2.186
    private List<File> buildPipelinePlugin() throws ExtenderException {

        if (!isDesktopPlatform(buildState.fullPlatform)) {
            return new ArrayList<>();
        }
        if (!shouldBuildPlugins()) {
            return new ArrayList<>();
        }
        if (platformConfig.writeShLibPattern == null) {
            throw new ExtenderException("Trying to build plugins with an old sdk");
        }

        LOGGER.info("Building pipeline plugin for platform {} with extension source {}", buildState.fullPlatform, buildState.uploadDir);

        try {
            List<File> output = new ArrayList<>();

            List<String> symbols = getSortedKeys(manifestConfigs.keySet());
            for (String extensionSymbol : symbols) {
                Map<String, Object> extensionContext = manifestConfigs.get(extensionSymbol);
                File manifest = manifestFiles.get(extensionSymbol);

                List<File> pluginOutput = buildPipelineExtension(manifest, extensionContext);
                output.addAll(pluginOutput);
            }
            metricsWriter.measureBuildTarget("plugins");
            return output;
        } catch (IOException | InterruptedException e) {
            throw new ExtenderException(e, processExecutor.getOutput());
        }
    }

    /**
     * The directory a copy from {@code source} must stay inside: the shared Gradle cache for the
     * artifacts Gradle exploded there, the job directory for everything else. Every Gradle resolve
     * can write to that cache, so it is checked as a root of its own, never trusted as a way out.
     */
    private File copyRootFor(File source) {
        if (gradleCacheDir != null) {
            Path cache = gradleCacheDir.toPath().toAbsolutePath().normalize();
            if (source.toPath().toAbsolutePath().normalize().startsWith(cache)) {
                return gradleCacheDir;
            }
        }
        return buildState.jobDir;
    }

    private List<File> copyAndroidJniFolders() throws ExtenderException {
        List<File> jniFolders = getAndroidJniFolders();
        if (jniFolders.isEmpty()) {
            return new ArrayList<>();
        }
        File targetDir = new File(buildState.buildDir, "jni");

        try {
            for (File jni : jniFolders) {
                JobFiles.copyDirectory(buildState.jobDir, copyRootFor(jni), jni, targetDir, null);
            }
        } catch (IOException e) {
            throw new ExtenderException(e, "Failed to copy android JNIs");
        }
        return FileUtils.listFiles(targetDir, null, true).stream()
                                                      .collect(Collectors.toList());
    }

    private List<File> copyAndroidAssetFolders() throws ExtenderException {
        List<File> assets = getAndroidAssetsFolders();
        if (assets.isEmpty()) {
            return new ArrayList<>();
        }
        File targetDir = new File(buildState.buildDir, "assets");

        try {
            for (File a : assets) {
                JobFiles.copyDirectory(buildState.jobDir, copyRootFor(a), a, targetDir, null);
            }
        } catch (IOException e) {
            throw new ExtenderException(e, "Failed to copy android assets");
        }
        return FileUtils.listFiles(targetDir, null, true).stream()
                                                      .collect(Collectors.toList());
    }

    private List<File> copyAndroidResourceFolders(List<String> androidResourceFolders) throws ExtenderException {
        if (androidResourceFolders.isEmpty()) {
            return new ArrayList<>();
        }
        File packagesDir = new File(buildState.buildDir, "packages");

        List<String> packagesList = new ArrayList<>();

        try {
            Files.createDirectories(packagesDir.toPath());
            List<String> packageNames = getReturnedResourcePackageNames(
                    androidResourceFolders,
                    androidPackageResourceNames);
            for (int index = 0; index < androidResourceFolders.size(); index++) {
                String androidResourceFolder = androidResourceFolders.get(index);
                File packageResourceDir = new File(androidResourceFolder);
                String packageName = packageNames.get(index);
                File targetDir = new File(packagesDir, packageName + "/res");
                JobFiles.copyDirectory(buildState.jobDir, copyRootFor(packageResourceDir), packageResourceDir, targetDir, null);

                String relativePath = ExtenderUtil.getRelativePath(packagesDir, targetDir);
                packagesList.add(relativePath);
            }

            StringBuilder packagesTxt = new StringBuilder();
            for (String line : packagesList) {
                packagesTxt.append(line).append(System.lineSeparator());
            }
            JobFiles.writeString(buildState.jobDir, new File(packagesDir, "packages.txt"), packagesTxt.toString(),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new ExtenderException(e, "Failed to copy android resources");
        }
        return FileUtils.listFiles(packagesDir, null, true).stream()
                                                      .collect(Collectors.toList());
    }


    Set<File> copyMetaInformationFiles(List<String> allJars) {
        Set<File> result = new HashSet<>();
        for (String jarPath : allJars) {
            try (ZipFile jarFile = new ZipFile(jarPath)) {
                Enumeration<? extends ZipEntry> entries = jarFile.entries();

                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();

                    // Check if the entry is part of the target folder
                    if (ExtenderUtil.isMetaInfEntryValuable(entry)) {
                        // Extract the file
                        LOGGER.info(String.format("Extracting file: %s", entry.getName()));
                        result.add(ExtenderUtil.extractFile(buildState.jobDir, jarFile, entry, buildState.buildDir));
                    }
                }
            } catch (IOException exc) {
                LOGGER.error("Error extracting META-INF file", exc);
            }
        }
        return result;
    }

    // get extra packages (for aapt2) from the 'package' attribute in the AndroidManifest
    // of the android dependencies. only get extra packages from aar dependencies which
    // have a res folder
    private List<String> getExtraPackagesFromAndroidPackages() throws ExtenderException {
        Set<String> extraPackages = new HashSet<String>();
        try {
            for (File f : androidPackages) {
                if (f.isDirectory()) {
                    File res = new File(f, "res");
                    File androidManifest = new File(f, "AndroidManifest.xml");
                    if (res.exists() && androidManifest.exists()) {
                        String am = FileUtils.readFileToString(androidManifest, Charset.defaultCharset());
                        Pattern p = Pattern.compile(".*package=\"(.*?)\".*", Pattern.MULTILINE | Pattern.DOTALL);
                        Matcher m = p.matcher(am);
                        if (m.matches()) {
                            String packageName = m.group(1);
                            extraPackages.add(packageName);
                        }
                    }
                }
            }
        }
        catch (IOException e) {
            throw new ExtenderException(e, "Failed to get android packages");
        }
        return new ArrayList<String>(extraPackages);
    }

    private List<File> buildAndroid(String platform) throws ExtenderException {
        LOGGER.info("Building Android specific code");

        List<File> outputFiles = new ArrayList<>();

        final List<String> androidResourceFolders = getAndroidResourceFolders(platform);

        File rJavaDir = null;
        File aaptKeepRules = null;
        File compiledResources = null;
        // 1.2.174
        if (platformConfig.aapt2compileCmd != null) {
            // compile and link all of the resource files
            // we get the compiled resources and some additional data in an apk which we pass back to the client
            // we also get a mapping of resources to resource ids which is useful for debugging
            // we finally also get one or more R.java files which we use in the next step when compiling all java files
            File compiledResourcesDir = compileAndroidResources(androidResourceFolders, mergedAppContext);
            Map<String, File> files = linkAndroidResources(compiledResourcesDir, mergedAppContext);
            compiledResources = files.get("outApkFile");
            outputFiles.add(files.get("resourceIdsFile"));
            rJavaDir = files.get("outJavaDirectory");
            aaptKeepRules = files.get("aaptKeepRules");
        }
        else {
            rJavaDir = generateRJava(androidResourceFolders, mergedAppContext);
        }

        // take the generated R.java files and compile them to jar files
        File rJar = buildRJar(rJavaDir);

        Map<String, R8Builder.ExtensionContext> extensionJarMap = buildJava(rJar);
        List<String> allJars = getAllJars(extensionJarMap);
        R8Builder r8Builder = new R8Builder(
                buildState.uploadDir,
                buildState.buildDir,
                platformConfig,
                androidPackages,
                createContext(mergedAppContext),
                buildState.getMinAndroidSdkVersion(),
                r8Configuration,
                templateExecutor,
                (command, commandContext) -> executeCommandLine(command));
        R8Builder.BuildOutput r8Output = r8Builder.build(
                allJars,
                extensionJarMap,
                aaptKeepRules,
                compiledResources);
        if (r8Output != null) {
            compiledResources = r8Output.compiledResources;
            outputFiles.addAll(Arrays.asList(r8Output.dexFiles));
            outputFiles.add(r8Output.mappingFile);
            outputFiles.addAll(Arrays.asList(r8Output.metaInformationFiles));
        } else {
            File mainDexList = buildMainDexList(allJars);
            File[] classesDex = buildClassesDex(allJars, mainDexList);
            if (classesDex.length > 0) {
                outputFiles.addAll(Arrays.asList(classesDex));
            }
        }

        if (compiledResources != null) {
            outputFiles.add(compiledResources);
        }
        outputFiles.addAll(copyAndroidResourceFolders(androidResourceFolders));
        outputFiles.addAll(copyAndroidAssetFolders());
        outputFiles.addAll(copyAndroidJniFolders());

        if (r8Output == null) {
            outputFiles.addAll(copyMetaInformationFiles(allJars));
        }

        return outputFiles;
    }

    private List<File> buildApple(String platform) throws ExtenderException {
        LOGGER.info("Building Apple specific code");
        List<File> outputFiles = new ArrayList<>();

        File resourceDirectory = new File(buildState.buildDir, "resources");
        List<File> resources = ExtenderUtil.listFiles(resourceDirectory, ".*");
        outputFiles.addAll(resources);

        List<File> privacyManifests = new ArrayList<>();
        privacyManifests.addAll(ExtenderUtil.listFilesMatchingRecursive(buildState.uploadDir, "PrivacyInfo.xcprivacy"));
        // no need to deal with PrivacyInfo manifests from pods because they will be packed into resource bundle
        // but that functionality saved for the backward compatability with older engine's versions (before 1.10.12)
        privacyManifests.addAll(collectDepPrivacyManifests());

        // do nothing if there are no privacy manifests
        if (privacyManifests.isEmpty()) {
            return outputFiles;
        }
        // use the first privacy manifests as-is if it is the only one
        if (privacyManifests.size() == 1) {
            File targetFile = new File(buildState.buildDir, "PrivacyInfo.xcprivacy");
            try {
                JobFiles.copyFile(buildState.jobDir, privacyManifests.get(0), targetFile);
                outputFiles.add(targetFile);
            } catch (IOException exc) {
                LOGGER.warn("Can't copy PrivacyInfo.xcprivacy to build folder", exc);
            }
            return outputFiles;
        }

        // use the first privacy manifest as the base and merge the rest into
        // it (and save it as a new final 'PrivacyInfo.xcprivacy' file)
        File mainManifest = privacyManifests.remove(0);
        File targetManifest = new File(buildState.buildDir, "PrivacyInfo.xcprivacy");
        outputFiles.add(targetManifest);

        // Merge the files
        Map<String, Object> context = createContext(mergedAppContext);
        context.put("mainManifest", mainManifest.getAbsolutePath());
        context.put("target", targetManifest.getAbsolutePath());
        context.put("platform", getBasePlatform(platform));
        context.put("libraries", privacyManifests);

        executeCommand(platformConfig.manifestMergeCmd, context);

        return outputFiles;
    }

    private String getBasePlatform(String platform) {
        String[] platformParts = platform.split("-");
        return platformParts[1];
    }

    // Called for each platform, to merge the manifests into one
    private List<File> buildManifests(String platform) throws ExtenderException {
        List<File> out = new ArrayList<>();

        // prior to 1.2.165
        if (platformConfig.manifestMergeCmd == null) {
            LOGGER.info("Manifest merging not supported by this sdk");
            return out;
        }

        String platformName = getBasePlatform(platform);
        String manifestName = this.platformConfig.manifestName;

        if (manifestName == null) {
            LOGGER.info("No manifest base name!");
            return out;
        }

        // The merged output will end up here
        File targetManifest = new File(buildState.buildDir, manifestName);
        out.add(targetManifest);

        File mainManifest = new File(buildState.uploadDir, manifestName);

        // Make sure they're in the "<extension>/manifests/<platform>/<manifest name>"
        List<File> allManifests = new ArrayList<>();
        for (File dir : getExtensionFolders()) {
            File manifest = new File(dir, String.format("manifests/%s/%s", platformName, manifestName));
            if (manifest.exists()) {
                allManifests.add(manifest);
            }
        }

        // Add all dependency manifest files
        if (androidPackages != null) {
            for (File dependencyDir : androidPackages) {
                File manifest = new File(dependencyDir, manifestName);
                if (manifest.exists()) {
                    allManifests.add(manifest);
                }
            }
        }

        // no need to merge a single file
        if (allManifests.isEmpty()) {
            if (!mainManifest.exists()) {
                return out;
            }

            LOGGER.info("Copying manifest");
            try {
                JobFiles.copyFile(buildState.jobDir, mainManifest, targetManifest);
            } catch (IOException e) {
                throw new ExtenderException(e, String.format("Failed to copy manifest %s to %s", mainManifest.getAbsolutePath(), targetManifest.getAbsolutePath()));
            }
        } else {
            LOGGER.info("Merging manifests");

            // Merge the files
            Map<String, Object> context = createContext(mergedAppContext);
            context.put("mainManifest", mainManifest.getAbsolutePath());
            context.put("target", targetManifest.getAbsolutePath());

            context.put("platform", platformName);

            List<String> libraries = allManifests.stream()
                                                 .map(File::getAbsolutePath)
                                                 .collect(Collectors.toList());
            context.put("libraries", libraries);

            executeCommand(platformConfig.manifestMergeCmd, context);
        }
        return out;
    }

    String getLog() {
        return processExecutor.getOutput();
    }

    File writeLog() {
        File logFile = new File(buildState.buildDir, "log.txt");
        try {
            LOGGER.info("Writing log file");
            processExecutor.writeLog(buildState.jobDir, logFile);
        } catch (IOException e) {
            LOGGER.error(Markers.SERVER_ERROR, "Failed to write log file to {}", logFile.getAbsolutePath());
        }
        return logFile;
    }

    void resolve(GradleService gradleService) throws ExtenderException {
        try {
            for (GradleArtifact artifact : gradleService.resolveDependencies(
                    this.buildState,
                    this.platformConfig.context,
                    outputFiles)) {
                androidPackages.add(artifact.getFile());
                if (artifact.getResourcePackageName() != null) {
                    androidPackageResourceNames.put(
                            artifact.getFile().getCanonicalFile(),
                            artifact.getResourcePackageName());
                }
            }
            // the exploded artifacts stay in the Gradle cache, where the manifest merge, javac
            // and the packaging steps read them from inside the toolchain sandbox
            File gradleHome = gradleService.getGradleHome();
            if (gradleHome != null) {
                gradleCacheDir = gradleHome;
                processExecutor.setPolicy(processExecutor.getPolicy()
                        .withReadOnlyPaths(List.of(gradleHome.getAbsolutePath())));
            }
        }
        catch (IOException e) {
            throw new ExtenderException(e, "Failed to resolve Gradle dependencies. " + e.getMessage());
        }
    }

    // Unpack the .aar files shipped inside the extensions into the same exploded layout that the
    // Gradle service produces, so that their classes.jar, libs/, res/, assets/, jni/ and
    // AndroidManifest.xml are consumed just like AGP's exploded Maven dependencies.
    void resolveLocalAars() throws ExtenderException {
        File aarsDir = new File(buildState.buildDir, "local_aars");

        for (File extDir : this.extDirs) {
            for (String path : getExtensionLibAars(extDir)) {
                File aar = new File(path);
                // The name must be unique among all local packages. Keeping the .aar suffix also
                // makes retained debug jobs easy to inspect; consumers identify packages by layout.
                File unpacked = SandboxedPath.resolve(aarsDir, extDir.getName() + "-" + aar.getName());
                if (unpacked.exists()) {
                    // the same .aar was found in both lib/android and lib/<arch>-android
                    continue;
                }

                LOGGER.info("Unpacking local Android archive {}", aar.getName());
                try (InputStream is = new FileInputStream(aar)) {
                    ZipUtils.unzip(is, unpacked.toPath());
                }
                catch (IOException e) {
                    throw new ExtenderException(e, "Failed to unpack .aar file: " + aar.getName());
                }
                androidPackages.add(unpacked);
            }
        }
    }

    private List<String> collectDepFrameworks() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getFrameworks());
        }
        return result;
    }

    private Set<String> collectDepBuiltFrameworks() {
        Set<String> result = new HashSet<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getBuiltFrameworks());
        }
        return result;
    }

    private List<String> collectDepFrameworkSearchPaths() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getFrameworksSearchPaths());
        }
        return result;
    }

    private List<String> collectDepStaticLibraries() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getStaticLibraries());
        }
        return result;
    }

    private List<String> collectDepLibrarySearchPaths() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getLibrarySearchPaths());
        }
        return result;
    }

    private List<String> collectDepWeakFrameworks() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getWeakFrameworks());
        }
        return result;
    }

    private List<String> collectDepLinkFlags() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getLinkFlags());
        }
        return result;
    }

    private List<String> collectDepAdditionalIncludePaths() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getAdditionalIncludePaths());
        }
        return result;
    }

    private List<String> collectDepSwiftModuleMaps() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getSwiftModuleMaps());
        }
        return result;
    }

    private List<String> collectDepSwiftIncludePaths() {
        List<String> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getSwiftIncludePaths());
        }
        return result;
    }

    private List<File> collectDepPrivacyManifests() {
        List<File> result = new ArrayList<>();
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            result.addAll(deps.getPrivacyManifests());
        }
        return result;
    }

    private void putDepMinVersion(Map<String, Object> context) throws ExtenderException {
        String minVersion = maxDepMinVersion(null);
        if (minVersion != null) {
            context.put("osMinVersion", minVersion);
            context.put("env.IOS_VERSION_MIN", minVersion);
        }
    }

    private String maxDepMinVersion(String fallback) throws ExtenderException {
        String result = fallback;
        for (ResolvedNativeDeps deps : resolvedNativeDeps) {
            String minVersion = deps.getPlatformMinVersion();
            if (minVersion == null) {
                continue;
            }
            if (result == null || VersionUtil.compareVersions(minVersion, result) > 0) {
                result = minVersion;
            }
        }
        return result;
    }

    void resolve(CocoaPodsService cocoaPodsService) throws ExtenderException {
        if (cocoaPodsService == null) {
            LOGGER.warn("CocoaPods service is not available, skipping CocoaPods dependency resolution");
            return;
        }
        try {
            resolvedPods = cocoaPodsService.resolveDependencies(platformConfig, buildState);
        }
        catch (IOException e) {
            throw new ExtenderException(e, "Failed to resolve CocoaPod dependencies. " + e.getMessage());
        }
        if (resolvedPods != null) {
            resolvedNativeDeps.add(resolvedPods);
        }
    }

    void resolve(SwiftPackageManagerService swiftPackageManagerService) throws ExtenderException {
        if (swiftPackageManagerService == null) {
            LOGGER.info("SPM service is not available, skipping Swift package dependency resolution");
            return;
        }
        try {
            ResolvedPackages resolvedPackages = swiftPackageManagerService.resolveDependencies(platformConfig, buildState);
            if (resolvedPackages != null) {
                resolvedNativeDeps.add(resolvedPackages);
                // the link step runs in the toolchain sandbox, which only sees the platformsdk
                // toolchain; the package products auto-link Xcode's Swift runtime archives
                processExecutor.setPolicy(processExecutor.getPolicy()
                        .withReadOnlyPaths(resolvedPackages.getSandboxReadOnlyPaths()));
            }
        }
        catch (IOException e) {
            throw new ExtenderException(e, "Failed to resolve Swift package dependencies. " + e.getMessage());
        }
    }

    void build() throws ExtenderException {
        progressReporter.stage(BuildStage.MANIFESTS, "Building manifests");
        outputFiles.addAll(buildManifests(buildState.fullPlatform));

        if (shouldBuildLibrary())
        {
            progressReporter.stage(BuildStage.COMPILING, "Building libraries");
            outputFiles.addAll(buildLibraries());
        }
        else
        {
            // TODO: Thread this step
            if (ExtenderUtil.isAndroidTarget(buildState.fullPlatform)) {
                progressReporter.stage(BuildStage.PLATFORM, "Building Android resources and code");
                outputFiles.addAll(buildAndroid(buildState.fullPlatform));
            }
            else if (ExtenderUtil.isAppleTarget(buildState.fullPlatform)) {
                progressReporter.stage(BuildStage.PLATFORM, "Building Apple platform files");
                outputFiles.addAll(buildApple(buildState.fullPlatform));
            }

            outputFiles.addAll(buildEngine());
        }
        outputFiles.addAll(buildPipelinePlugin());
        File log = writeLog();
        if (log.exists()) {
            outputFiles.add(log);
        }
    }

    List<File> getOutputFiles() {
        return outputFiles;
    }

    /** Ends the job's sandbox session; nothing its commands started is left running afterwards. */
    void close() {
        processExecutor.close();
    }
}
