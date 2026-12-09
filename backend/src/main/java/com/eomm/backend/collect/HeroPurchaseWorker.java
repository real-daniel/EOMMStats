package com.eomm.backend.collect;

import com.eomm.backend.provider.HeroPurchaseArchive;
import com.eomm.backend.provider.HeroPurchaseArchive.Day;
import com.eomm.backend.provider.HeroPurchaseArchive.Progress;
import com.fasterxml.jackson.databind.json.JsonMapper;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

public final class HeroPurchaseWorker {
    private static final int MAX_DAY_BYTES = 24 * 1024 * 1024;
    private static final JsonMapper JSON = new JsonMapper();

    private HeroPurchaseWorker() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Specify a bucket (or directory:PATH) and maximum hours to process.");
        }
        int hours = Integer.parseInt(args[1]);
        if (hours < 1 || hours > 72) throw new IllegalArgumentException("Choose 1 to 72 hours.");
        if (args[0].startsWith("directory:")) {
            HeroPurchaseArchive.refresh(new Directory(Path.of(args[0].substring(10))), Instant.now(), hours,
                    Duration.ofMinutes(20));
        } else {
            try (var s3 = S3Client.builder().httpClientBuilder(UrlConnectionHttpClient.builder()).build()) {
                HeroPurchaseArchive.refresh(new Archive(new ArchiveStorage(s3, args[0])), Instant.now(), hours,
                        Duration.ofMinutes(20));
            }
        }
    }

    public static HeroPurchaseArchive.Reader archiveReader(S3Client client, String bucket) {
        return new Archive(new ArchiveStorage(client, bucket));
    }

    public static HeroPurchaseArchive.Reader directoryReader(Path root) {
        return new Directory(root);
    }

    public static HeroPurchaseArchive.Reader withLiveFallback(HeroPurchaseArchive.Reader reader) {
        return new HeroPurchaseArchive.Reader() {
            @Override
            public Day read(String key) {
                try {
                    return reader.read(key);
                } catch (SdkException | IOException exception) {
                    System.err.println("Prepared purchase data unavailable: " + exception.getClass().getSimpleName());
                    return null;
                }
            }

            @Override
            public Progress progress(String key) {
                try {
                    return reader.progress(key);
                } catch (SdkException | IOException exception) {
                    System.err.println("Prepared purchase coverage unavailable: " + exception.getClass().getSimpleName());
                    return null;
                }
            }
        };
    }

    private record Archive(ArchiveStorage storage) implements HeroPurchaseArchive.Store {
        public Day read(String key) throws IOException {
            return storage.readIfAvailable(key, Day.class, MAX_DAY_BYTES);
        }

        public void save(String key, Day day) throws IOException {
            storage.put(key, day);
        }

        public Progress progress(String key) throws IOException {
            return storage.readIfAvailable(key, Progress.class, 1024);
        }

        public void saveProgress(String key, Progress progress) throws IOException {
            storage.put(key, progress);
        }
    }

    private record Directory(Path root) implements HeroPurchaseArchive.Store {
        public Day read(String key) throws IOException {
            return read(key, Day.class);
        }

        public void save(String key, Day day) throws IOException {
            saveDocument(key, day);
        }

        public Progress progress(String key) throws IOException {
            return read(key, Progress.class);
        }

        public void saveProgress(String key, Progress progress) throws IOException {
            saveDocument(key, progress);
        }

        private <T> T read(String key, Class<T> type) throws IOException {
            var file = root.resolve(key);
            if (!Files.exists(file)) return null;
            try (var gzip = new GZIPInputStream(Files.newInputStream(file))) {
                return JSON.readValue(gzip, type);
            }
        }

        private void saveDocument(String key, Object data) throws IOException {
            var file = root.resolve(key);
            Files.createDirectories(file.getParent());
            var staging = Files.createTempFile(file.getParent(), ".purchases-", ".tmp");
            try {
                try (var gzip = new GZIPOutputStream(Files.newOutputStream(staging))) {
                    JSON.writeValue(gzip, data);
                }
                Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(staging);
            }
        }
    }
}
