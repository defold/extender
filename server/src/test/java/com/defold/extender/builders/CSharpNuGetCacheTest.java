package com.defold.extender.builders;

import java.nio.file.Files;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Path;
import java.util.HashMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.defold.extender.BuildFailedException;
import com.defold.extender.TemplateExecutor;
import com.defold.extender.process.ProcessExecutor;
import com.defold.extender.process.SandboxPolicy;

/**
 * The split that keeps one C# build from leaving a binary the next one runs or links: the cache a
 * build restores into is its own, and the cache it shares with other builds is read-only.
 */
public class CSharpNuGetCacheTest {

    @Test
    public void perJobCacheIsWritableAndExecutable(@TempDir Path root) {
        File perJob = root.resolve("job/.nuget").toFile();
        SandboxPolicy policy = CSharpBuilder.dotnetPolicy(perJob, null, root.resolve("job/.dotnet").toFile());

        // ilc is restored into this cache and then executed out of it
        assertEquals(1, policy.readWriteExecPaths().size(), policy.toString());
        assertTrue(policy.readWriteExecPaths().contains(perJob.getAbsolutePath()), policy.toString());
        assertEquals(perJob.getAbsolutePath(), policy.env().get("NUGET_PACKAGES"));
        // the restore needs the network
        assertEquals(SandboxPolicy.Network.ALL, policy.network());
    }

    @Test
    public void sharedCacheIsOnlyEverReadable(@TempDir Path root) {
        File perJob = root.resolve("job/.nuget").toFile();
        File shared = root.resolve("shared").toFile();
        SandboxPolicy policy = CSharpBuilder.dotnetPolicy(perJob, shared, root.resolve("job/.dotnet").toFile());

        assertTrue(policy.readOnlyPaths().contains(shared.getAbsolutePath()), policy.toString());
        assertFalse(policy.readWritePaths().contains(shared.getAbsolutePath()), policy.toString());
        assertFalse(policy.readWriteExecPaths().contains(shared.getAbsolutePath()), policy.toString());
        // NuGet reads packages from a fallback folder and never writes to one
        assertEquals(shared.getAbsolutePath(), policy.env().get("NUGET_FALLBACK_PACKAGES"));
    }

    @Test
    public void withoutASharedCacheNothingIsGrantedOrAnnounced(@TempDir Path root) {
        File perJob = root.resolve("job/.nuget").toFile();
        SandboxPolicy policy = CSharpBuilder.dotnetPolicy(perJob, null, root.resolve("job/.dotnet").toFile());

        assertTrue(policy.readOnlyPaths().isEmpty(), policy.toString());
        assertNull(policy.env().get("NUGET_FALLBACK_PACKAGES"));
    }

    /**
     * libRuntime.WorkstationGC.a references do_vxsort_avx2, which lives in its own archive that the
     * runtime pack ships for the x64 runtime identifiers only. Adding it for Windows alone left
     * osx-x64 and linux-x64 with an undefined symbol at link time.
     */
    @Test
    public void writeXorExecuteIsOffSoTheFileSizeLimitDoesNotKillDotnet(@TempDir Path root) {
        // W^X double mapping ftruncates a memfd past RLIMIT_FSIZE: dotnet dies with SIGXFSZ (153)
        SandboxPolicy policy = CSharpBuilder.dotnetPolicy(root.resolve("job/build/.nuget").toFile(), null,
                root.resolve("job/.dotnet").toFile());
        assertEquals("0", policy.env().get("DOTNET_EnableWriteXorExecute"));
        assertNull(policy.maxFileSizeBytes());
    }

    @Test
    public void vxsortIsLinkedForX64TargetsOnly(@TempDir Path root) throws Exception {
        assertTrue(linkFlagsFor("x86_64-osx", root).contains("libRuntime.VxsortEnabled.a"));
        assertTrue(linkFlagsFor("x86_64-linux", root).contains("libRuntime.VxsortEnabled.a"));
        assertTrue(linkFlagsFor("x86_64-win32", root).contains("Runtime.VxsortEnabled.lib"));
        assertFalse(linkFlagsFor("arm64-osx", root).contains("VxsortEnabled"));
        assertFalse(linkFlagsFor("arm64-ios", root).contains("VxsortEnabled"));
        assertFalse(linkFlagsFor("arm64-android", root).contains("VxsortEnabled"));
    }

    /**
     * The runtime's System.Native layer (console, file and signal I/O) is its own archive; without
     * it a Linux link ends in "undefined symbol: SystemNative_Write" and the like.
     */
    @Test
    public void systemNativeIsLinkedOnLinux(@TempDir Path root) throws Exception {
        assertTrue(linkFlagsFor("x86_64-linux", root).contains("libSystem.Native.a"));
        assertTrue(linkFlagsFor("arm64-linux", root).contains("libSystem.Native.a"));
        assertFalse(linkFlagsFor("x86_64-win32", root).contains("System.Native"));
    }

    @Test
    public void elfTargetsKeepTheModulesSection(@TempDir Path root) throws Exception {
        for (String platform : new String[] {"arm64-android", "armv7-android", "x86_64-android", "x86_64-linux", "arm64-linux"}) {
            assertTrue(linkFlagsFor(platform, root).contains("-Wl,-z,nostart-stop-gc"), platform);
        }
        for (String platform : new String[] {"arm64-osx", "x86_64-osx", "arm64-ios", "x86_64-win32"}) {
            assertFalse(linkFlagsFor(platform, root).contains("nostart-stop-gc"), platform);
        }
    }

    private static String linkFlagsFor(String platform, Path buildDir) throws Exception {
        java.util.Map<String, Object> context = new java.util.HashMap<>();
        CSharpBuilder.updateContext(platform, buildDir.toFile(), context);
        return String.join(" ", (java.util.List<String>) context.get("linkFlags"));
    }

    @Test
    public void onlyPackagesThatDoNotResolveAreTheProjectsRestoreErrors(@TempDir Path job) throws Exception {
        Path assets = job.resolve("project.assets.json");
        assertTrue(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "the restore did not run");

        Files.writeString(assets, "{\"version\": 3}");
        assertFalse(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "the code does not compile");
        Files.writeString(assets, "{\"logs\": [{\"code\": \"NU1101\", \"level\": \"Error\"}, {\"code\": \"NU1903\", \"level\": \"Warning\"}]}");
        assertFalse(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "unknown package");
        Files.writeString(assets, "{\"logs\": [{\"code\": \"NU1903\", \"level\": \"Error\", \"libraryId\": \"Microsoft.DotNet.ILCompiler\"}]}");
        assertFalse(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "the extension turns warnings into errors");

        Files.writeString(assets, "{\"logs\": [{\"code\": \"NU1101\", \"level\": \"Error\"}, {\"code\": \"NU1301\", \"level\": \"Error\"}]}");
        assertTrue(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "NuGet is unreachable");
        Files.writeString(assets, "{\"logs\": [{\"code\": \"NU1101\", \"level\": \"Error\", \"libraryId\": \"Microsoft.DotNet.ILCompiler\"}]}");
        assertTrue(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "a package of the .NET SDK");
        Files.writeString(assets, "{\"logs\": [{\"code\": \"Undefined\", \"level\": \"Error\"}]}");
        assertTrue(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "a failed package download");
        Files.writeString(assets, "{\"logs\": [");
        assertTrue(CSharpBuilder.isServerRestoreFailure(job.toFile(), assets.toFile()), "truncated file");
    }

    @Test
    public void platformWithoutDotnetSupportIsTheProjectsFailure(@TempDir Path job) throws Exception {
        CSharpBuilder builder = new CSharpBuilder(new ProcessExecutor(), new TemplateExecutor(), new HashMap<>());
        builder.setPlatform("wasm-web");
        InvocationTargetException e = assertThrows(InvocationTargetException.class, () -> {
            var run = CSharpBuilder.class.getDeclaredMethod("runDotnet", File.class, String.class);
            run.setAccessible(true);
            run.invoke(builder, job.resolve("ext.csproj").toFile(), "wasm-web");
        });
        assertInstanceOf(BuildFailedException.class, e.getCause());
    }
}
