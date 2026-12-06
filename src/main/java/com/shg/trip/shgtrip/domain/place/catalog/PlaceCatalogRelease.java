package com.shg.trip.shgtrip.domain.place.catalog;

import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

final class PlaceCatalogRelease {

    record Pin(String country, long generation, String sha256, String version) {
        Pin {
            if (!country.matches("[A-Z]{2}") || generation < 1 || !sha256.matches("[0-9a-f]{64}")
                    || version.isBlank() || version.equals("null")) {
                throw new IllegalArgumentException("잘못된 카탈로그 판");
            }
        }

        String filename() {
            return country.toLowerCase(java.util.Locale.ROOT) + ".parquet";
        }

        String key() {
            return "catalog/releases/" + country + "/" + sha256 + "/" + filename();
        }
    }

    static List<Pin> pins(JdbcTemplate jdbc) {
        return jdbc.query("SELECT country, generation, sha256, object_version FROM place_catalog_releases ORDER BY country",
                (row, index) -> new Pin(row.getString(1), row.getLong(2), row.getString(3), row.getString(4)));
    }

    static void download(S3Client s3, String bucket, List<Pin> pins, Path directory) throws IOException {
        Path staged = Files.createTempDirectory(directory, ".release-");
        try {
            for (Pin pin : pins) {
                Path file = staged.resolve(pin.filename());
                var request = GetObjectRequest.builder().bucket(bucket).key(pin.key()).versionId(pin.version()).build();
                var response = s3.getObject(request, file);
                if (!pin.version().equals(response.versionId())) {
                    throw new IOException("카탈로그 응답 버전 불일치 " + pin.country());
                }
                if (!pin.sha256().equals(hash(file))) {
                    throw new IOException("카탈로그 SHA-256 불일치 " + pin.country());
                }
            }
            // 함께 사용하는 판은 모두 검증한 뒤에만 소비 경로에 놓는다.
            for (Pin pin : pins) {
                Files.move(staged.resolve(pin.filename()), directory.resolve(pin.filename()),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            for (Pin pin : pins) {
                Files.deleteIfExists(staged.resolve(pin.filename()));
            }
            Files.deleteIfExists(staged);
        }
    }

    private static String hash(Path path) throws IOException {
        try (var input = Files.newInputStream(path)) {
            var digest = MessageDigest.getInstance("SHA-256");
            var block = new byte[65536];
            int size;
            while ((size = input.read(block)) != -1) {
                digest.update(block, 0, size);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private PlaceCatalogRelease() {}
}
