package com.defold.extender.cache;

import com.defold.extender.cache.NotCacheableException.Reason;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class ExtensionCompileFingerprintTest {
    private static final String SDK = "0123456789012345678901234567890123456789";
    private static final String ARCHIVE = "llvm-ar rcs {{tgt}} {{#objs}}{{.}} {{/objs}}";

    @TempDir
    Path directory;

    // The temporary directory of macOS is behind a link, and dependencies behind links are declined.
    @BeforeEach
    public void resolveLinks() throws IOException {
        directory = directory.toRealPath();
    }

    @Test
    public void identicalJobsIgnoreObjectNamesAndUploadMetadata() throws IOException, NotCacheableException {
        Path first = job("first");
        Path second = job("second");
        Files.writeString(first.resolve("upload/ne-cache-info.json"), "first cached upload manifest");
        Files.writeString(second.resolve("upload/__source_code__.zip"), "second wire archive");

        ExtensionCompileFingerprint.Keys firstKeys = keys(first, 0, "-DVALUE=1");
        ExtensionCompileFingerprint.Keys secondKeys = keys(second, 9, "-DVALUE=1");

        assertNotNull(firstKeys);
        assertEquals(firstKeys.family(), secondKeys.family());
        assertEquals(firstKeys.direct(), secondKeys.direct());
        assertFalse(firstKeys.probes().getFirst().contains("-c"));
        assertFalse(firstKeys.probes().getFirst().stream().anyMatch(argument -> argument.startsWith("-o")));
        assertEquals("-E", firstKeys.probes().getFirst().getLast());
    }

    @Test
    public void changedPeerSourcesRequireProbeButCanReuseEffectiveResult() throws IOException, NotCacheableException {
        Path first = job("first");
        Path second = job("second");
        Files.createDirectories(first.resolve("upload/B/src"));
        Files.createDirectories(second.resolve("upload/C/src"));
        Files.writeString(first.resolve("upload/B/src/peer.cpp"), "int b() { return 1; }");
        Files.writeString(second.resolve("upload/C/src/peer.cpp"), "int c() { return 2; }");
        ExtensionCompileFingerprint firstFingerprint = fingerprint(first);
        ExtensionCompileFingerprint secondFingerprint = fingerprint(second);
        ExtensionCompileFingerprint.Keys firstKeys = keys(firstFingerprint, first, 0, "-DVALUE=1");
        ExtensionCompileFingerprint.Keys secondKeys = keys(secondFingerprint, second, 3, "-DVALUE=1");
        assertEquals(firstKeys.family(), secondKeys.family());
        assertNotEquals(firstKeys.direct(), secondKeys.direct());

        Path firstPreprocessed = Files.writeString(first.resolve("build/main.ii"),
            "# 1 \"upload/A/src/main.cpp\"\nint a() { return 1; }\n");
        Path secondPreprocessed = Files.writeString(second.resolve("build/main.ii"),
            "# 1 \"upload/A/src/main.cpp\"\nint a() { return 1; }\n");
        assertEquals(firstFingerprint.effective(firstKeys, List.of(firstPreprocessed), List.of()),
            secondFingerprint.effective(secondKeys, List.of(secondPreprocessed), List.of()));
        Files.writeString(secondPreprocessed, "int a() { return 2; }\n");
        assertNotEquals(firstFingerprint.effective(firstKeys, List.of(firstPreprocessed), List.of()),
            secondFingerprint.effective(secondKeys, List.of(secondPreprocessed), List.of()));
    }

    @Test
    public void sourceFlagsAndVisibleHeaderChangesInvalidateCache() throws IOException, NotCacheableException {
        Path job = job("job");
        ExtensionCompileFingerprint.Keys original = keys(job, 0, "-DVALUE=1");
        assertNotEquals(original.family(), keys(job, 0, "-DVALUE=2").family());

        Files.writeString(job.resolve("upload/A/src/main.cpp"), "int a() { return 3; }");
        assertNotEquals(original.family(), keys(job, 0, "-DVALUE=1").family());
        Files.writeString(job.resolve("upload/A/src/main.cpp"), "int a() { return VALUE; }");
        Files.writeString(job.resolve("upload/A/include/value.h"), "#define SOMETHING 7\n");
        ExtensionCompileFingerprint.Keys changedHeader = keys(job, 0, "-DVALUE=1");
        assertEquals(original.family(), changedHeader.family());
        assertNotEquals(original.direct(), changedHeader.direct());
    }

    @Test
    public void compilerDependenciesMustBeCoveredBeforePublishingDirectHits() throws IOException, NotCacheableException {
        Path job = job("job");
        ExtensionCompileFingerprint fingerprint = fingerprint(job);
        ExtensionCompileFingerprint.Keys keys = keys(fingerprint, job, 0, "-DVALUE=1");
        Path deps = job.resolve("build/main.d");
        String rule = "extender: upload/A/src/main.cpp \\\n ";
        Files.writeString(deps, rule + "upload/A/include/value.h\n");
        assertEquals(1, fingerprint.readFiles(keys, List.of(deps)).size());

        Path external = Files.writeString(directory.resolve("external.h"), "#define VALUE 1\n");
        Files.writeString(deps, rule + external.toString().replace('\\', '/') + "\n");
        assertNotCacheable(Reason.UNCOVERED_HEADER, () -> fingerprint.readFiles(keys, List.of(deps)));
        Files.writeString(external, "#define VALUE 2\n");
        assertNotCacheable(Reason.UNCOVERED_HEADER, () -> fingerprint.readFiles(keys, List.of(deps)));
        Files.writeString(deps, "");
        assertNotCacheable(Reason.UNCOVERED_HEADER, () -> fingerprint.readFiles(keys, List.of(deps)));
    }

    @Test
    public void filesOfTheJobMustBeInTheKeysAsTheyAre() throws IOException, NotCacheableException {
        Path job = job("job");
        ExtensionCompileFingerprint fingerprint = fingerprint(job);
        ExtensionCompileFingerprint.Keys keys = keys(fingerprint, job, 0, "-DVALUE=1");
        Path deps = Files.writeString(job.resolve("build/main.d"), "extender: upload/A/src/main.cpp upload/A/include/value.h\n");
        assertEquals(Set.of("$JOB/upload/A/src/main.cpp", "$JOB/upload/A/include/value.h"),
            fingerprint.readFiles(keys, List.of(deps)).getFirst().keySet());

        Path header = job.resolve("upload/A/include/value.h");
        String content = Files.readString(header);
        Files.writeString(header, "#define SOMETHING 2\n");
        Files.writeString(header, content);
        assertNotCacheable(Reason.UNCOVERED_HEADER, () -> fingerprint.readFiles(keys, List.of(deps)));

        Files.writeString(job.resolve("upload/A/include/new.h"), "\n");
        Files.writeString(deps, "extender: upload/A/src/main.cpp upload/A/include/new.h\n");
        assertNotCacheable(Reason.UNCOVERED_HEADER, () -> fingerprint.readFiles(keys, List.of(deps)));
    }

    @Test
    public void aBackslashInAFileNameIsNotADirectory() throws IOException, NotCacheableException {
        assumeTrue(File.separatorChar == '/');
        Path first = job("first");
        Path second = job("second");
        for (Path job : List.of(first, second)) {
            Files.createDirectories(job.resolve("upload/A/include/optional"));
        }
        Files.writeString(first.resolve("upload/A/include/optional\\value.h"), "\n");
        Files.writeString(second.resolve("upload/A/include/optional/value.h"), "\n");
        assertNotEquals(keys(first, 0, "-DVALUE=1").direct(), keys(second, 0, "-DVALUE=1").direct());
    }

    @Test
    public void filesOfTheNdkAreNotNamed() throws IOException {
        Path job = job("job");
        Path include = Files.createDirectories(directory.resolve("ndk/include"));
        Files.createSymbolicLink(include.resolve("internal.h"), include);
        ExtensionCompileFingerprint fingerprint = new ExtensionCompileFingerprint(job, job.resolve("upload"), directory.resolve("sdk"),
            SDK, "ndk-test-v1", Map.of("NDK_PATH", directory.resolve("ndk").toString()), "arm64-android");
        NotCacheableException error = assertThrows(NotCacheableException.class, () -> keys(fingerprint, job, 0, "-I" + include));
        assertEquals(Reason.FILE, error.reason());
        assertEquals("outside the job", error.getMessage());
    }

    @Test
    public void anUnreadableDirectoryIsAnIOException() throws IOException {
        Path job = job("job");
        Path unreadable = Files.createDirectories(job.resolve("upload/A/unreadable"));
        Files.setPosixFilePermissions(unreadable, Set.of());
        try {
            assumeFalse(Files.isReadable(unreadable), "root can read everything");
            assertThrows(IOException.class, () -> keys(job, 0, "-DVALUE=1"));
        } finally {
            Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {".incbin \\\"a.bin\\\"|true", ".INCBIN \\\"a.bin\\\"|true", ".inc\" \"bin \\\"a.bin\\\"|true",
        ".Include \\\"a.s\\\"|true", "names.includes(1)|false"})
    public void assemblerIncludesBypassCache(String text, boolean declined) throws IOException, NotCacheableException {
        Path job = job("job");
        Files.writeString(job.resolve("upload/A/src/main.cpp"), "__asm__(\"" + text + "\");\n");
        if (declined) {
            assertNotCacheable(Reason.TIME_OR_INCLUDE_MARKER, () -> keys(job, 0, "-DVALUE=1"));
        } else {
            assertNotNull(keys(job, 0, "-DVALUE=1"));
        }
    }

    @Test
    public void unsupportedAndTimeDependentInputsBypassCache() throws IOException, NotCacheableException {
        Path job = job("job");
        assertNotCacheable(Reason.FLAG, () -> keys(job, 0, "-fmodules"));
        assertNotCacheable(Reason.FLAG, () -> keys(job, 0, "@compile.rsp"));
        Files.writeString(job.resolve("upload/A/src/main.cpp"), "const char *time = __TIME__;\n");
        assertNotCacheable(Reason.TIME_OR_INCLUDE_MARKER, () -> keys(job, 0, "-DVALUE=1"));
    }

    @Test
    public void preservesBackslashesInDefinesAndPreprocessedLiterals() throws IOException, NotCacheableException {
        Path job = job("job");
        assertNotEquals(keys(job, 0, "-DVALUE=C:\\\\literal").family(),
            keys(job, 0, "-DVALUE=C:/literal").family());
        ExtensionCompileFingerprint fingerprint = fingerprint(job);
        ExtensionCompileFingerprint.Keys keys = keys(fingerprint, job, 0, "-DVALUE=1");
        Path output = Files.writeString(job.resolve("build/main.ii"), "const char *p = \"C:\\\\literal\";\n");
        String backslashes = fingerprint.effective(keys, List.of(output), List.of());
        Files.writeString(output, "const char *p = \"C:/literal\";\n");
        assertNotEquals(backslashes, fingerprint.effective(keys, List.of(output), List.of()));
    }

    @Test
    public void supportsWebCompilerSettingsAndProducesPreprocessorCommands() throws IOException, NotCacheableException {
        Path job = job("web");
        ExtensionCompileFingerprint fingerprint = webFingerprint(job, "wasm-web", Map.of());
        ExtensionCompileFingerprint.Keys separated = webKeys(fingerprint, job,
            "-s DISABLE_EXCEPTION_CATCHING=1 -std=c++17 -ffp-contract=off -fno-fast-math -msimd128");
        ExtensionCompileFingerprint.Keys attached = webKeys(fingerprint, job,
            "-sDISABLE_EXCEPTION_CATCHING=1 -std=c++17 -ffp-contract=off -fno-fast-math -msimd128");
        assertNotNull(separated);
        assertEquals(separated.family(), attached.family());
        assertEquals(separated.direct(), attached.direct());
        assertTrue(separated.probes().getFirst().contains("DISABLE_EXCEPTION_CATCHING=1"));
        assertEquals("-E", separated.probes().getFirst().getLast());
        assertFalse(separated.probes().getFirst().contains("-c"));
        assertFalse(separated.probes().getFirst().stream().anyMatch(argument -> argument.startsWith("-o")));
        assertNotNull(webKeys(fingerprint, job, "-s DISABLE_EXCEPTION_CATCHING=1", "emcc"));
    }

    @Test
    public void webPlatformCompilerSettingsAndEnvironmentSeparateArtifacts() throws IOException, NotCacheableException {
        Path job = job("web");
        ExtensionCompileFingerprint.Keys original = webKeys(webFingerprint(job, "wasm-web", Map.of()), job,
            "-s DISABLE_EXCEPTION_CATCHING=1");
        assertNotNull(original);
        assertNotEquals(original.family(), webKeys(webFingerprint(job, "wasm_pthread-web", Map.of()), job,
            "-s DISABLE_EXCEPTION_CATCHING=1").family());
        assertNotEquals(original.family(), webKeys(webFingerprint(job, "wasm-web", Map.of()), job,
            "-s DISABLE_EXCEPTION_CATCHING=0").family());
        assertNotEquals(original.family(), webKeys(webFingerprint(job, "wasm-web", Map.of()), job,
            "-s DISABLE_EXCEPTION_CATCHING=1 -pthread").family());
        assertNotEquals(original.family(), webKeys(webFingerprint(job, "wasm-web", Map.of()), job,
            "-s DISABLE_EXCEPTION_CATCHING=1 -ffp-contract=off -fno-fast-math").family());
        assertNotEquals(original.family(), webKeys(webFingerprint(job, "wasm-web", Map.of()), job,
            "-s DISABLE_EXCEPTION_CATCHING=1 -mno-nontrapping-fptoint").family());
        assertNotEquals(original.family(), webKeys(webFingerprint(job, "wasm-web", Map.of("EMSCRIPTEN_BIN", "/another-toolchain")), job,
            "-s DISABLE_EXCEPTION_CATCHING=1").family());
    }

    @Test
    public void webConfigurationContentsInvalidateArtifacts() throws IOException, NotCacheableException {
        Path job = job("web");
        Path configuration = Files.writeString(directory.resolve("emscripten.config"), "LLVM_ROOT = '/tools/llvm'\n");
        Map<String, String> environment = Map.of("EM_CONFIG", configuration.toString());
        ExtensionCompileFingerprint.Keys first = webKeys(webFingerprint(job, "wasm-web", environment), job,
            "-s DISABLE_EXCEPTION_CATCHING=1");
        Files.writeString(configuration, "LLVM_ROOT = '/tools/another-llvm'\n");
        assertNotEquals(first.family(), webKeys(webFingerprint(job, "wasm-web", environment), job,
            "-s DISABLE_EXCEPTION_CATCHING=1").family());
    }

    @Test
    public void webPortsCustomSettingsAndCompilerOverridesBypassCache() throws IOException, NotCacheableException {
        Path job = job("web");
        ExtensionCompileFingerprint fingerprint = webFingerprint(job, "wasm-web", Map.of());
        assertNotCacheable(Reason.FLAG, () -> webKeys(fingerprint, job, "-s DISABLE_EXCEPTION_CATCHING=1 --use-port=custom.py"));
        assertNotCacheable(Reason.FLAG, () -> webKeys(fingerprint, job, "-s EXPORTED_FUNCTIONS=@functions.json"));
        assertNotCacheable(Reason.FLAG, () -> webKeys(fingerprint, job, "-s UNKNOWN_SETTING=1"));
        assertNotCacheable(Reason.ENVIRONMENT, () -> webKeys(webFingerprint(job, "wasm-web", Map.of("EMCC_CFLAGS", "-include extra.h")), job,
            "-s DISABLE_EXCEPTION_CATCHING=1"));
        assertNotCacheable(Reason.ENVIRONMENT, () -> webKeys(webFingerprint(job, "wasm-web", Map.of("EM_COMPILER_WRAPPER", "custom-wrapper")), job,
            "-s DISABLE_EXCEPTION_CATCHING=1"));
        assertTrue(ExtensionCompileFingerprint.isWebPlatform("wasm-web"));
        assertTrue(ExtensionCompileFingerprint.isWebPlatform("wasm_pthread-web"));
        assertFalse(ExtensionCompileFingerprint.isWebPlatform("arm64-android"));
    }

    @Test
    public void aMarkerCountsOnlyInFilesTheCompilerReads() throws IOException, NotCacheableException {
        Path job = job("job");
        Files.writeString(job.resolve("upload/A/include/value.h"), "// replaces __DATE__\n");
        ExtensionCompileFingerprint fingerprint = fingerprint(job);
        ExtensionCompileFingerprint.Keys keys = keys(fingerprint, job, 0, "-DVALUE=1");
        Path deps = Files.writeString(job.resolve("build/main.d"), "extender: upload/A/src/main.cpp\n");
        assertEquals(1, fingerprint.readFiles(keys, List.of(deps)).size());
        Files.writeString(deps, "extender: upload/A/src/main.cpp upload/A/include/value.h\n");
        assertNotCacheable(Reason.TIME_OR_INCLUDE_MARKER, () -> fingerprint.readFiles(keys, List.of(deps)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"__TIME__", "__DATE__", "__TIMESTAMP__"})
    public void aTimeInADefineIsDeclined(String macro) throws IOException {
        Path job = job("job");
        assertNotCacheable(Reason.TIME_OR_INCLUDE_MARKER, () -> keys(job, 0, "-DSTAMP=" + macro));
    }

    @Test
    public void aHomeThatIsALinkIsNotRead() throws IOException {
        Path job = job("web");
        Files.createSymbolicLink(job.resolve("home"), Files.createDirectories(directory.resolve("another")));
        assertNotCacheable(Reason.HOME, () -> webKeys(webFingerprint(job, "wasm-web", Map.of()), job, "-s DISABLE_EXCEPTION_CATCHING=1"));
    }

    private static void assertNotCacheable(Reason reason, Executable keys) {
        assertEquals(reason, assertThrows(NotCacheableException.class, keys).reason());
    }

    private Path job(String name) throws IOException {
        Path job = directory.resolve(name);
        Files.createDirectories(job.resolve("upload/A/src"));
        Files.createDirectories(job.resolve("upload/A/include"));
        Files.createDirectories(job.resolve("build"));
        Files.writeString(job.resolve("upload/A/src/main.cpp"), "int a() { return VALUE; }");
        Files.writeString(job.resolve("upload/A/include/value.h"), "#define SOMETHING 1\n");
        return job;
    }

    private ExtensionCompileFingerprint fingerprint(Path job) throws IOException {
        Path sdk = Files.createDirectories(directory.resolve("sdk"));
        return new ExtensionCompileFingerprint(job, job.resolve("upload"), sdk, SDK,
            "ndk-test-v1", Map.of("DYNAMO_HOME", sdk.toString(), "HOSTNAME", job.getFileName().toString()), "arm64-android");
    }

    private ExtensionCompileFingerprint webFingerprint(Path job, String platform, Map<String, String> environment) throws IOException {
        Path sdk = Files.createDirectories(directory.resolve("sdk"));
        return new ExtensionCompileFingerprint(job, job.resolve("upload"), sdk, SDK, "emscripten-test-v1", environment, platform);
    }

    private ExtensionCompileFingerprint.Keys webKeys(ExtensionCompileFingerprint fingerprint, Path job, String flags) throws IOException, NotCacheableException {
        return webKeys(fingerprint, job, flags, "em++");
    }

    private ExtensionCompileFingerprint.Keys webKeys(ExtensionCompileFingerprint fingerprint, Path job, String flags,
            String compilerName) throws IOException, NotCacheableException {
        Path compiler = directory.resolve("toolchain").resolve(compilerName);
        Files.createDirectories(compiler.getParent());
        Files.writeString(compiler, "test Emscripten compiler");
        String output = "build/main.cpp_0.o";
        String command = "\"" + compiler.toString().replace('\\', '/') + "\" -c -O3 -g -DVALUE=1"
            + " -fno-exceptions -fno-rtti -fPIC -Wno-nontrivial-memcall " + flags
            + " -ffile-prefix-map=" + job.toString().replace('\\', '/') + "=."
            + " -Iupload/A/include -Iupload upload/A/src/main.cpp -o " + output;
        return fingerprint.keys("A", List.of(command), List.of(output),
            List.of(job.resolve("upload/A/src/main.cpp")), "emar rcs {{tgt}} {{#objs}}{{.}} {{/objs}}");
    }

    private ExtensionCompileFingerprint.Keys keys(Path job, int counter, String flags) throws IOException, NotCacheableException {
        return keys(fingerprint(job), job, counter, flags);
    }

    private ExtensionCompileFingerprint.Keys keys(ExtensionCompileFingerprint fingerprint, Path job,
            int counter, String flags) throws IOException, NotCacheableException {
        Path compiler = directory.resolve("toolchain/clang++");
        Files.createDirectories(compiler.getParent());
        Files.writeString(compiler, "test compiler identity");
        String output = "build/main.cpp_" + counter + ".o";
        String command = "\"" + compiler.toString().replace('\\', '/') + "\" -c -O2 -g " + flags
            + " -ffile-prefix-map=" + job.toString().replace('\\', '/') + "=."
            + " -Iupload/A/include -Iupload upload/A/src/main.cpp -o" + output;
        return fingerprint.keys("A", List.of(command), List.of(output),
            List.of(job.resolve("upload/A/src/main.cpp")), ARCHIVE);
    }
}
