package com.defold.extender.cache;

import com.defold.extender.TestUtils;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

public class LocalDiskDataCacheTest {

    @TempDir
    private Path baseDirectory;
    private DataCache cache;

    @BeforeEach
    public void setUp() throws Exception {
        cache = new LocalDiskDataCache(baseDirectory);
    }

    @Test
    public void shouldPutFilesInCache() throws IOException, URISyntaxException {
        for (int i = 0; i < TestUtils.CACHE_ENTRIES.length; i++) {
            CacheEntry entry = TestUtils.CACHE_ENTRIES[i];
            String key = entry.getKey();
            File source = getSourceFile(entry.getPath());
            cache.put(key, source);

            File cachedFile = new File(String.format("%s/%s/%s", baseDirectory, key.substring(0,2), key));
            assertTrue(Files.exists(cachedFile.toPath()));
            assertTrue(FileUtils.contentEquals(source, cachedFile));
            assertEquals((i+1), countFilesInCache());
        }

        assertEquals(TestUtils.CACHE_ENTRIES.length, countFilesInCache());
    }

    @Test
    public void shouldGetCachedObject() throws Exception {
        putFilesInCache();

        for (CacheEntry entry : TestUtils.CACHE_ENTRIES) {
            InputStream inputStream = cache.get(entry.getKey());
            File source = getSourceFile(entry.getPath());
            try (InputStream fis = new FileInputStream(source)) {
                assertTrue(IOUtils.contentEquals(fis, inputStream));
            }
        }
    }

    @Test
    public void shouldFailToGetMissingCachedObject() throws Exception {
        putFilesInCache();
        assertNull(cache.get("iAmNotHere"));
    }

    @Test
    public void exists() throws Exception {
        putFilesInCache();

        for (CacheEntry entry : TestUtils.CACHE_ENTRIES) {
            assertTrue(cache.exists(entry.getKey()));
        }
    }

    @Test
    public void shouldFailToCheckIfExists() throws Exception {
        putFilesInCache();
        assertFalse(cache.exists("iAmNotHere"));
    }

    @Test
    public void shouldKeepObjectReadableWhileItIsPutAgain() throws Exception {
        byte[] content = new byte[1024 * 1024];
        File source = Files.write(baseDirectory.resolve("source"), content).toFile();
        cache.put("abcdef", source);

        CompletableFuture<Void> puts = CompletableFuture.runAsync(() -> {
            try {
                for (int i = 0; i < 200; i++) {
                    cache.put("abcdef", source);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });
        do {
            try (InputStream inputStream = cache.get("abcdef")) {
                assertNotNull(inputStream);
                assertEquals(content.length, inputStream.readAllBytes().length);
            }
        } while (!puts.isDone());
        puts.get();
    }

    private long countFilesInCache() throws IOException {
        return Files
                .walk(baseDirectory)
                .filter(Files::isRegularFile)
                .count();
    }

    private void putFilesInCache() throws IOException, URISyntaxException {
        for (CacheEntry entry : TestUtils.CACHE_ENTRIES) {
            String key = entry.getKey();
            File source = new File(ClassLoader.getSystemResource("upload/" + entry.getPath()).toURI());
            cache.put(key, source);
        }
    }

    private File getSourceFile(final String path) throws URISyntaxException {
        return new File(ClassLoader.getSystemResource("upload/"+path).toURI());
    }
}