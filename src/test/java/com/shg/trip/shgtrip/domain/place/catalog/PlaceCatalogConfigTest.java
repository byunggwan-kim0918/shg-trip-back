package com.shg.trip.shgtrip.domain.place.catalog;

import com.shg.trip.shgtrip.global.config.S3Properties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class PlaceCatalogConfigTest {

    private final S3Client s3 = mock(S3Client.class);
    private final PlaceCatalogConfig config = new PlaceCatalogConfig();

    @SuppressWarnings("unchecked")
    private <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        given(p.getObject()).willReturn(value);
        return p;
    }

    private PlaceCatalog build(String path, String keys) {
        return config.placeCatalog(path, keys, false, provider(s3),
                provider(new S3Properties("ap-northeast-2", "bucket", null, null, null)), provider(null));
    }

    @Test
    @DisplayName("S3 키가 없으면 로컬 경로를 그대로 쓰고 S3는 부르지 않는다")
    void noKeysUsesLocalPath() throws Exception {
        try (PlaceCatalog catalog = build("", "")) {
            assertThat(catalog.enabled()).isFalse();
        }
        verify(s3, never()).getObject(any(GetObjectRequest.class), any(Path.class));
    }

    @Test
    @DisplayName("S3에서 받은 파일로 카탈로그를 연다")
    void downloadedFileOpensCatalog() throws Exception {
        given(s3.getObject(any(GetObjectRequest.class), any(Path.class))).willAnswer(inv -> {
            Path target = inv.getArgument(1);
            try (Connection c = DriverManager.getConnection("jdbc:duckdb:"); Statement s = c.createStatement()) {
                s.execute("COPY (SELECT '円山公園' AS name) TO '%s' (FORMAT parquet)".formatted(target));
            }
            return null;
        });

        try (PlaceCatalog catalog = build("", "catalog/jp.parquet")) {
            assertThat(catalog.enabled()).isTrue();
        }
    }

    @Test
    @DisplayName("승인된 판이 등록돼 있으면 설정 없이 그 판과 나머지 나라 파일을 함께 읽는다")
    void registeredReleaseIsLoadedWithoutFlag(@TempDir Path folder) throws Exception {
        Path korea = parquet(folder.resolve("kr.parquet"), "KR");
        JdbcTemplate jdbc = pinnedTo(sha256(korea));
        given(s3.getObject(any(GetObjectRequest.class), any(Path.class))).willAnswer(inv -> {
            GetObjectRequest request = inv.getArgument(0);
            Path target = inv.getArgument(1);
            if (request.versionId() == null) parquet(target, "JP");
            else Files.copy(korea, target);
            return GetObjectResponse.builder().versionId(request.versionId()).build();
        });

        try (PlaceCatalog catalog = config.placeCatalog("", "catalog/jp.parquet", false, provider(s3),
                provider(new S3Properties("ap-northeast-2", "bucket", null, null, null)), provider(jdbc))) {
            assertThat(catalog.current("KR")).isTrue();
            assertThat(catalog.current("JP")).isTrue();
        }
        verify(s3, times(2)).getObject(any(GetObjectRequest.class), any(Path.class));
    }

    @Test
    @DisplayName("등록된 판을 못 읽으면 그 나라만 빼고 나머지 나라 카탈로그로 뜬다")
    void unreadableReleaseKeepsOtherCountries() throws Exception {
        JdbcTemplate jdbc = pinnedTo("a".repeat(64));
        given(s3.getObject(any(GetObjectRequest.class), any(Path.class))).willAnswer(inv -> {
            GetObjectRequest request = inv.getArgument(0);
            if (request.versionId() != null) throw SdkClientException.create("access denied");
            parquet(inv.getArgument(1), "JP");
            return GetObjectResponse.builder().build();
        });

        try (PlaceCatalog catalog = config.placeCatalog("", "catalog/jp.parquet", false, provider(s3),
                provider(new S3Properties("ap-northeast-2", "bucket", null, null, null)), provider(jdbc))) {
            assertThat(catalog.enabled()).isTrue();
            assertThat(catalog.current("KR")).isFalse();
            assertThat(catalog.current("JP")).isTrue();
        }
    }

    private static Path parquet(Path target, String country) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:"); Statement s = c.createStatement()) {
            s.execute("COPY (SELECT 'name' AS name, '%s' AS country) TO '%s' (FORMAT parquet)"
                    .formatted(country, target));
        }
        return target;
    }

    private static String sha256(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    @SuppressWarnings("unchecked")
    private static JdbcTemplate pinnedTo(String sha) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        given(jdbc.query(anyString(), any(RowMapper.class)))
                .willReturn(List.of(new PlaceCatalogRelease.Pin("KR", 1, sha, "v1")));
        return jdbc;
    }

    @Test
    @DisplayName("받지 못하면 카탈로그를 끈 채로 만든다")
    void downloadFailureDisablesCatalog() throws Exception {
        given(s3.getObject(any(GetObjectRequest.class), any(Path.class)))
                .willThrow(SdkClientException.create("no route"));

        try (PlaceCatalog catalog = build("", "catalog/jp.parquet")) {
            assertThat(catalog.enabled()).isFalse();
        }
    }
}
