package com.defold.extender.services;

import com.defold.extender.BuildFailedException;
import com.defold.extender.ExtenderException;
import com.defold.extender.TestUtils;
import com.defold.extender.cache.CacheEntry;
import com.defold.extender.cache.DataCache;
import com.defold.extender.cache.DataCacheFactory;
import com.defold.extender.cache.LocalDiskDataCache;
import com.defold.extender.cache.info.CacheInfoFileParser;
import com.defold.extender.cache.info.CacheInfoFileWriter;
import com.defold.extender.cache.info.CacheInfoWrapper;
import com.defold.extender.services.DataCacheService.DataCacheServiceInfo;
import com.defold.extender.cache.CacheKeyGenerator;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class DataCacheServiceTest {

    private static final int fileThreshold = 5;

    // private DataCacheFactory createDataCacheFactoryWithS3Store() {
    //     return new DataCacheFactory(
    //             true,
    //             "S3",
    //             "",
    //             "",
    //             "defold-extender-cache-dev");
    // }

    // @Test
    // @Ignore
    // public void testUploadingToS3Cache() throws Exception {
    //     final DataCacheService dataCacheService = new DataCacheService(
    //             new CacheKeyGenerator(),
    //             new CacheInfoFileParser(),
    //             new CacheInfoFileWriter(),
    //             createDataCacheFactoryWithS3Store(),
    //             true,
    //             fileThreshold);

    //     File uploadDirectory = new File(ClassLoader.getSystemResource("upload").toURI());
    //     dataCacheService.cacheFiles(uploadDirectory);
    // }

    // @Test
    // @Ignore
    // public void testQueryS3Cache() throws Exception {
    //     final DataCacheService dataCacheService = new DataCacheService(
    //             new CacheKeyGenerator(),
    //             new CacheInfoFileParser(),
    //             new CacheInfoFileWriter(),
    //             createDataCacheFactoryWithS3Store(),
    //             true,
    //             fileThreshold);

    //     final File sourceInfoFile = new File(ClassLoader.getSystemResource("upload/"+DataCacheService.FILE_CACHE_INFO_FILE).toURI());
    //     final ByteArrayOutputStream outputStream = new ByteArrayOutputStream();

    //     dataCacheService.queryCache(new FileInputStream(sourceInfoFile), outputStream);

    //     System.out.println(">>> JSON:\n" + new String(outputStream.toByteArray()));
    // }

    // @Test
    // @Ignore
    // public void testDownloadingFromS3Cache() throws Exception {
    //     final DataCacheService dataCacheService = new DataCacheService(
    //             new CacheKeyGenerator(),
    //             new CacheInfoFileParser(),
    //             new CacheInfoFileWriter(),
    //             createDataCacheFactoryWithS3Store(),
    //             true,
    //             fileThreshold);

    //     final File uploadDirectory = Files.createTempDirectory("extenderTest").toFile();
    //     final File sourceInfoFile = new File(ClassLoader.getSystemResource("upload/"+DataCacheService.FILE_CACHE_INFO_FILE).toURI());
    //     final File targetInfoFile = new File(uploadDirectory.getPath() + "/" + DataCacheService.FILE_CACHE_INFO_FILE);

    //     // Copy cache info file to upload directory
    //     Files.copy(sourceInfoFile.toPath(), targetInfoFile.toPath(), StandardCopyOption.REPLACE_EXISTING);

    //     dataCacheService.getCachedFiles(uploadDirectory);

    //     System.out.println(">>> Upload directory: " + uploadDirectory.getAbsolutePath());
    // }

    @Test
    public void testCachingFiles() throws Exception {
        final DataCache dataCache = mock(DataCache.class);

        final DataCacheFactory dataCacheFactory = mock(DataCacheFactory.class);
        when(dataCacheFactory.createCache()).thenReturn(dataCache);

        final DataCacheService dataCacheService = new DataCacheService(
                new CacheKeyGenerator(),
                new CacheInfoFileParser(),
                mock(CacheInfoFileWriter.class),
                dataCacheFactory,
                true,
                fileThreshold);

        File uploadDirectory = new File(ClassLoader.getSystemResource("upload").toURI());
        dataCacheService.cacheFiles(uploadDirectory);

        // Verify that 3 files were cached
        verify(dataCache, times(3)).put(anyString(), any(File.class));

        // Verify that correct cache keys and file names were used
        for (CacheEntry entry : TestUtils.CACHE_ENTRIES) {
            ArgumentCaptor<File> argument = ArgumentCaptor.forClass(File.class);
            verify(dataCache).put(eq(entry.getKey()), argument.capture());
            assertTrue(argument.getValue().getPath().endsWith(entry.getPath()));
        }
    }

    @Test
    public void testDownloadNoCacheInfoFile() throws IOException, ExtenderException {
        final DataCacheFactory dataCacheFactory = mock(DataCacheFactory.class);
        final CacheInfoFileParser cacheInfoFileParser = mock(CacheInfoFileParser.class);

        final DataCacheService dataCacheService = new DataCacheService(
                new CacheKeyGenerator(),
                cacheInfoFileParser,
                new CacheInfoFileWriter(),
                dataCacheFactory,
                true,
                fileThreshold);

        final File tmpDir = Files.createTempDirectory("extenderTest").toFile();
        tmpDir.deleteOnExit();

        // If no cache file is present in directory root, no files should be fetched from cache
        DataCacheServiceInfo cacheInfo = dataCacheService.getCachedFiles(tmpDir);
        assertEquals(0, cacheInfo.cachedFileCount.get());

        // Cache file parser should not be invoked
        verify(cacheInfoFileParser, never()).parse(any(File.class));
    }

    @Test
    public void testDownload() throws IOException, ExtenderException {
        final DataCache dataCache = mock(DataCache.class);

        for (CacheEntry entry : TestUtils.MOCK_CACHE_ENTRIES) {
            ByteArrayInputStream inputStream = new ByteArrayInputStream(entry.getPath().getBytes());
            when(dataCache.get(entry.getKey())).thenReturn(inputStream);
        }

        final DataCacheFactory dataCacheFactory = mock(DataCacheFactory.class);
        when(dataCacheFactory.createCache()).thenReturn(dataCache);

        final DataCacheService dataCacheService = new DataCacheService(
                new CacheKeyGenerator(),
                new CacheInfoFileParser(),
                mock(CacheInfoFileWriter.class),
                dataCacheFactory,
                true,
                fileThreshold);
        final DataCacheService spy = Mockito.spy(dataCacheService);

        // Create an empty test directory
        final File tmpDownloadDir = Files.createTempDirectory("extenderTest").toFile();
        tmpDownloadDir.deleteOnExit();

        // Write with an info file to the test directory root
        final CacheInfoFileWriter cacheInfoFileWriter = new CacheInfoFileWriter();
        File fileCacheInfoFile = new File(tmpDownloadDir, DataCacheService.FILE_CACHE_INFO_FILE);
        try (OutputStream os = new FileOutputStream(fileCacheInfoFile)) {
            cacheInfoFileWriter.write(DataCacheService.FILE_CACHE_INFO_VERSION, DataCacheService.FILE_CACHE_INFO_HASH_TYPE, Arrays.asList(TestUtils.MOCK_CACHE_ENTRIES), os);
        }

        DataCacheServiceInfo cacheInfo = spy.getCachedFiles(tmpDownloadDir);

        assertEquals(3, cacheInfo.cachedFileCount.get());

        List<String> collect = Files
                .walk(tmpDownloadDir.toPath())
                .filter(Files::isRegularFile)
                .map(path -> path.toFile().getName())
                .collect(Collectors.toList());

        assertEquals(4, collect.size());
        assertTrue(collect.contains("file1"));
        assertTrue(collect.contains("file2"));
        assertTrue(collect.contains("file3"));
        assertTrue(collect.contains(DataCacheService.FILE_CACHE_INFO_FILE));
    }

    @Test
    public void testQuery() throws IOException, ExtenderException, URISyntaxException {
        CacheInfoFileParser parser = new CacheInfoFileParser();

        DataCache dataCacheMock = mock(DataCache.class);
        when(dataCacheMock.exists(TestUtils.CACHE_ENTRIES[0].getKey())).thenReturn(true);

        DataCacheFactory dataCacheFactory = mock(DataCacheFactory.class);
        when(dataCacheFactory.createCache()).thenReturn(dataCacheMock);

        DataCacheService dataCacheService = new DataCacheService(
                new CacheKeyGenerator(),
                parser,
                new CacheInfoFileWriter(),
                dataCacheFactory,
                true,
                fileThreshold);

        CacheInfoWrapper info = null;
        File cacheInfoFile = new File(ClassLoader.getSystemResource("upload/"+DataCacheService.FILE_CACHE_INFO_FILE).toURI());
        try (InputStream input = new FileInputStream(cacheInfoFile);
            PipedInputStream pis = new PipedInputStream();
            OutputStream pos = new PipedOutputStream(pis)
        ) {
            dataCacheService.queryCache(input, pos);
            info = parser.parse(pis);
        }

        assertNotNull(info);
        List<CacheEntry> entries = info.getEntries();

        assertEquals(1, info.getVersion());
        assertEquals("sha256", info.getHashType());
        assertEquals(2, entries.size());

        CacheEntry entry1 = entries.get(0);
        assertEquals("dir/test1.txt", entry1.getPath());
        assertEquals(TestUtils.CACHE_ENTRIES[0].getKey(), entry1.getKey());
        assertTrue(entry1.isCached());

        CacheEntry entry2 = entries.get(1);
        assertEquals("dir2/test2.txt", entry2.getPath());
        assertEquals(TestUtils.CACHE_ENTRIES[1].getKey(), entry2.getKey());
        assertFalse(entry2.isCached());
    }

    // The SHA-256 of this content starts with two zeros, which the key format drops
    private static final String SHORT_KEY_CONTENT = "path/to/file318";
    private static final String SHORT_KEY = "833e4e867124cc0722aec5080a02bf54d077034c1b9ce472ae52e4ce27ddd6";

    @TempDir
    private Path tempDir;

    private DataCacheService createLocalCacheService() throws IOException {
        Files.createDirectories(tempDir.resolve("cache"));
        Files.createDirectories(tempDir.resolve("upload"));
        return new DataCacheService(
                new CacheKeyGenerator(),
                new CacheInfoFileParser(),
                new CacheInfoFileWriter(),
                new DataCacheFactory(true, "LOCAL", "", tempDir.resolve("cache").toString(), ""),
                true,
                fileThreshold);
    }

    private void cacheShortKeyContent(DataCacheService dataCacheService) throws IOException {
        Path sources = Files.createDirectories(tempDir.resolve("sources"));
        Files.writeString(sources.resolve("source.cpp"), SHORT_KEY_CONTENT);
        dataCacheService.cacheFiles(sources.toFile());
    }

    private byte[] cacheInfoJson(String key, String path) throws IOException {
        ByteArrayOutputStream json = new ByteArrayOutputStream();
        new CacheInfoFileWriter().write(DataCacheService.FILE_CACHE_INFO_VERSION, DataCacheService.FILE_CACHE_INFO_HASH_TYPE,
                List.of(new CacheEntry(key, path, true)), json);
        return json.toByteArray();
    }

    private DataCacheServiceInfo getCachedFile(DataCacheService dataCacheService, String key, String path) throws IOException, ExtenderException {
        Path upload = tempDir.resolve("upload");
        Files.write(upload.resolve(DataCacheService.FILE_CACHE_INFO_FILE), cacheInfoJson(key, path));
        return dataCacheService.getCachedFiles(upload.toFile());
    }

    private List<String> listFiles() throws IOException {
        try (Stream<Path> files = Files.walk(tempDir)) {
            return files
                    .filter(path -> !path.endsWith(DataCacheService.FILE_CACHE_INFO_FILE))
                    .map(path -> tempDir.relativize(path).toString())
                    .sorted()
                    .collect(Collectors.toList());
        }
    }

    private void assertRefusedWithoutWriting(DataCacheService dataCacheService, String key, String path) throws IOException {
        List<String> filesBefore = listFiles();
        assertAll(
                () -> assertThrows(BuildFailedException.class, () -> getCachedFile(dataCacheService, key, path)),
                () -> assertEquals(filesBefore, listFiles()));
    }

    // Outside of the cache directory, but inside tempDir
    private String createKeyOfOutsideFile() throws IOException {
        Files.writeString(tempDir.resolve("outside.txt"), "outside");
        String key = "../" + tempDir.getFileName() + "/outside.txt";
        assertTrue(new LocalDiskDataCache(tempDir.resolve("cache")).exists(key));
        return key;
    }

    @Test
    public void testDownloadRefusesPathAboveUploadDirectory() throws IOException {
        DataCacheService dataCacheService = createLocalCacheService();
        cacheShortKeyContent(dataCacheService);

        assertRefusedWithoutWriting(dataCacheService, SHORT_KEY, "../escaped/file.cpp");
        assertRefusedWithoutWriting(dataCacheService, SHORT_KEY, "src/../../escaped/file.cpp");
    }

    @Test
    public void testDownloadRefusesAbsolutePath() throws IOException {
        DataCacheService dataCacheService = createLocalCacheService();
        cacheShortKeyContent(dataCacheService);

        assertRefusedWithoutWriting(dataCacheService, SHORT_KEY, tempDir.resolve("escaped/file.cpp").toString());
    }

    @Test
    public void testDownloadRefusesPathThroughLink() throws IOException {
        DataCacheService dataCacheService = createLocalCacheService();
        cacheShortKeyContent(dataCacheService);
        Path outside = Files.createDirectories(tempDir.resolve("outside"));
        Files.createSymbolicLink(tempDir.resolve("upload/link"), outside);

        assertRefusedWithoutWriting(dataCacheService, SHORT_KEY, "link/file.cpp");
        assertRefusedWithoutWriting(dataCacheService, SHORT_KEY, "link/escaped/file.cpp");
    }

    @Test
    public void testDownloadRefusesKeyOutsideCacheDirectory() throws IOException {
        DataCacheService dataCacheService = createLocalCacheService();

        assertRefusedWithoutWriting(dataCacheService, createKeyOfOutsideFile(), "src/file.cpp");
    }

    @Test
    public void testQueryRefusesKeyOutsideCacheDirectory() throws IOException {
        DataCacheService dataCacheService = createLocalCacheService();
        byte[] query = cacheInfoJson(createKeyOfOutsideFile(), "src/file.cpp");
        ByteArrayOutputStream answer = new ByteArrayOutputStream();

        assertAll(
                () -> assertThrows(BuildFailedException.class, () -> dataCacheService.queryCache(new ByteArrayInputStream(query), answer)),
                () -> assertEquals("", answer.toString()));
    }

    @Test
    public void testQueryAndDownloadNestedPathWithShortKey() throws IOException, ExtenderException {
        DataCacheService dataCacheService = createLocalCacheService();
        cacheShortKeyContent(dataCacheService);

        ByteArrayOutputStream answer = new ByteArrayOutputStream();
        dataCacheService.queryCache(new ByteArrayInputStream(cacheInfoJson(SHORT_KEY, "ext/src/file.cpp")), answer);
        CacheInfoWrapper info = new CacheInfoFileParser().parse(new ByteArrayInputStream(answer.toByteArray()));
        assertTrue(info.getEntries().get(0).isCached());

        DataCacheServiceInfo cacheInfo = getCachedFile(dataCacheService, SHORT_KEY, "ext/src/file.cpp");
        assertEquals(1, cacheInfo.cachedFileCount.get());
        assertEquals(SHORT_KEY_CONTENT, Files.readString(tempDir.resolve("upload/ext/src/file.cpp")));
    }

    @Test
    public void entriesThatConflictWithTheUploadAreTheClientsFailure(@TempDir File upload) throws Exception {
        Files.createDirectories(upload.toPath().resolve("ext/src"));
        Files.writeString(upload.toPath().resolve("a.cpp"), "x");
        DataCacheService service = createLocalCacheService();
        for (String path : List.of("ext", "a.cpp/b.cpp")) {
            Files.write(upload.toPath().resolve(DataCacheService.FILE_CACHE_INFO_FILE), cacheInfoJson("ab".repeat(32), path));
            assertThrows(BuildFailedException.class, () -> service.getCachedFiles(upload), path);
        }
    }

    @Test
    public void testDownloadReportsObjectMissingFromCache() throws IOException {
        DataCacheService dataCacheService = createLocalCacheService();

        ExtenderException exception = assertThrows(ExtenderException.class,
                () -> getCachedFile(dataCacheService, SHORT_KEY, "ext/src/file.cpp"));
        assertEquals(String.format("Cache object ext/src/file.cpp (%s) was not found", SHORT_KEY), exception.getMessage());
    }
}
