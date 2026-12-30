package com.defold.extender;

import org.apache.commons.io.FileUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class ExtenderUtilTest {

    private File jobDir;
    private File uploadDir;
    private File buildDir;

    @BeforeEach
    public void setUp() throws IOException {
        jobDir = Files.createTempDirectory("job123456").toFile();
        uploadDir = new File(jobDir, "upload");
        uploadDir.mkdirs();
        buildDir = new File(jobDir, "build");
        buildDir.mkdirs();
    }

    // Verifies that extension names, which may contain '-', become valid Swift module identifiers.
    @Test
    public void testToSwiftModuleName() {
        assertEquals("MyExt", ExtenderUtil.toSwiftModuleName("MyExt"));
        assertEquals("My_Ext_2", ExtenderUtil.toSwiftModuleName("My-Ext_2"));
        assertEquals("_1ext", ExtenderUtil.toSwiftModuleName("1ext"));
    }

    // Verifies that only rpaths are deduplicated, as other flags can legitimately repeat, such as the
    // first half of "-framework A -framework B", and that the first rpath keeps its place in the search order.
    @Test
    public void testRemoveDuplicateRpaths() {
        assertEquals(List.of("-Wl,-rpath,/usr/lib/swift", "-framework", "A", "-Wl,-rpath,@executable_path/Frameworks", "-framework", "B"),
            ExtenderUtil.removeDuplicateRpaths(List.of("-Wl,-rpath,/usr/lib/swift", "-framework", "A", "-Wl,-rpath,@executable_path/Frameworks",
                "-framework", "B", "-Wl,-rpath,/usr/lib/swift", "-Wl,-rpath,@executable_path/Frameworks")));
    }

    // Verifies that defines reach Swift as bare names, since a value only makes swiftc warn,
    // and that duplicates are dropped while the order is kept.
    @Test
    public void testToSwiftDefines() {
        assertEquals(List.of("DM_DEBUG", "FOO", "DLIB_LOG_DOMAIN"),
            ExtenderUtil.toSwiftDefines(List.of("DM_DEBUG", "FOO=1", "DLIB_LOG_DOMAIN=\"X\"", "FOO")));
        assertEquals(List.of(), ExtenderUtil.toSwiftDefines(List.of()));
    }

    @AfterEach
    public void tearDown() throws IOException {
        if (jobDir != null) {
            FileUtils.deleteDirectory(jobDir);
            jobDir = null;
        }
    }

    private File getRelative(File dir, File path) {
        return dir.toPath().relativize(path.toPath()).toFile();
    }

    @Test
    public void testAppleTargets() {
        for (String platform : List.of("arm64-ios", "arm64_sim-ios", "x86_64-ios")) {
            assertTrue(ExtenderUtil.isIOSTarget(platform), platform);
            assertTrue(ExtenderUtil.isAppleTarget(platform), platform);
            assertFalse(ExtenderUtil.isMacOSTarget(platform), platform);
        }
        for (String platform : List.of("arm64-osx", "x86_64-osx")) {
            assertTrue(ExtenderUtil.isMacOSTarget(platform), platform);
            assertTrue(ExtenderUtil.isAppleTarget(platform), platform);
            assertFalse(ExtenderUtil.isIOSTarget(platform), platform);
        }
        for (String platform : List.of("arm64-android", "x86_64-linux", "wasm-web", "x86_64-win32")) {
            assertFalse(ExtenderUtil.isAppleTarget(platform), platform);
        }
    }

    @Test
    public void testAndroidAssetFolders() throws IOException, InterruptedException, ExtenderException {
        File d;
        d = new File(uploadDir, "extension1/res/android/res/com.foo.name/res/values"); d.mkdirs(); assertTrue(d.exists());
        d = new File(uploadDir, "extension2/res/android/res/com.foo.name/values"); d.mkdirs(); assertTrue(d.exists());
        d = new File(uploadDir, "extension3/res/android/res/values"); d.mkdirs(); assertTrue(d.exists());

        // new recommended format
        d = ExtenderUtil.getAndroidResourceFolder(new File(uploadDir, "extension1/res/android/res"));
        assertEquals("extension1/res/android/res/com.foo.name/res", getRelative(uploadDir, d).getPath());

        // legacy format
        d = ExtenderUtil.getAndroidResourceFolder(new File(uploadDir, "extension2/res/android/res"));
        assertEquals("extension2/res/android/res/com.foo.name", getRelative(uploadDir, d).getPath());

        // legacy format
        d = ExtenderUtil.getAndroidResourceFolder(new File(uploadDir, "extension3/res/android/res"));
        assertEquals("extension3/res/android/res", getRelative(uploadDir, d).getPath());

        // 'project/extension/res/android/res/com.foo.name/res/<android folders>' (new)
        // 'project/extension/res/android/res/com.foo.name/<android folders>' (legacy)
        // 'project/extension/res/android/res/<android folders>' (legacy)

        d = ExtenderUtil.getAndroidResourceFolder(new File(uploadDir, "extension3/res/android/res/values"));
        assertNull(d);
    }

    @Test
    public void testChild() throws IOException, InterruptedException, ExtenderException {
        File parent = new File("upload/extension1");
        assertEquals( ExtenderUtil.isChild(parent, new File("upload/extension1")), true );
        assertEquals( ExtenderUtil.isChild(parent, new File("upload/extension1/file")), true );
        assertEquals( ExtenderUtil.isChild(parent, new File("upload")), false);
    }

    @Test
    public void testPatternConversion() {
        // Literals
        {
            String original = "abcde";
            String expected = "abcde";
            assertEquals(ExtenderUtil.convertStringToLiteral(original), expected);
        }
        // Literals, but with our Mustache templates
        {
            // Literals, but with our Mustache templates
            String original = "{{env.SDK}}/some/path";
            String expected = "\\{\\{env\\.SDK\\}\\}/some/path";
            assertEquals(ExtenderUtil.convertStringToLiteral(original), expected);
        }
        {
            String original = "prefix/{{some.VAR}}/suffix";
            String expected = "prefix/\\{\\{some\\.VAR\\}\\}/suffix";
            assertEquals(ExtenderUtil.convertStringToLiteral(original), expected);
        }
        // The expression contains a regex
        {
            String original = ".*/google-play-services.jar";
            String expected = ".*/google-play-services.jar";
            assertEquals(ExtenderUtil.convertStringToLiteral(original), expected);
        }
        // Both vars and regexes
        {
            String original = "{{some.VAR}}/path/.*.jar";
            String expected = "\\{\\{some\\.VAR\\}\\}/path/.*.jar";
            assertEquals(ExtenderUtil.convertStringToLiteral(original), expected);
        }
    }

    @Test
    public void testMergeList() {
        String[] a = {"1", "2", "2", "3", "4"};
        String[] b = {"3", "5", "4", "5"};

        List<String> c = ExtenderUtil.mergeLists(Arrays.asList(a), Arrays.asList(b));

        String[] expected = {"1", "2", "2", "3", "4", "3", "5", "4", "5"};

        assertArrayEquals(expected, c.toArray());
    }

    @Test
    public void testMergeContext() throws ExtenderException {
        {
            Map<String, Object> a = new HashMap<>();
            Map<String, Object> b = new HashMap<>();

            a.put("frameworks", Arrays.asList("a", "b", "b", "c"));
            a.put("defines", Arrays.asList("A", "B"));

            b.put("frameworks", Arrays.asList("a", "d"));
            b.put("symbols", Arrays.asList("S1"));

            Map<String, Object> result = ExtenderUtil.mergeContexts(a, b);

            Map<String, Object> expected = new HashMap<>();
            expected.put("frameworks", Arrays.asList("a", "b", "b", "c", "a", "d"));
            expected.put("defines", Arrays.asList("A", "B"));
            expected.put("symbols", Arrays.asList("S1"));

            assertEquals(expected, result);
        }

        // Testing issue70
        {
            Map<String, Object> a = new HashMap<>();
            Map<String, Object> b = new HashMap<>();
            a.put("value", null);
            b.put("value", null);

            Map<String, Object> result = ExtenderUtil.mergeContexts(a, b);
            assertTrue(result != null);

            Map<String, Object> expected = new HashMap<>();
            assertEquals(expected, result);
        }
        {
            Map<String, Object> a = new HashMap<>();
            Map<String, Object> b = new HashMap<>();
            a.put("value", "a");
            b.put("value", null);

            Map<String, Object> result = ExtenderUtil.mergeContexts(a, b);
            assertTrue(result != null);

            Map<String, Object> expected = new HashMap<>();
            expected.put("value", "a");
            assertEquals(expected, result);
        }
        {
            Map<String, Object> a = new HashMap<>();
            Map<String, Object> b = new HashMap<>();
            a.put("value", null);
            b.put("value", "b");

            Map<String, Object> result = ExtenderUtil.mergeContexts(a, b);
            assertTrue(result != null);

            Map<String, Object> expected = new HashMap<>();
            expected.put("value", "b");
            assertEquals(expected, result);
        }
    }

    @Test
    public void testMergeContextLists() throws IOException, InterruptedException, ExtenderException {

        Map<String, Object> a = new HashMap<>();
        a.put("a_only", Arrays.asList("a"));
        a.put("union", Arrays.asList("a"));
        a.put("override", Arrays.asList("a"));
        a.put("union2_replace", Arrays.asList("a"));

        Map<String, Object> b = new HashMap<>();
        b.put("b_only", Arrays.asList("b"));
        b.put("union", Arrays.asList("b"));
        b.put("override_replace", Arrays.asList("b"));
        b.put("union2", Arrays.asList("b"));

        Map<String, Object> context = ExtenderUtil.mergeContexts(a, b);

        assertEquals(Arrays.asList("a"), context.getOrDefault("a_only", null));
        assertEquals(Arrays.asList("b"), context.getOrDefault("b_only", null));
        assertEquals(Arrays.asList("a", "b"), context.getOrDefault("union", null));
        assertEquals(Arrays.asList("b"), context.getOrDefault("override", null));
        assertEquals(Arrays.asList("a", "b"), context.getOrDefault("union2", null));
    }

    @Test
    public void testMergeContextListsWithVariables() throws IOException, InterruptedException, ExtenderException {

        Map<String, Object> a = new HashMap<>();
        a.put("libs", Arrays.asList("{{env.SOME_LIB_PATH}}/release"));

        Map<String, Object> b = new HashMap<>();
        b.put("libs", Arrays.asList("{{env.SOME_LIB_PATH}}/debug"));
        b.put("excludeLibs", Arrays.asList("{{env.SOME_LIB_PATH}}/release"));

        Map<String, Object> context = ExtenderUtil.mergeContexts(a, b);

        assertEquals(Arrays.asList("{{env.SOME_LIB_PATH}}/debug"), context.getOrDefault("libs", null));
    }

    @Test
    public void testPruneList() throws IOException, InterruptedException, ExtenderException {
        List<String> main = Arrays.asList("profile", "profile_null", "a");
        List<String> include_libs = Arrays.asList("a");
        List<String> exclude_libs = Arrays.asList("profile", "a");
        List<String> result = ExtenderUtil.pruneItems(main, include_libs, exclude_libs);

        assertEquals(Arrays.asList("profile_null", "a"), result);
    }

    @Test
    public void testMergeObjects() throws ExtenderException {
        PlatformConfig a = new PlatformConfig();
        PlatformConfig b = new PlatformConfig();
        a.env.put("common", "A");
        a.env.put("a", "A");
        a.context.put("common2", Arrays.asList("A"));
        a.libCmd = "lib_cmd_a";
        a.allowedLibs = Arrays.asList("A");
        a.allowedFlags = Arrays.asList("A");

        b.env.put("common", "B");
        b.env.put("b", "B");
        b.context.put("common2_replace", Arrays.asList("B"));
        b.libCmd = "lib_cmd_b";
        b.allowedLibs = Arrays.asList("B");
        b.allowedSymbols = Arrays.asList("B");

        ExtenderUtil.mergeObjects(a, b);

        ExtenderUtil.debugPrintObject("Merged Object", a);

        // a now contains the merged object
        assertEquals("B", a.env.get("common"));
        assertEquals("A", a.env.get("a"));
        assertEquals("B", a.env.get("b"));
        assertEquals("lib_cmd_b", a.libCmd);
        assertEquals(Arrays.asList("A", "B"), a.allowedLibs);
        assertEquals(Arrays.asList("A"), a.allowedFlags);
        assertEquals(Arrays.asList("B"), a.allowedSymbols);
        assertEquals(Arrays.asList("B"), a.context.get("common2"));
    }

    @Test
    public void testCreatePlatformConfig() throws ExtenderException {
        AppManifestPlatformConfig appConfig = new AppManifestPlatformConfig();
        appConfig.context.put("a", "valueA");
        appConfig.context.put("b", Arrays.asList("B", "b"));
        PlatformConfig config = ExtenderUtil.createPlatformConfig(appConfig);

        assertEquals("valueA", config.context.getOrDefault("a", "invalid"));
        assertEquals(Arrays.asList("B", "b"), config.context.getOrDefault("b", "invalid"));
    }

    @Test
    public void testSHA256Checksum() throws NoSuchAlgorithmException, FileNotFoundException, IOException {
        try (InputStream is = new FileInputStream("test-data/checksum_sdk/test_sdk.zip")) {
            String calculatedSha = ExtenderUtil.calculateSHA256(is);
            String expectedSha = new String(Files.readAllBytes(Path.of("test-data/checksum_sdk/test_sdk.sha256")), StandardCharsets.UTF_8);
            assertEquals(expectedSha, calculatedSha);
        }
        assertThrows(FileNotFoundException.class, () -> {
            try(InputStream is = new FileInputStream("test-data/checksum_sdk/non-exist.zip")) {
                ExtenderUtil.calculateSHA256(is);
            }
        });
    }

    @Test
    public void testWriteSourceListToTempFile() throws IOException {
        File tmpDir = Files.createTempDirectory("test-source-list").toFile();
        Set<String> sources = Set.of("/path/path1/path2/path3/source1.swift",
            "/path/path4/path2/path3/source2.swift",
            "/path/path1 space/path8/path3 space/source3.swift",
            "/path/path4/path2/path/source4 space.swift",
            "/path/path6/path7 space/path3/source5.swift");

        Set<String> expected = Set.of("/path/path1/path2/path3/source1.swift",
            "/path/path4/path2/path3/source2.swift",
            "/path/path1\\ space/path8/path3\\ space/source3.swift",
            "/path/path4/path2/path/source4\\ space.swift",
            "/path/path6/path7\\ space/path3/source5.swift");
        File resFile = ExtenderUtil.writeSourceFilesListToTmpFile(tmpDir, tmpDir, sources);
        assertTrue(resFile.exists());
        List<String> writtenLines = FileUtils.readLines(resFile, StandardCharsets.UTF_8);
        assertEquals(expected.size(), writtenLines.size());
        assertTrue(expected.containsAll(writtenLines));
        assertTrue(writtenLines.containsAll(expected));
    }

    @Test
    public void testMergeManifests() throws IOException, ExtenderException {
        AppManifestConfiguration appManifest = Extender.loadYaml(null, new File("test-data/appmanifests/app.appmanifest"), AppManifestConfiguration.class);
        ManifestConfiguration ext1 = Extender.loadYaml(null, new File("test-data/appmanifests/ext1.manifest"), ManifestConfiguration.class);
        ManifestConfiguration ext2 = Extender.loadYaml(null, new File("test-data/appmanifests/ext2.manifest"), ManifestConfiguration.class);
        Map<String, Object> res = ExtenderUtil.mergeContexts(ext1.platforms.get("linux").context, ext2.platforms.get("linux").context);
        res = ExtenderUtil.mergeContexts(res, appManifest.platforms.get("linux").context);
        List<String> libs = (List<String>)res.get("libs");
        List<String> symbols = (List<String>)res.get("symbols");
        List<String> excludeSymbols = (List<String>)res.get("excludeSymbols");
        assertTrue(libs.contains("profile"));
        assertTrue(libs.contains("profilerext"));
        assertTrue(libs.contains("profiler_remotery"));

        assertFalse(libs.contains("profile_null"));
        assertFalse(libs.contains("profilerext_null"));
        assertFalse(libs.contains("record_null"));

        assertTrue(symbols.contains("ProfilerExt"));
        assertTrue(symbols.contains("ProfilerBasic"));
        assertTrue(symbols.contains("ProfilerRemotery"));

        assertFalse(excludeSymbols.contains("ProfilerExt"));
        assertFalse(excludeSymbols.contains("ProfilerBasic"));
        assertFalse(excludeSymbols.contains("ProfilerRemotery"));
    }

    @Test
    public void testSanitizeJavacCmdAddsFlag() {
        assertEquals("javac -proc:none Foo.java", ExtenderUtil.sanitizeJavacCmd("javac Foo.java"));
    }

    @Test
    public void testSanitizeJavacCmdWithMultipleArgs() {
        assertEquals("javac -proc:none -source 11 -target 11 Foo.java", ExtenderUtil.sanitizeJavacCmd("javac -source 11 -target 11 Foo.java"));
    }

    @Test
    public void testSanitizeJavacCmdAlreadyHasFlag() {
        String cmd = "javac -proc:none Foo.java";
        assertEquals(cmd, ExtenderUtil.sanitizeJavacCmd(cmd));
    }

    @Test
    public void testSanitizeJavacCmdFlagElsewhere() {
        // -proc:none already present but not at the start — should not add a second one
        String cmd = "javac -source 11 -proc:none Foo.java";
        assertEquals(cmd, ExtenderUtil.sanitizeJavacCmd(cmd));
    }

    @Test
    public void testGetAppManifestContextInteger() throws ExtenderException {
        // Exercised with the minAndroidSdkVersion key, the d8 --min-api value
        AppManifestConfiguration manifest = new AppManifestConfiguration();

        // Engines older than the --min-api change send no context at all, or a context without the
        // key. Both must fall back to the default instead of failing the build.
        assertEquals(Integer.valueOf(21), ExtenderUtil.getAppManifestContextInteger(manifest, "minAndroidSdkVersion", 21));
        manifest.context = new HashMap<>();
        assertEquals(Integer.valueOf(21), ExtenderUtil.getAppManifestContextInteger(manifest, "minAndroidSdkVersion", 21));

        // bob writes the value unquoted, so snakeyaml parses it as an Integer
        manifest.context.put("minAndroidSdkVersion", 24);
        assertEquals(Integer.valueOf(24), ExtenderUtil.getAppManifestContextInteger(manifest, "minAndroidSdkVersion", 21));

        // A quoted value arrives as a String
        manifest.context.put("minAndroidSdkVersion", "24");
        assertEquals(Integer.valueOf(24), ExtenderUtil.getAppManifestContextInteger(manifest, "minAndroidSdkVersion", 21));

        manifest.context.put("minAndroidSdkVersion", "not-a-number");
        assertThrows(ExtenderException.class,
                () -> ExtenderUtil.getAppManifestContextInteger(manifest, "minAndroidSdkVersion", 21));
    }

    @Test
    public void mergeContextsIgnoresEmptyExcludeList() throws Exception {
        Map<String, Object> extension = new HashMap<>();
        extension.put("excludeLibs", null);
        Map<String, Object> result = ExtenderUtil.mergeContexts(Map.of("libs", List.of("foo")), extension);
        assertEquals(List.of("foo"), result.get("libs"));
    }

    @Test
    public void wrongTypesInTheAppManifestAreTheClientsFailure() throws ExtenderException {
        AppManifestConfiguration manifest = new AppManifestConfiguration();
        manifest.context = new HashMap<>();
        manifest.context.put("empty", null);
        assertEquals(true, ExtenderUtil.getAppManifestContextBoolean(manifest, "empty", true));
        assertEquals("x", ExtenderUtil.getAppManifestContextString(manifest, "missing", "x"));

        manifest.context.put("withSymbols", "true");
        manifest.context.put("baseVariant", 123);
        manifest.context.put("buildArtifacts", List.of("engine"));
        AppManifestPlatformConfig platform = new AppManifestPlatformConfig();
        platform.context = new HashMap<>(Map.of("jetifier", "false"));
        manifest.platforms = new HashMap<>(Map.of("android", platform));

        BuildFailedException e = assertThrows(BuildFailedException.class,
                () -> ExtenderUtil.getAppManifestContextBoolean(manifest, "withSymbols", true));
        assertEquals("Error in app.manifest: 'withSymbols' must be a boolean, got String.", e.getOutput());
        // a yaml anchor can make a list contain itself
        List<Object> recursive = new ArrayList<>();
        recursive.add(List.of(recursive));
        manifest.context.put("debugSourcePath", recursive);
        for (String name : List.of("baseVariant", "buildArtifacts", "debugSourcePath")) {
            e = assertThrows(BuildFailedException.class,
                    () -> ExtenderUtil.getAppManifestContextString(manifest, name, null));
            assertTrue(e.getOutput().contains("'" + name + "' must be a string"), e.getOutput());
        }
        assertThrows(BuildFailedException.class,
                () -> ExtenderUtil.getAppManifestBoolean(manifest, "armv7-android", "jetifier", true));
    }

    @Test
    public void mergeContextsNamesTheKeyOfAnInvalidList() {
        BuildFailedException e = assertThrows(BuildFailedException.class,
                () -> ExtenderUtil.mergeContexts(Map.of(), Map.of("jetifier", List.of(true))));
        assertTrue(e.getOutput().contains("Key jetifier"), e.getOutput());
    }
}
