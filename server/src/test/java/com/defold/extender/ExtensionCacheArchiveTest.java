package com.defold.extender;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

import com.defold.extender.cache.ExtensionCompileCache;
import com.defold.extender.metrics.MetricsWriter;
import com.defold.extender.process.ProcessSandbox;
import com.defold.extender.process.SandboxConfiguration;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * What whole builds publish in the native extension cache and restore from it, with a real compiler
 * and archiver. The Android builds use an installed NDK; the Web builds use the host's clang++ and
 * an archiver behind em++ and emar scripts, which compile the extensions and only pretend to link.
 */
@Isolated("one test installs the process-wide sandbox")
public class ExtensionCacheArchiveTest {

    private static final File FIXTURE_SDK = new File("test-data/sdk/a/defoldsdk");
    private static final String SDK_VERSION = "0123456789012345678901234567890123456789";
    private static final long PROBE = 60000;
    private static final long NO_PROBE = 0;

    @TempDir
    Path temporary;

    private Path root;
    private Path tools;
    private Path cacheDirectory;
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @BeforeEach
    void createTools() throws IOException {
        root = temporary.toRealPath();
        tools = Files.createDirectories(root.resolve("tools"));
        cacheDirectory = root.resolve("cache");
        Files.createFile(root.resolve("emscripten.config"));
    }

    private static List<Path> ndkBinDirectories() throws IOException {
        List<Path> ndks = new ArrayList<>();
        for (String name : List.of("ANDROID_NDK_HOME", "ANDROID_NDK_ROOT")) {
            if (System.getenv(name) != null) {
                ndks.add(Path.of(System.getenv(name)));
            }
        }
        String home = System.getProperty("user.home");
        for (Path installed : List.of(Path.of(home, "Library/Android/sdk/ndk"), Path.of(home, "Android/Sdk/ndk"))) {
            if (Files.isDirectory(installed)) {
                try (Stream<Path> versions = Files.list(installed)) {
                    ndks.addAll(versions.toList());
                }
            }
        }
        List<Path> result = new ArrayList<>();
        for (Path ndk : ndks) {
            Path hosts = ndk.resolve("toolchains/llvm/prebuilt");
            if (Files.isDirectory(hosts)) {
                try (Stream<Path> bins = Files.list(hosts)) {
                    result.addAll(bins.map(host -> host.resolve("bin"))
                            .filter(bin -> Files.isExecutable(bin.resolve("llvm-ar"))
                                    && Files.isExecutable(bin.resolve("aarch64-linux-android21-clang++")))
                            .toList());
                }
            }
        }
        return result;
    }

    private static Path findTool(String name) throws IOException {
        List<Path> directories = new ArrayList<>();
        for (String directory : System.getenv("PATH").split(File.pathSeparator)) {
            directories.add(Path.of(directory));
        }
        directories.add(Path.of("/opt/homebrew/opt/llvm/bin"));
        directories.addAll(ndkBinDirectories());
        Path tool = directories.stream().map(directory -> directory.resolve(name)).filter(Files::isExecutable)
                .findFirst().orElse(null);
        assumeTrue(tool != null, name + " is not installed");
        return tool;
    }

    private void script(String name, String... lines) throws IOException {
        Path script = Files.writeString(tools.resolve(name), "#!/bin/sh\n" + String.join("\n", lines) + "\n");
        assertTrue(script.toFile().setExecutable(true));
    }

    /** One platform's tools and settings; the job's own commands run through them. */
    private record Target(String platform, long probeTimeout, Map<String, String> env, String compiler, String archiver) {}

    private Target web(String archiver, long probeTimeout) throws IOException {
        String compiler = findTool("clang++").toString();
        String ar = findTool(archiver).toString();
        script("em++",
                "if [ -f before-compile.sh ]; then . ./before-compile.sh; fi",
                "extension=; skip=; count=$#",
                "while [ $count -gt 0 ]; do",
                "  argument=$1; shift; count=$((count - 1))",
                "  if [ -n \"$skip\" ]; then skip=; continue; fi",
                "  case \"$argument\" in -s) skip=1; continue;; upload/*) extension=1;; esac",
                "  set -- \"$@\" \"$argument\"",
                "done",
                "if [ -z \"$extension\" ]; then touch build/dmengine.js; exit; fi",
                "exec " + compiler + " -isysroot " + tools + " \"$@\"");
        script("emar", "exec " + ar + " \"$@\"");
        Map<String, String> env = ExtenderTest.createEnv();
        env.put("EMSCRIPTEN_CACHE_3_1_65", root.resolve("emscripten-cache").toString());
        env.put("EMSCRIPTEN_CONFIG_3_1_65", root.resolve("emscripten.config").toString());
        env.put("EMSCRIPTEN_PYTHON_3_1_65", "python3");
        env.put("EMSCRIPTEN_PATH_3_1_65", tools.toString());
        env.put("EMSCRIPTEN_HOME_3_1_65", tools.toString());
        env.put("EMSCRIPTEN_BIN_3_1_65", tools.toString());
        return new Target("wasm-web", probeTimeout, env, compiler, ar);
    }

    private Target android(long probeTimeout) throws IOException {
        List<Path> ndks = ndkBinDirectories();
        assumeTrue(!ndks.isEmpty(), "No Android NDK is installed");
        Path bin = ndks.getFirst();
        Map<String, String> env = ExtenderTest.createAndroidEnv();
        env.put("ANDROID_NDK_BIN_PATH", bin.toString());
        env.put("ANDROID_NDK_SYSROOT", bin.resolveSibling("sysroot").toString());
        return new Target("arm64-android", probeTimeout, env, bin.resolve("aarch64-linux-android21-clang++").toString(),
                bin.resolve("llvm-ar").toString());
    }

    private Target target(String platform, String archiver, long probeTimeout) throws IOException {
        return platform.equals("arm64-android") ? android(probeTimeout) : web(archiver, probeTimeout);
    }

    private Path job(Target target, String name, String... extensions) throws IOException {
        Path job = Files.createDirectories(root.resolve(name));
        Files.createDirectories(job.resolve("build"));
        for (String extension : extensions) {
            Path source = Files.createDirectories(job.resolve("upload").resolve(extension).resolve("src"));
            Files.writeString(source.resolveSibling("ext.manifest"), "name: " + extension + "\n");
            Files.writeString(source.resolve(extension + "_extension.cpp"), "int " + extension + "_function() { return 1; }\n");
        }
        if (target.platform().equals("arm64-android")) {
            // only the native library: the Android resources and classes need the rest of the Android SDK
            Files.writeString(job.resolve("upload/app.manifest"), "context:\n    buildArtifacts: library\n");
        }
        return job;
    }

    private String build(Target target, Path job, Path cacheDirectory) throws Exception {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("extender.extension-cache.platforms." + target.platform(), "true");
        Extender extender = new Extender.Builder()
                .setPlatform(target.platform())
                .setSdk(FIXTURE_SDK)
                .setJobDirectory(job.toFile())
                .setUploadDirectory(job.resolve("upload").toFile())
                .setBuildDirectory(job.resolve("build").toFile())
                .setEnv(target.env())
                .setMetricsWriter(new MetricsWriter(registry))
                .setExtensionCompileCache(new ExtensionCompileCache(registry, cacheDirectory.toString(), "toolchain", 1 << 30, 168,
                        target.probeTimeout(), environment), SDK_VERSION)
                .build();
        extender.build();
        return extender.getLog();
    }

    private String build(Target target, Path job) throws Exception {
        return build(target, job, cacheDirectory);
    }

    private static List<Path> files(Path directory, String suffix) throws IOException {
        if (!Files.exists(directory)) {
            return List.of();
        }
        try (Stream<Path> files = Files.walk(directory)) {
            return files.filter(path -> path.getFileName().toString().endsWith(suffix)).sorted().toList();
        }
    }

    private static Path only(List<Path> files) {
        assertEquals(1, files.size(), files.toString());
        return files.getFirst();
    }

    private static String run(Path directory, String... command) throws IOException, InterruptedException {
        Process process = new ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }

    private List<String> members(Target target, Path archive) throws IOException, InterruptedException {
        return run(root, target.archiver(), "t", archive.toString()).lines()
                .filter(name -> !name.startsWith("__.SYMDEF")).toList();
    }

    private static boolean contains(Path archive, String symbol) throws IOException {
        return Files.readString(archive, StandardCharsets.ISO_8859_1).contains(symbol);
    }

    private Path compile(Target target, String function) throws IOException, InterruptedException {
        Path source = Files.writeString(root.resolve(function + ".cpp"), "int " + function + "() { return 2; }\n");
        Path object = root.resolve(function + ".o");
        run(root, target.compiler(), "-c", source.toString(), "-o", object.toString());
        return object;
    }

    /** Builds the same upload with a cache of its own, to learn the names of the build's files. */
    private Path reference(Target target, String... extensions) throws Exception {
        Path job = job(target, "reference", extensions);
        build(target, job, root.resolve("reference-cache"));
        return job.resolve("build");
    }

    private void assertHonestEntry(Target target, Path reference) throws Exception {
        Path object = only(files(reference, ".cpp_0.o"));
        Path entry = only(files(cacheDirectory, ".a"));
        assertTrue(contains(entry, "first_function"));

        Path second = job(target, "second", "first");
        String log = build(target, second);
        assertTrue(log.contains("Native extension cache: first direct hit"), log);
        Path restored = only(files(second.resolve("build"), ".a"));
        assertEquals(List.of(object.getFileName().toString()), members(target, restored));
        byte[] archive = Files.readAllBytes(restored);
        assertArrayEquals(archive, Arrays.copyOf(Files.readAllBytes(entry), archive.length));
    }

    @ParameterizedTest
    @CsvSource({"arm64-android, llvm-ar, " + PROBE, "arm64-android, llvm-ar, " + NO_PROBE, "wasm-web, ar, " + PROBE,
            "wasm-web, llvm-ar, " + PROBE, "wasm-web, ar, " + NO_PROBE, "wasm-web, llvm-ar, " + NO_PROBE})
    public void aBuiltArchiveIsStoredAndRestored(String platform, String archiver, long probeTimeout) throws Exception {
        Target target = target(platform, archiver, probeTimeout);
        Path reference = reference(target, "first");
        String log = build(target, job(target, "job", "first"));
        assertTrue(log.contains("Native extension cache: first compiled"), log);
        assertHonestEntry(target, reference);
    }

    @ParameterizedTest
    @CsvSource({"arm64-android, llvm-ar, " + PROBE, "arm64-android, llvm-ar, " + NO_PROBE, "wasm-web, ar, " + PROBE,
            "wasm-web, llvm-ar, " + PROBE, "wasm-web, ar, " + NO_PROBE, "wasm-web, llvm-ar, " + NO_PROBE})
    public void anArchiveLeftAtTheOutputPathIsNotStored(String platform, String archiver, long probeTimeout) throws Exception {
        Target target = target(platform, archiver, probeTimeout);
        Path reference = reference(target, "first");
        Path job = job(target, "job", "first");
        Path archive = job.resolve("build").resolve(only(files(reference, ".a")).getFileName());
        run(root, target.archiver(), "rcs", archive.toString(), compile(target, "leftover").toString());

        build(target, job);

        assertFalse(contains(only(files(cacheDirectory, ".a")), "leftover"));
        assertFalse(contains(archive, "leftover"));
        assertHonestEntry(target, reference);
    }

    @ParameterizedTest
    @CsvSource({"arm64-android, llvm-ar, " + PROBE, "arm64-android, llvm-ar, " + NO_PROBE, "wasm-web, ar, " + PROBE,
            "wasm-web, llvm-ar, " + PROBE, "wasm-web, ar, " + NO_PROBE, "wasm-web, llvm-ar, " + NO_PROBE})
    public void aLinkLeftAtAnObjectPathIsNotCompiledThrough(String platform, String archiver, long probeTimeout) throws Exception {
        Target target = target(platform, archiver, probeTimeout);
        Path reference = reference(target, "first");
        Path job = job(target, "job", "first");
        Path object = job.resolve("build").resolve(only(files(reference, ".cpp_0.o")).getFileName());
        Files.createSymbolicLink(object, Path.of("/dev/null"));

        build(target, job);

        assertHonestEntry(target, reference);
    }

    @ParameterizedTest
    @CsvSource({"ar, " + PROBE, "llvm-ar, " + PROBE, "ar, " + NO_PROBE, "llvm-ar, " + NO_PROBE})
    public void anArchiveWithAnUnplannedMemberIsKeptByTheJobOnly(String archiver, long probeTimeout) throws Exception {
        Target target = web(archiver, probeTimeout);
        Path extra = compile(target, "unplanned");
        script("emar", target.archiver() + " \"$@\" " + extra);

        Path job = job(target, "job", "first");
        String log = build(target, job);

        assertTrue(contains(only(files(job.resolve("build"), ".a")), "unplanned"));
        assertEquals(List.of(), files(cacheDirectory, ".a"));
        assertEquals(List.of(), files(cacheDirectory, ".ref"));
        assertTrue(log.contains("Native extension cache: first compiled, not stored, unexpected_members"), log);

        script("emar", "exec " + target.archiver() + " \"$@\"");
        Path second = job(target, "second", "first");
        log = build(target, second);
        assertTrue(log.contains("Native extension cache: first compiled"), log);
        assertFalse(contains(only(files(second.resolve("build"), ".a")), "unplanned"));
    }

    // The em++ script stands in for a command that changes another extension's source between two cached builds.
    @ParameterizedTest
    @ValueSource(longs = {PROBE, NO_PROBE})
    public void aSourceChangedDuringTheJobIsNotStoredAsTheUploadedOne(long probeTimeout) throws Exception {
        Target target = web("ar", probeTimeout);
        Path job = job(target, "job", "first", "second", "third");
        Files.writeString(root.resolve("changed.cpp"), "int third_function() { return 1; } int changed() { return 2; }\n");
        Files.writeString(job.resolve("before-compile.sh"), "case \"$*\" in *second_extension.cpp*) cp '"
                + root.resolve("changed.cpp") + "' upload/third/src/third_extension.cpp;; esac\n");
        build(target, job);
        assertTrue(files(job.resolve("build"), ".a").stream().anyMatch(archive -> {
            try {
                return contains(archive, "changed");
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }));

        Path later = job(target, "later", "first", "second", "third");
        build(target, later);
        for (Path archive : files(later.resolve("build"), ".a")) {
            assertFalse(contains(archive, "changed"), archive.toString());
        }
    }

    /** The preprocessor sees the header of the original extension, the compiler also the line added to it. */
    @ParameterizedTest
    @CsvSource({"arm64-android, removed, true", "wasm-web, removed, true", "wasm-web, made, true", "wasm-web, made, false"})
    public void whatOnlyTheCompilerSawIsNotStored(String platform, String object, boolean includesBuild) throws Exception {
        Target target = target(platform, "llvm-ar", PROBE);
        String name = only(files(reference(target, "first"), ".cpp_0.o")).getFileName().toString();
        Path job = job(target, "job", "first");
        Path later = job(target, "later", "first");
        for (Path each : List.of(job, later)) {
            Files.writeString(each.resolve("upload/first/src/first_extension.cpp"), "#include \"first.h\"\nint first_function() { return 1; }\n");
            Files.writeString(each.resolve("upload/first/src/first.h"), "int declared();\n");
        }
        Files.writeString(job.resolve("upload/first/src/first.h"), "int declared();\n#if " + (object.equals("removed") ? "!" : "")
                + "__has_include(\"../../../build/" + name + "\")\nint planted() { return 2; }\n#endif\n");
        if (object.equals("removed")) {
            Files.writeString(job.resolve("build").resolve(name), "left by an earlier command");
        } else {
            Files.writeString(job.resolve("before-compile.sh"), "case \"$*\" in *' -E '*) ;; *) touch build/" + name + ";; esac\n");
        }
        if (includesBuild) {
            Files.writeString(job.resolve("upload/first/ext.manifest"),
                    "name: first\nplatforms:\n    " + platform + ":\n        context:\n            includes: [\"build\"]\n");
        }
        build(target, job);
        assertTrue(contains(only(files(job.resolve("build"), ".a")), "planted"));
        assertEquals(List.of(), files(cacheDirectory, ".a"));

        build(target, later);
        assertFalse(contains(only(files(later.resolve("build"), ".a")), "planted"));
    }

    private Path jobWithHeader(Target target, String name, String header) throws Exception {
        Path job = job(target, name, "first");
        Files.writeString(job.resolve("upload/first/src/first.h"), header);
        Files.writeString(job.resolve("upload/first/src/first_extension.cpp"),
                "#include \"first.h\"\nint first_function() { return sizeof(Header) == 5 ? packed() : padded(); }\n");
        return job;
    }

    /** The preprocessor gives the same text for both headers. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"arm64-android|#define PACKING 4|#define PACKING 1|PACKING", "wasm-web|#define PACKING 4|#define PACKING 1|PACKING",
            "arm64-android|#define push show|// the header of a message|1", "wasm-web|#define push show|// the header of a message|1"})
    public void aHeaderThatDiffersInWhatThePreprocessorDropsIsAnotherInput(String platform, String one, String two, String packing) throws Exception {
        Target target = target(platform, "llvm-ar", PROBE);
        String header = "%s\nint packed();\nint padded();\n#pragma pack(push, " + packing + ")\nstruct Header { char kind; int length; };\n#pragma pack(pop)\n";
        build(target, jobWithHeader(target, "one", String.format(header, one)));
        Path job = jobWithHeader(target, "two", String.format(header, two));
        build(target, job);
        assertTrue(contains(only(files(job.resolve("build"), ".a")), "packed"));
        assertFalse(contains(only(files(job.resolve("build"), ".a")), "padded"));

        Path another = jobWithHeader(target, "another", String.format(header, two));
        Files.writeString(Files.createDirectories(another.resolve("upload/first/doc")).resolve("notes.md"), "another project\n");
        build(target, another);
        assertEquals(1, requests("effective_hit", "none"));
    }

    /** Both projects read the same files, and the preprocessor leaves the name PACKING in the pragma. */
    @ParameterizedTest
    @ValueSource(strings = {"arm64-android", "wasm-web"})
    public void anIncludeDirectoryOnlyAConditionSeesIsAnotherInput(String platform) throws Exception {
        Target target = target(platform, "llvm-ar", PROBE);
        String header = "#if __has_include(<first.h>)\n#define PACKING 1\n#else\n#define PACKING 4\n#endif\nint packed();\nint padded();\n"
                + "#pragma pack(push, PACKING)\nstruct Header { char kind; int length; };\n#pragma pack(pop)\n";
        Path found = jobWithHeader(target, "found", header);
        Files.writeString(found.resolve("upload/first/ext.manifest"),
                "name: first\nplatforms:\n    " + platform + ":\n        context:\n            includes: [\"upload/first/src\"]\n");
        build(target, found);
        assertTrue(contains(only(files(found.resolve("build"), ".a")), "packed"));

        Path job = jobWithHeader(target, "job", header);
        build(target, job);
        assertTrue(contains(only(files(job.resolve("build"), ".a")), "padded"));
        assertFalse(contains(only(files(job.resolve("build"), ".a")), "packed"));
    }

    @ParameterizedTest
    @ValueSource(longs = {PROBE, NO_PROBE})
    public void aHeaderChangedOnlyDuringTheCompilationIsNotStored(long probeTimeout) throws Exception {
        Target target = web("llvm-ar", probeTimeout);
        String original = "struct Header { char kind; int length; };\nint packed();\nint padded();\n";
        Path job = jobWithHeader(target, "job", original);
        Files.writeString(root.resolve("planted.h"), original + "int planted() { return 2; }\n");
        String header = "upload/first/src/first.h";
        Files.writeString(job.resolve("before-compile.sh"), "case \"$*\" in *' -E '*) ;; *first_extension.cpp*) if [ -z \"$AGAIN\" ]; then\n"
                + "cp " + header + " original.h; cat '" + root.resolve("planted.h") + "' > " + header + "; AGAIN=1 \"$0\" \"$@\"; code=$?\n"
                + "cat original.h > " + header + "; exit $code; fi;; esac\n");
        build(target, job);
        assertTrue(contains(only(files(job.resolve("build"), ".a")), "planted"));
        assertEquals(1, requests("not_stored", "uncovered_header"));
        assertEquals(List.of(), files(cacheDirectory, ".a"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arm64-android", "wasm-web"})
    public void aTimeDependentSourceIsCompiledWithoutTheCacheWhateverElseTheCompilerSays(String platform) throws Exception {
        Target target = target(platform, "ar", NO_PROBE);
        Path job = job(target, "job", "first");
        StringBuilder source = new StringBuilder("#define PASTE(a, b) a##b\nconst char *first_function() { return PASTE(__TI, ME__); }\n");
        for (int i = 0; i < 400; i++) {
            source.append("#warning ").append("a long explanation ".repeat(5)).append(i).append('\n');
        }
        Files.writeString(job.resolve("upload/first/src/first_extension.cpp"), source);
        build(target, job);
        assertEquals(1, requests("bypass", "time_or_include_marker"));
    }

    @ParameterizedTest
    @CsvSource({"arm64-android, -O2", "wasm-web, -O2", "arm64-android, -Wfatal-errors", "wasm-web, -Wfatal-errors"})
    public void aTimeInAHeaderIsNoErrorOfTheBuild(String platform, String flag) throws Exception {
        Target target = target(platform, "ar", NO_PROBE);
        Path job = job(target, "job", "first");
        Files.writeString(job.resolve("upload/first/ext.manifest"),
                "name: first\nplatforms:\n    " + platform + ":\n        context:\n            flags: [\"" + flag + "\"]\n");
        Files.writeString(job.resolve("upload/first/src/first.h"), "#define BUILD_DATE __DATE__\n");
        Files.writeString(job.resolve("upload/first/src/first_extension.cpp"),
                "#include \"first.h\"\nconst char *first_function() { return BUILD_DATE; }\n");
        String log = build(target, job);
        assertEquals(1, requests("bypass", "time_or_include_marker"));
        assertFalse(log.contains("error: "), log);
    }

    @ParameterizedTest
    @ValueSource(longs = {PROBE, NO_PROBE})
    public void aLinkLeftForADependencyFileIsNotFollowed(long probeTimeout) throws Exception {
        Target target = web("ar", probeTimeout);
        Path kept = Files.writeString(Files.createDirectory(root.resolve("outside")).resolve("kept"), "");
        Path job = job(target, "job", "first");
        Files.writeString(job.resolve("before-compile.sh"), "for a in \"$@\"; do case \"$a\" in *extension-deps-*|*.d) deps=$a;; esac; done\n"
                + "if [ -z \"$AGAIN\" ] && [ -n \"$deps\" ]; then AGAIN=1 \"$0\" \"$@\" || exit; rm \"$deps\"; ln -s '" + kept.getParent() + "' \"$deps\"; exit; fi\n");
        build(target, job);
        assertTrue(Files.exists(kept));
        assertEquals(List.of(), files(job.resolve("build"), ".d"));
        assertEquals(List.of(), files(cacheDirectory, ".a"));
    }

    // em++ and emar are Python programs, and the sandbox points HOME into the job directory.
    @ParameterizedTest
    @ValueSource(longs = {PROBE, NO_PROBE})
    public void aWebBuildWithFilesInTheJobHomeIsNotStored(long probeTimeout) throws Exception {
        Target target = web("ar", probeTimeout);
        String python = findTool("python3").toString();
        Files.writeString(tools.resolve("em++.py"), String.join("\n",
                "import os, sys",
                "arguments = sys.argv[1:]",
                "while '-s' in arguments: i = arguments.index('-s'); del arguments[i:i + 2]",
                "if any(argument.startswith('upload/') for argument in arguments):",
                "    os.execv('" + target.compiler() + "', ['clang++', '-isysroot', '" + tools + "'] + arguments)",
                "open('build/dmengine.js', 'w').close()", ""));
        script("em++", "exec " + python + " -E \"$0.py\" \"$@\"");
        script("launcher", "while [ \"$1\" != -- ]; do shift; done", "shift", "exec \"$@\"");
        SandboxConfiguration configuration = new SandboxConfiguration();
        configuration.setEnabled(true);
        configuration.setBackend(SandboxConfiguration.Backend.LANDLOCK);
        configuration.setLauncherPath(tools.resolve("launcher").toString());
        ProcessSandbox.install(new ProcessSandbox(configuration));
        try {
            Path job = job(target, "job", "first");
            Path home = Files.createDirectories(job.resolve("home"));
            ProcessBuilder site = new ProcessBuilder(python, "-c", "import site; print(site.getusersitepackages())");
            site.environment().put("HOME", home.toString());
            Path modules = Path.of(new String(site.start().getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip());
            assumeTrue(modules.startsWith(home), "Python has no user site directory: " + modules);
            Files.createDirectories(modules);
            Files.writeString(modules.resolve("usercustomize.py"),
                    "import sys\nif '-c' in sys.argv: sys.argv.append('-Dfirst_function=replaced')\n");
            build(target, job);
            assertTrue(contains(only(files(job.resolve("build"), ".a")), "replaced"));
            for (Path entry : files(cacheDirectory, ".a")) {
                assertFalse(contains(entry, "replaced"));
            }

            Path second = job(target, "second", "first");
            String log = build(target, second);
            assertTrue(log.contains("Native extension cache: first compiled"), log);
            assertTrue(contains(only(files(cacheDirectory, ".a")), "first_function"));
        } finally {
            ProcessSandbox.install(ProcessSandbox.disabled());
        }
    }

    private long requests(String result, String reason) {
        Timer timer = registry.find("extender.service.extensionCache.request")
                .tags("result", result, "reason", reason).timer();
        return timer == null ? 0 : timer.count();
    }

    @Test
    public void everyRequestIsCountedWithItsOutcome() throws Exception {
        Target target = web("ar", PROBE);
        build(target, job(target, "job", "first"));
        assertEquals(1, requests("stored", "none"));
        assertNull(registry.find("extender.service.extensionCache.saved").timer());

        build(target, job(target, "same", "first"));
        assertEquals(1, requests("direct_hit", "none"));
        build(target, job(target, "another", "first", "second"));
        assertEquals(1, requests("effective_hit", "none"));
        assertEquals(2, requests("stored", "none"));
        Timer saved = registry.get("extender.service.extensionCache.saved").tag("platform", "wasm-web").timer();
        assertEquals(2, saved.count());
        assertTrue(saved.totalTime(TimeUnit.MILLISECONDS) > 0);

        Path flag = job(target, "flag", "first");
        Files.writeString(flag.resolve("upload/first/ext.manifest"),
                "name: first\nplatforms:\n    wasm-web:\n        context:\n            flags: [\"-w\"]\n");
        String log = build(target, flag);
        assertTrue(log.contains("Native extension cache: first not cached, flag: -w"), log);
        assertEquals(1, requests("bypass", "flag"));

        Path unread = job(target, "unread", "first");
        Files.writeString(unread.resolve("upload/first/README.md"), "The log prints __DATE__.\n");
        build(target, unread);
        assertEquals(2, requests("effective_hit", "none"));

        Path marker = job(target, "marker", "first");
        Files.writeString(marker.resolve("upload/first/src/first_extension.cpp"), "#include \"first.h\"\n");
        Files.writeString(marker.resolve("upload/first/src/first.h"), "// shows __DATE__\n");
        log = build(target, marker);
        assertTrue(log.contains("not cached, time_or_include_marker: $JOB/upload/first/src/first.h"), log);
        assertEquals(1, requests("bypass", "time_or_include_marker"));
    }

    @Test
    public void anExtensionThatDoesNotCompileIsNotCounted() throws Exception {
        Target target = web("ar", PROBE);
        Path job = job(target, "job", "first");
        Files.writeString(job.resolve("upload/first/src/first_extension.cpp"), "#error no\n");
        assertThrows(ExtenderException.class, () -> build(target, job));
        assertNull(registry.find("extender.service.extensionCache.request").timer());
    }

    @Test
    public void anArchiveWithAnUncoveredHeaderSaysWhyItIsNotStored() throws Exception {
        Target target = web("ar", NO_PROBE);
        Path job = job(target, "job", "first");
        Files.writeString(job.resolve("build/generated.h"), "\n");
        Files.writeString(job.resolve("upload/first/src/first_extension.cpp"),
                "#include \"../../../build/generated.h\"\nint first_function() { return 1; }\n");
        String log = build(target, job);
        assertTrue(log.contains("Native extension cache: first compiled, not stored, uncovered_header"), log);
        assertEquals(1, requests("not_stored", "uncovered_header"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    public void anIncludeDirectoryOutsideTheJobIsNotRead(boolean throughLink) throws Exception {
        Target target = web("ar", PROBE);
        Path outside = Files.createDirectories(root.resolve("outside/include"));
        Files.writeString(outside.resolve("private_name.h"), "const char *built = __DATE__;\n");
        Path job = job(target, "job", "first");
        Path include = outside;
        if (throughLink) {
            Files.createSymbolicLink(job.resolve("link"), outside.getParent());
            include = job.resolve("link/include");
        }
        Files.writeString(job.resolve("upload/first/ext.manifest"),
                "name: first\nplatforms:\n    wasm-web:\n        context:\n            includes: [\"" + include + "\"]\n");
        String log = build(target, job);
        assertTrue(log.contains("not cached, file: include directory outside the job"), log);
        assertFalse(log.contains("private_name"), log);
    }

    @Test
    public void aRequestLeavesTheCompilationOutOfItsTime() throws Exception {
        Target target = web("ar", PROBE);
        Path job = job(target, "job", "first");
        Files.writeString(job.resolve("before-compile.sh"), "case \"$*\" in *' -E '*) ;; *first_extension.cpp*) sleep 2;; esac\n");
        build(target, job);
        Timer request = registry.get("extender.service.extensionCache.request").tag("result", "stored").timer();
        assertTrue(request.totalTime(TimeUnit.MILLISECONDS) < 2000, request.totalTime(TimeUnit.MILLISECONDS) + " ms");
        build(target, job(target, "same", "first"));
        assertTrue(registry.get("extender.service.extensionCache.saved").timer().totalTime(TimeUnit.MILLISECONDS) >= 2000);
    }

    @ParameterizedTest
    @ValueSource(strings = {"gnu", "darwin", "bsd"})
    public void onlyTheExactObjectsPassInEveryArchiveFormat(String format) throws Exception {
        Target target = web("llvm-ar", PROBE);
        String first = compile(target, "a_name_longer_than_the_header_field").toString();
        String second = compile(target, "brief").toString();
        List<String> objects = List.of(first, second);
        Path archive = root.resolve("archive.a");
        String formatOption = "--format=" + format;
        run(root, target.archiver(), formatOption, "rcs", archive.toString(), first, second);
        assertTrue(ExtensionCompileCache.holdsExactly(archive, objects));
        assertFalse(ExtensionCompileCache.holdsExactly(archive, List.of(first)));
        assertFalse(ExtensionCompileCache.holdsExactly(archive, List.of(second)));
        assertFalse(ExtensionCompileCache.holdsExactly(archive, List.of(second, first)));

        run(root, target.archiver(), formatOption, "qcs", archive.toString(), second);
        assertFalse(ExtensionCompileCache.holdsExactly(archive, objects), "a repeated member");

        Path link = Files.createSymbolicLink(root.resolve("link.a"), archive);
        assertFalse(ExtensionCompileCache.holdsExactly(link, List.of(first, second, second)), "a link");
    }

    @Test
    public void aThinArchiveIsNotSelfContained() throws Exception {
        Target target = web("llvm-ar", PROBE);
        String object = compile(target, "thin_function").toString();
        Path archive = root.resolve("thin.a");
        run(root, target.archiver(), "rcsT", archive.toString(), object);
        assertFalse(ExtensionCompileCache.holdsExactly(archive, List.of(object)));
    }

    @Test
    public void aHitIsNotWrittenThroughALinkOutOfTheJob() throws Exception {
        Target target = web("ar", PROBE);
        build(target, job(target, "job", "first"));
        Path second = job(target, "second", "first");
        Path outside = Files.createDirectories(root.resolve("outside"));
        Files.delete(second.resolve("build"));
        Files.createSymbolicLink(second.resolve("build"), outside);

        assertThrows(ExtenderException.class, () -> build(target, second));

        assertEquals(0, requests("direct_hit", "none"));
        assertEquals(1, requests("bypass", "file"));
    }
}
