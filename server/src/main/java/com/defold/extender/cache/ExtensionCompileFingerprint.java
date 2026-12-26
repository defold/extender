package com.defold.extender.cache;

import com.defold.extender.ExtenderConst;
import com.defold.extender.Version;
import com.defold.extender.cache.NotCacheableException.Reason;
import com.defold.extender.process.CommandLineTokenizer;
import com.defold.extender.process.ProcessSandbox;
import com.defold.extender.services.DataCacheService;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Fingerprints compilation inputs, reading an unchanged file once per job. Unknown actions use the normal compiler. */
public final class ExtensionCompileFingerprint {
    public record Keys(String family, String direct, List<List<String>> probes, List<Path> dependencyRoots) {}

    private record FileDigest(Map<String, Object> version, String hash, boolean unsafe) {}

    private static final List<String> SEARCH_OPTIONS = List.of("-I", "-isystem", "-iquote", "-idirafter", "-F", "-iframework");
    // Assemblers ignore the case of a directive, and the preprocessor leaves adjacent literals apart.
    private static final Pattern ASSEMBLER_INCLUDE = Pattern.compile("(?i)\\.inc(?:(?:bin|lude)\\b|\"\\s*\")");
    private static final List<String> COMPILE_FLAGS = List.of("-fpic", "-fPIC", "-ffunction-sections", "-fdata-sections",
            "-fstack-protector", "-fstack-protector-strong", "-fomit-frame-pointer", "-fno-omit-frame-pointer",
            "-fno-strict-aliasing", "-funwind-tables", "-fno-exceptions", "-fexceptions", "-fno-rtti", "-frtti",
            "-fno-unwind-tables", "-fno-threadsafe-statics", "-fno-unused-command-line-argument", "-fpermissive",
            "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-fdebug-compilation-dir=.", "-pipe", "-pthread",
            "-Wa,--noexecstack", "-nostdinc++", "-Wno-error", "-ansi", "--ansi", "-msimd128",
            "-ffp-contract=off", "-fno-fast-math", "-mno-nontrapping-fptoint");
    private static final List<String> COMPILER_ENVIRONMENT = List.of("PATH", "LANG", "LC_ALL", "LC_CTYPE",
            "SOURCE_DATE_EPOCH", "CC", "CXX", "SDKROOT", "SYSROOT");
    private static final List<String> UNSUPPORTED_ENVIRONMENT = List.of("CPATH", "C_INCLUDE_PATH", "CPLUS_INCLUDE_PATH",
            "OBJC_INCLUDE_PATH", "COMPILER_PATH", "GCC_EXEC_PREFIX", "CCC_OVERRIDE_OPTIONS",
            "CLANG_CONFIG_FILE_USER_DIR", "CLANG_CONFIG_FILE_SYSTEM_DIR");
    private static final List<String> WEB_ENVIRONMENT = List.of("EM_CONFIG", "EM_CACHE", "EMSDK", "EMSDK_PYTHON",
            "EMSDK_NODE", "EM_LLVM_ROOT", "EMCC_STRICT");
    private static final List<String> UNSUPPORTED_WEB_ENVIRONMENT = List.of("EMCC_CFLAGS", "EMMAKEN_CFLAGS",
            "EM_COMPILER_WRAPPER", "EMCC_FORCE_STDLIBS", "EMCC_ONLY_FORCED_STDLIBS", "EMCC_LOCAL_PORTS",
            "EMCC_AUTODEBUG", "EMMAKEN_JUST_CONFIGURE");
    private final Path job;
    private final Path upload;
    private final Path sdk;
    private final String sdkVersion;
    private final String toolchainId;
    private final String platform;
    private final Map<String, String> environment;
    private final Map<Path, FileDigest> files = new HashMap<>();

    public ExtensionCompileFingerprint(Path job, Path upload, Path sdk, String sdkVersion,
            String toolchainId, Map<String, String> environment, String platform) {
        this.job = job.toAbsolutePath().normalize();
        this.upload = upload.toAbsolutePath().normalize();
        this.sdk = sdk.toAbsolutePath().normalize();
        this.sdkVersion = sdkVersion;
        this.toolchainId = toolchainId;
        this.platform = platform;
        Map<String, String> inherited = new HashMap<>(System.getenv());
        inherited.putAll(environment);
        this.environment = new TreeMap<>();
        for (String name : COMPILER_ENVIRONMENT) {
            if (inherited.containsKey(name)) {
                this.environment.put(name, inherited.get(name));
            }
        }
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            if (entry.getKey().startsWith("NDK_") || entry.getKey().startsWith("ANDROID_")
                    || entry.getKey().equals("DYNAMO_HOME")) {
                this.environment.put(entry.getKey(), entry.getValue());
            }
        }
        for (String name : UNSUPPORTED_ENVIRONMENT) {
            if (!inherited.getOrDefault(name, "").isBlank()) {
                this.environment.put(name, inherited.get(name));
            }
        }
        if (isWebPlatform(platform)) {
            for (Map.Entry<String, String> entry : inherited.entrySet()) {
                if (WEB_ENVIRONMENT.contains(entry.getKey()) || entry.getKey().startsWith("EMSCRIPTEN_")
                        || UNSUPPORTED_WEB_ENVIRONMENT.contains(entry.getKey())) {
                    this.environment.put(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    public static boolean isWebPlatform(String platform) {
        return "wasm-web".equals(platform) || "wasm_pthread-web".equals(platform);
    }

    public Keys keys(String extension, List<String> compileCommands, List<String> objectPaths,
            List<Path> sources, String archiveTemplate) throws IOException, NotCacheableException {
        if (toolchainId == null || toolchainId.isBlank() || sdkVersion == null || !sdkVersion.matches("[0-9a-fA-F]{40}") || compileCommands.isEmpty()
                || compileCommands.size() != objectPaths.size() || compileCommands.size() != sources.size()) {
            throw new NotCacheableException(Reason.COMMAND, "no compile commands for a released SDK");
        }
        if (UNSUPPORTED_ENVIRONMENT.stream().anyMatch(environment::containsKey)
                || isWebPlatform(platform) && UNSUPPORTED_WEB_ENVIRONMENT.stream()
                        .anyMatch(name -> !environment.getOrDefault(name, "").isBlank())) {
            throw new NotCacheableException(Reason.ENVIRONMENT, "a variable that changes the compiler search paths or flags");
        }
        if (isWebPlatform(platform) && !hasOnlyCaches(ProcessSandbox.jobHome(job))) {
            // em++ and emar run in Python, which loads modules that a job has in its HOME.
            throw new NotCacheableException(Reason.HOME, "files in HOME");
        }
        MessageDigest family = digest();
        add(family, "extension-compile-v2");
        add(family, Version.gitVersion);
        add(family, extension);
        add(family, sdkVersion);
        add(family, toolchainId);
        add(family, archiveTemplate);
        if (isWebPlatform(platform)) {
            add(family, platform);
        }
        for (Map.Entry<String, String> entry : environment.entrySet()) {
            add(family, entry.getKey());
            add(family, entry.getKey().equals("DYNAMO_HOME") ? pathName(Path.of(entry.getValue())) : entry.getValue());
        }
        if (isWebPlatform(platform) && environment.containsKey("EM_CONFIG")) {
            Path configuration = absolute(Path.of(environment.get("EM_CONFIG")));
            if (!Files.isRegularFile(configuration, LinkOption.NOFOLLOW_LINKS)) {
                throw new NotCacheableException(Reason.ENVIRONMENT, "EM_CONFIG");
            }
            add(family, fileDigest(configuration).hash());
        }
        MessageDigest search = digest();
        List<List<String>> probes = new ArrayList<>();
        List<Path> searchDirectories = new ArrayList<>();
        // Quoted includes can reach any upload file through the default upload-root include path.
        searchDirectories.add(upload);
        for (int index = 0; index < compileCommands.size(); index++) {
            List<String> args;
            try {
                args = CommandLineTokenizer.parse(compileCommands.get(index));
            } catch (IllegalArgumentException e) {
                throw new NotCacheableException(Reason.COMMAND, "unreadable compile command");
            }
            if (args.isEmpty() || !(isWebPlatform(platform)
                    ? args.getFirst().matches("(?:.*[/\\\\])?(?:em\\+\\+|emcc)(?:\\.bat|\\.py|\\.exe)?")
                    : args.getFirst().matches(".*(?:clang\\+\\+|clang|g\\+\\+|gcc)(?:\\.exe)?"))) {
                throw new NotCacheableException(Reason.COMMAND, "compiler");
            }
            Path compiler = resolveExecutable(args.getFirst());
            if (compiler == null) {
                throw new NotCacheableException(Reason.COMMAND, "compiler not found");
            }
            add(family, args.getFirst());
            add(family, pathName(compiler));
            Path source = absolute(sources.get(index));
            if (!within(job, source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
                throw new NotCacheableException(Reason.FILE, pathName(source));
            }
            FileDigest sourceDigest = fileDigest(source);
            if (sourceDigest.unsafe()) {
                throw new NotCacheableException(Reason.TIME_OR_INCLUDE_MARKER, pathName(source));
            }
            add(family, pathName(source));
            add(family, sourceDigest.hash());
            searchDirectories.add(source.getParent());
            List<String> probe = new ArrayList<>();
            probe.add(args.getFirst());
            boolean compile = false;
            boolean output = false;
            boolean input = false;
            for (int i = 1; i < args.size(); i++) {
                String argument = args.get(i);
                if (argument.startsWith("@")) {
                    throw new NotCacheableException(Reason.FLAG, argument);
                }
                if (hasTimeMacro(argument)) {
                    throw new NotCacheableException(Reason.TIME_OR_INCLUDE_MARKER, argument);
                }
                if (argument.equals("-c")) {
                    compile = true;
                    continue;
                }
                if (isWebPlatform(platform) && (argument.equals("-s") || argument.matches("-s[A-Z_].*"))) {
                    String setting = argument.equals("-s") ? ++i < args.size() ? args.get(i) : "" : argument.substring(2);
                    if (!setting.matches("DISABLE_EXCEPTION_CATCHING=[01]")) {
                        throw new NotCacheableException(Reason.FLAG, "-s " + setting);
                    }
                    add(family, "-s" + setting);
                    probe.add("-s");
                    probe.add(setting);
                    continue;
                }
                if (argument.equals("-o") || argument.startsWith("-o")) {
                    String target = argument.equals("-o") ? ++i < args.size() ? args.get(i) : "" : argument.substring(2);
                    if (!absolute(Path.of(target)).equals(absolute(Path.of(objectPaths.get(index))))) {
                        throw new NotCacheableException(Reason.COMMAND, "unexpected output");
                    }
                    output = true;
                    continue;
                }
                String searchOption = searchOption(argument);
                if (searchOption != null) {
                    String location = argument.equals(searchOption) ? ++i < args.size() ? args.get(i) : "" : argument.substring(searchOption.length());
                    if (location.isEmpty()) {
                        throw new NotCacheableException(Reason.FLAG, argument);
                    }
                    add(search, searchOption);
                    Path directory = absolute(Path.of(location));
                    add(search, pathName(directory));
                    searchDirectories.add(directory);
                    probe.add(searchOption);
                    probe.add(location);
                    continue;
                }
                if (argument.equals("-include") || argument.equals("-imacros")) {
                    // These may be resolved through search paths. The conservative direct tree covers job inputs.
                    if (++i >= args.size()) {
                        throw new NotCacheableException(Reason.FLAG, argument);
                    }
                    String location = args.get(i);
                    Path forced = absolute(Path.of(location));
                    if (!within(job, forced) || !Files.isRegularFile(forced)) {
                        throw new NotCacheableException(Reason.FILE, pathName(forced));
                    }
                    FileDigest forcedDigest = fileDigest(forced);
                    if (forcedDigest.unsafe()) {
                        throw new NotCacheableException(Reason.TIME_OR_INCLUDE_MARKER, pathName(forced));
                    }
                    add(family, argument);
                    add(family, pathName(forced));
                    add(search, forcedDigest.hash());
                    searchDirectories.add(forced.getParent());
                    probe.add(argument);
                    probe.add(location);
                    continue;
                }
                if (argument.equals("-ffile-prefix-map=" + job + "=.")
                        || argument.equals("-ffile-prefix-map=" + job.toString().replace('\\', '/') + "=.")) {
                    add(family, "-ffile-prefix-map=$JOB=.");
                } else if (argument.startsWith("-ffile-prefix-map=")) {
                    throw new NotCacheableException(Reason.FLAG, argument);
                } else if (!argument.startsWith("-")) {
                    if (!absolute(Path.of(argument)).equals(source)) {
                        // Separate operands such as -x c and --sysroot PATH are declined conservatively.
                        throw new NotCacheableException(Reason.FLAG, argument);
                    }
                    input = true;
                    add(family, pathName(source));
                } else {
                    if (!supportedCompileFlag(argument)) {
                        throw new NotCacheableException(Reason.FLAG, argument);
                    }
                    add(family, argument);
                }
                probe.add(argument);
            }
            if (!compile || !output || !input) {
                throw new NotCacheableException(Reason.COMMAND, "no input, output or -c");
            }
            // A pragma keeps the name of a macro: the text has to hold the definitions too.
            probe.add("-dD");
            probe.add("-E");
            probes.add(List.copyOf(probe));
        }
        String ndk = environment.getOrDefault("NDK_PATH", "");
        for (Path directory : searchDirectories.stream().distinct().sorted().toList()) {
            add(search, pathName(directory));
            if (directory.startsWith(sdk)) {
                // Defold SDK content is identified by its immutable SHA.
                continue;
            }
            if (!within(job, directory) && (ndk.isBlank() || !within(absolute(Path.of(ndk)), directory))) {
                throw new NotCacheableException(Reason.FILE, "include directory outside the job");
            }
            add(search, directoryDigest(directory));
        }
        String familyKey = hex(family);
        add(search, familyKey);
        // The SDK SHA and the builder's toolchain ID cover the installed platform headers.
        searchDirectories.add(sdk);
        List<String> toolchainRoots = isWebPlatform(platform)
                ? List.of("EMSCRIPTEN_SDK", "EMSDK") : List.of("ANDROID_NDK_PATH");
        for (String name : toolchainRoots) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank() && Path.of(value).isAbsolute()) {
                searchDirectories.add(Path.of(value).normalize());
            }
        }
        if (isWebPlatform(platform) && System.getenv("EMSCRIPTEN_CACHE") != null) {
            Path cache = Path.of(System.getenv("EMSCRIPTEN_CACHE"));
            if (cache.isAbsolute()) {
                searchDirectories.add(cache.resolve("sysroot").normalize());
            }
        }
        return new Keys(familyKey, hex(search), List.copyOf(probes), searchDirectories.stream().distinct().toList());
    }

    /**
     * What the compiler read or looked up for each source according to its depfile: the names, and
     * for the files of the job a hash of the content.
     */
    public List<SortedMap<String, String>> readFiles(Keys keys, List<Path> depfiles) throws NotCacheableException {
        List<SortedMap<String, String>> result = new ArrayList<>();
        // The sources of an extension read mostly the same files, and no command of the job runs meanwhile.
        Map<String, Map.Entry<String, String>> known = new HashMap<>();
        for (Path depfile : depfiles) {
            result.add(readFiles(keys, depfile, known));
        }
        return result;
    }

    private SortedMap<String, String> readFiles(Keys keys, Path depfile, Map<String, Map.Entry<String, String>> known) throws NotCacheableException {
        // A compiler-generated Make rule with a fixed target. Decline unfamiliar Make
        // escaping instead of guessing which file the compiler actually opened.
        int limit = 4 * 1024 * 1024;
        try (InputStream input = Files.newInputStream(depfile, LinkOption.NOFOLLOW_LINKS)) {
            byte[] bytes = input.readNBytes(limit + 1);
            String rule = new String(bytes, StandardCharsets.UTF_8)
                    .replace("\\\r\n", " ").replace("\\\n", " ").strip();
            if (bytes.length > limit || !rule.startsWith("extender: ") || rule.indexOf('\n') >= 0
                    || rule.indexOf('\\') >= 0 || rule.indexOf('$') >= 0 || rule.indexOf('#') >= 0) {
                throw new NotCacheableException(Reason.UNCOVERED_HEADER, "unreadable dependency file");
            }
            SortedMap<String, String> result = new TreeMap<>();
            for (String name : rule.substring("extender: ".length()).strip().split("\\s+")) {
                Map.Entry<String, String> checked = known.get(name);
                if (checked != null) {
                    result.put(checked.getKey(), checked.getValue());
                    continue;
                }
                Path path = job.resolve(name);
                Path normalized = path.normalize();
                if (keys.dependencyRoots().stream().noneMatch(normalized::startsWith)
                        || normalized.equals(upload.resolve(DataCacheService.FILE_CACHE_INFO_FILE))
                        || normalized.equals(upload.resolve(ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME))
                        || !path.toRealPath().equals(normalized)) {
                    throw new NotCacheableException(Reason.UNCOVERED_HEADER, shownName(normalized));
                }
                // The SDK SHA and the toolchain ID cover the files outside the job.
                boolean ofJob = normalized.startsWith(job) && !normalized.startsWith(sdk);
                checked = Map.entry(pathName(normalized), ofJob ? hashInKeys(normalized) : "");
                known.put(name, checked);
                result.put(checked.getKey(), checked.getValue());
            }
            return result;
        } catch (IOException | IllegalArgumentException e) {
            throw new NotCacheableException(Reason.UNCOVERED_HEADER, "unreadable dependency");
        }
    }

    private String hashInKeys(Path path) throws IOException, NotCacheableException {
        FileDigest hashed = files.get(path);
        // Compares the change time too: the file may have been another one for a while.
        if (hashed == null || !hashed.equals(fileDigest(path))) {
            throw new NotCacheableException(Reason.UNCOVERED_HEADER, pathName(path));
        }
        if (hashed.unsafe()) {
            throw new NotCacheableException(Reason.TIME_OR_INCLUDE_MARKER, pathName(path));
        }
        return hashed.hash();
    }

    /**
     * The key of the same extension in any project: the text the preprocessor gives and the files it
     * read. The text alone is not what the compiler sees, as pragmas and conditions leave no trace in it.
     */
    public String effective(Keys keys, List<Path> preprocessedOutputs, List<SortedMap<String, String>> readFiles)
            throws IOException, NotCacheableException {
        if (keys.probes().size() != preprocessedOutputs.size()) {
            throw new IllegalArgumentException("One preprocessed output is required per compile action");
        }
        MessageDigest result = digest();
        add(result, keys.family());
        for (Path output : preprocessedOutputs) {
            add(result, Long.toString(Files.size(output)));
            try (InputStream input = Files.newInputStream(output)) {
                if (digestFile(input, result)) {
                    throw new NotCacheableException(Reason.TIME_OR_INCLUDE_MARKER, null);
                }
            }
        }
        for (SortedMap<String, String> source : readFiles) {
            add(result, Integer.toString(source.size()));
            for (Map.Entry<String, String> file : source.entrySet()) {
                add(result, file.getKey());
                add(result, file.getValue());
            }
        }
        return hex(result);
    }

    // Nothing confines the server when it reads a path that an upload names or has put a link at.
    private static boolean within(Path root, Path path) throws IOException {
        return path.startsWith(root) && (!Files.exists(path) || path.toRealPath().startsWith(root.toRealPath()));
    }

    private String directoryDigest(Path directory) throws IOException, NotCacheableException {
        if (!Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            return "missing";
        }
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new NotCacheableException(Reason.FILE, shownName(directory));
        }
        MessageDigest result = digest();
        try (Stream<Path> entries = Files.walk(directory)) {
            for (Path path : entries.sorted(Comparator.comparing(p -> directory.relativize(p).toString())).toList()) {
                if (Files.isSymbolicLink(path)) {
                    throw new NotCacheableException(Reason.FILE, shownName(path));
                }
                if (path.equals(upload.resolve(DataCacheService.FILE_CACHE_INFO_FILE))
                        || path.equals(upload.resolve(ExtenderConst.SOURCE_CODE_ARCHIVE_MAGIC_NAME))) {
                    continue;
                }
                add(result, slashes(directory.relativize(path)));
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    add(result, "directory");
                } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    add(result, fileDigest(path).hash());
                } else {
                    throw new NotCacheableException(Reason.FILE, shownName(path));
                }
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        return hex(result);
    }

    private static boolean hasOnlyCaches(Path home) throws IOException {
        if (!Files.exists(home, LinkOption.NOFOLLOW_LINKS)) {
            return true;
        }
        if (!Files.isDirectory(home, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        try (Stream<Path> entries = Files.list(home)) {
            return entries.allMatch(entry -> entry.getFileName().toString().equals(".cache"));
        }
    }

    private FileDigest fileDigest(Path path) throws IOException {
        // Unlike the modification time, the change time of a file cannot be set by a command of the job.
        Map<String, Object> version = path.getFileSystem().supportedFileAttributeViews().contains("unix")
                ? Files.readAttributes(path, "unix:ino,ctime") : null;
        FileDigest cached = files.get(path);
        if (cached != null && version != null && version.equals(cached.version())) {
            return cached;
        }
        MessageDigest result = digest();
        boolean unsafe;
        try (InputStream input = Files.newInputStream(path)) {
            unsafe = digestFile(input, result);
        }
        FileDigest value = new FileDigest(version, hex(result), unsafe);
        files.put(path, value);
        return value;
    }

    private Path resolveExecutable(String executable) throws IOException {
        Path candidate = absolute(Path.of(executable));
        if (Files.isRegularFile(candidate)) {
            return candidate.toRealPath();
        }
        for (String directory : environment.getOrDefault("PATH", "").split(File.pathSeparator)) {
            candidate = Path.of(directory).resolve(executable);
            if (Files.isRegularFile(candidate)) {
                return candidate.toRealPath();
            }
        }
        return null;
    }

    private Path absolute(Path path) {
        return (path.isAbsolute() ? path : job.resolve(path)).toAbsolutePath().normalize();
    }

    private String pathName(Path path) {
        Path absolute = absolute(path);
        if (absolute.startsWith(sdk)) {
            return "$SDK/" + slashes(sdk.relativize(absolute));
        }
        if (absolute.startsWith(job)) {
            return "$JOB/" + slashes(job.relativize(absolute));
        }
        return slashes(absolute);
    }

    // A backslash is a part of the name where it does not separate directories.
    private static String slashes(Path path) {
        return path.toString().replace(File.separatorChar, '/');
    }

    // The log of the job shows this.
    private String shownName(Path path) {
        return path.startsWith(job) ? pathName(path) : "outside the job";
    }

    private static String searchOption(String argument) {
        for (String option : SEARCH_OPTIONS) {
            if (argument.startsWith(option)) {
                return option;
            }
        }
        return null;
    }

    private boolean supportedCompileFlag(String argument) {
        if (argument.startsWith("-isysroot=") || argument.startsWith("--sysroot=")) {
            Path sysroot = Path.of(argument.substring(argument.indexOf('=') + 1));
            return sysroot.isAbsolute() && !absolute(sysroot).startsWith(job);
        }
        return COMPILE_FLAGS.contains(argument) || argument.matches("-(?:[DU].+|O[0-3szg]|Ofast|g(?:[0-3]|dwarf-[2-5])?"
                + "|W[\\w=+-]+|m(?:arch|cpu|tune)=[\\w.+-]+|std=[\\w+]+|stdlib=[\\w+]+|ferror-limit=\\d+)");
    }

    private static boolean hasTimeMacro(String text) {
        return text.contains("__TIME__") || text.contains("__DATE__") || text.contains("__TIMESTAMP__");
    }

    private static boolean digestFile(InputStream input, MessageDigest result) throws IOException {
        byte[] buffer = new byte[16 * 1024];
        int count;
        String tail = "";
        boolean unsafe = false;
        while ((count = input.read(buffer)) != -1) {
            result.update(buffer, 0, count);
            String text = tail + new String(buffer, 0, count, StandardCharsets.ISO_8859_1);
            unsafe |= hasTimeMacro(text) || ASSEMBLER_INCLUDE.matcher(text).find();
            tail = text.substring(Math.max(0, text.length() - 32));
        }
        return unsafe;
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void add(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(java.nio.ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }

    private static String hex(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }
}
