package com.defold.extender.cache;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.FileInputStream;
import java.nio.channels.Channels;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import com.google.cloud.storage.StorageOptions;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobInfo;

public class GCPDataCache implements DataCache {

private static final Logger LOGGER = LoggerFactory.getLogger(GCPDataCache.class);

    private Storage storage;
    private String bucketName;
    private String prefix;

    private Set<String> currentUploads = new HashSet<>();
    private Set<String> currentUpdates = new HashSet<>();

    public GCPDataCache(final String bucketName, final String prefix) {
        this.storage = StorageOptions.getDefaultInstance().getService();
        this.bucketName = bucketName;
        this.prefix = prefix;
    }

    @Override
    public InputStream get(String key) {
        Blob blob = storage.get(this.bucketName, getBlobKey(key));
        return Channels.newInputStream(blob.reader());
    }

    @Override
    public boolean exists(String key) {
        Blob blob = storage.get(this.bucketName, getBlobKey(key));
        return blob != null && blob.exists();
    }

    @Override
    public void touch(String key) {
        String fullKey = getBlobKey(key);
        // synchronized on full
        synchronized(currentUpdates) {
            if (currentUpdates.contains(fullKey)) {
                return;
            } else {
                currentUpdates.add(fullKey);
            }
        }
        try {
            Blob blob = storage.get(this.bucketName, fullKey);
            if (blob != null) {
                OffsetDateTime now = OffsetDateTime.now();
                OffsetDateTime creationTime = blob.getCreateTimeOffsetDateTime();
                // once per day
                if (creationTime.plusDays(1).isBefore(now)) {
                    // metadata can be updated only by copying object to itself
                    blob.copyTo(this.bucketName, fullKey);
                } else {
                    LOGGER.debug("Cache update for {} skipped", fullKey);
                }
            }
        } catch (StorageException exc) {
            LOGGER.warn("Exception when touch object '{}' {}", fullKey, exc.getReason());
        } finally {
            synchronized (currentUpdates) {
                currentUpdates.remove(fullKey);
            }
        }
    }

    @Override
    public void put(String key, File file) throws IOException {
        String blobKey = getBlobKey(key);
        BlobId blobId = BlobId.of(this.bucketName, blobKey);
        BlobInfo blobInfo = BlobInfo.newBuilder(blobId).build();
    
        Blob blob = this.storage.get(this.bucketName, blobKey);
        if (blob == null) {
            // For a target object that does not yet exist, set the DoesNotExist precondition.
            // This will cause the request to fail if the object is created before the request runs.
            Storage.BlobWriteOption precondition = Storage.BlobWriteOption.doesNotExist();
            synchronized (currentUploads) {
                if (currentUploads.contains(blobKey)) {
                    LOGGER.debug("File with key {} is already uploading", blobKey);
                    return;
                }
                currentUploads.add(blobKey);
            }
            try (InputStream in = new FileInputStream(file)) {
                this.storage.createFrom(blobInfo, in, precondition);
            } catch (StorageException storageExc) {
                // in case if some concurrent requests uploads the same thing at the same time precondition can fail
                // we can catch exception and continue working without any issue because file was uploaded by another job
                LOGGER.info("Failed upload cache object with key {}", blobKey, storageExc);
            } finally {
                synchronized (currentUploads) {
                    currentUploads.remove(blobKey);
                }
            }
        }
    }
    
    @Override
    public void remove(String key, String expectedChecksum) throws IOException {
        String blobKey = getBlobKey(key);
        try {
            Blob blob = this.storage.get(this.bucketName, blobKey);
            if (blob == null) {
                return;
            }
            String actualChecksum;
            try (InputStream inputStream = Channels.newInputStream(blob.reader())) {
                actualChecksum = new CacheKeyGenerator().generate(inputStream);
            }
            if (actualChecksum.equals(expectedChecksum)) {
                // Only delete the generation that failed verification. A repair
                // that landed meanwhile has a different generation and stays.
                this.storage.delete(blob.getBlobId(), Storage.BlobSourceOption.generationMatch(blob.getGeneration()));
            }
        } catch (StorageException exc) {
            LOGGER.info("Cache object '{}' changed or could not be removed: {}", blobKey, exc.getReason());
        }
    }

    private String getBlobKey(final String key) {
        if (prefix == null || prefix.isEmpty()) {
            return key;
        } else {
            return String.format("%s/%s", prefix, key);
        }
    }
}
