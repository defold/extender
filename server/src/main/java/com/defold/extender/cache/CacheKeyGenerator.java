package com.defold.extender.cache;

import org.springframework.stereotype.Service;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

@Service
public class CacheKeyGenerator {

    private static final String SHA256 = "SHA-256";

    public String generate(File file) throws IOException {
        try (InputStream inputStream = new FileInputStream(file)) {
            return generate(inputStream);
        }
    }

    public String generate(InputStream inputStream) throws IOException {
        int count;

        MessageDigest digest = getDigest();

        BufferedInputStream bis = new BufferedInputStream(inputStream);
        byte[] buffer = new byte[8192];
        while ((count = bis.read(buffer)) > 0) {
            digest.update(buffer, 0, count);
        }

        // Note: If you change this, the format of the cache is changed
        // See: ./client/src/main/java/com/defold/extender/client/ExtenderClient.java (which is then bundled in bob.jar)
        // and native_extensions.clj in the editor for the equivalent parts
        byte[] bytes = digest.digest();
        return new BigInteger(1, bytes).toString(16);
    }

    private MessageDigest getDigest() {
        try {
            return MessageDigest.getInstance(SHA256);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Algorithm SHA-256 is not supported", e);
        }
    }
}
