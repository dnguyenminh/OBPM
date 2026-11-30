package com.platform.bpm.core.document;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

/**
 * Local filesystem / S3-compatible fallback storage implementation that streams content
 * while computing SHA-256 checksum and byte size without buffering large files in heap.
 */
@Component
public class LocalFileDocumentStorageAdapter implements DocumentStoragePort {

    private final Path rootDir;
    private final String defaultBucket;

    public LocalFileDocumentStorageAdapter(
            @Value("${platform.storage.local-dir:${java.io.tmpdir}/obpm-storage}") String localDir,
            @Value("${platform.storage.bucket:obpm-documents}") String defaultBucket) {
        this.rootDir = Path.of(localDir).toAbsolutePath().normalize();
        this.defaultBucket = defaultBucket;
    }

    @Override
    public StoredObject store(String objectId, String docType, String fileName, String contentType, InputStream content) {
        String safeFileName = sanitizeFileName(fileName);
        String safeDocType = sanitizeSegment(docType);
        String safeObjectId = sanitizeSegment(objectId);
        String objectKey = "%s/%s/%s_%s".formatted(safeObjectId, safeDocType, UUID.randomUUID(), safeFileName);

        Path target = resolveSafePath(defaultBucket, objectKey);
        try {
            Files.createDirectories(target.getParent());
            MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
            long totalBytes;
            try (DigestInputStream dis = new DigestInputStream(content, sha256);
                 OutputStream out = Files.newOutputStream(target)) {
                totalBytes = dis.transferTo(out);
            }
            String hex = HexFormat.of().formatHex(sha256.digest());
            return new StoredObject(defaultBucket, objectKey, hex, totalBytes);
        } catch (IOException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Failed to store document objectKey=" + objectKey, ex);
        }
    }

    @Override
    public InputStream load(String bucket, String objectKey) {
        Path target = resolveSafePath(bucket, objectKey);
        if (!Files.exists(target)) {
            throw new IllegalArgumentException("Stored document not found: " + bucket + "/" + objectKey);
        }
        try {
            return Files.newInputStream(target);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to read stored document: " + objectKey, ex);
        }
    }

    @Override
    public void delete(String bucket, String objectKey) {
        Path target = resolveSafePath(bucket, objectKey);
        try {
            Files.deleteIfExists(target);
        } catch (IOException ex) {
            throw new IllegalStateException("Failed to delete stored document: " + objectKey, ex);
        }
    }

    private Path resolveSafePath(String bucket, String objectKey) {
        Path bucketRoot = rootDir.resolve(sanitizeSegment(bucket)).normalize();
        Path resolved = bucketRoot.resolve(objectKey).normalize();
        if (!resolved.startsWith(bucketRoot)) {
            throw new SecurityException("Path traversal detected for objectKey=" + objectKey);
        }
        return resolved;
    }

    private String sanitizeSegment(String value) {
        if (value == null || value.isBlank()) {
            return "default";
        }
        return value.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    private String sanitizeFileName(String fileName) {
        if (fileName == null || fileName.isBlank()) {
            return "file.bin";
        }
        String baseName = Path.of(fileName).getFileName().toString();
        return baseName.replaceAll("[^a-zA-Z0-9._-]", "_");
    }
}
