package com.platform.bpm.core.document;

import java.io.InputStream;

public interface DocumentStoragePort {

    record StoredObject(String bucket, String objectKey, String sha256Hex, long size) {
    }

    StoredObject store(String objectId, String docType, String fileName, String contentType, InputStream content);

    InputStream load(String bucket, String objectKey);

    default void delete(String bucket, String objectKey) {
        // Optional for immutable/WORM storage implementations
    }
}
