package com.eomm.backend.collect;

import com.fasterxml.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public record ArchiveStorage(S3Client s3, String bucket) {
    private static final JsonMapper JSON = new JsonMapper();

    public <T> T read(String key, Class<T> type, int maxBytes) throws IOException {
        try (var response = s3.getObject(request -> request.bucket(bucket).key(key));
             var gzip = new GZIPInputStream(response)) {
            byte[] bytes = gzip.readNBytes(maxBytes + 1);
            if (bytes.length > maxBytes) {
                throw new IOException("Archived document exceeds its size limit");
            }
            return JSON.readValue(bytes, type);
        }
    }

    <T> T readIfAvailable(String key, Class<T> type, int maxBytes) throws IOException {
        try {
            return read(key, type, maxBytes);
        } catch (S3Exception exception) {
            // The GitHub role can read named objects, but cannot list the bucket to distinguish missing keys.
            if (exception.statusCode() != 403 && exception.statusCode() != 404) {
                throw exception;
            }
            return null;
        }
    }

    void put(String key, Object value) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(bytes)) {
            JSON.writeValue(gzip, value);
        }
        s3.putObject(request -> request.bucket(bucket).key(key).contentType("application/json")
                .contentEncoding("gzip"), RequestBody.fromBytes(bytes.toByteArray()));
    }

    void putReport(String key, Object value) throws IOException {
        s3.putObject(request -> request.bucket(bucket).key(key).contentType("application/json"),
                RequestBody.fromBytes(JSON.writeValueAsBytes(value)));
    }
}
