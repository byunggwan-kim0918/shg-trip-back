package com.shg.trip.shgtrip.domain.place.catalog;

import com.shg.trip.shgtrip.global.config.S3Properties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

/**
 * 장소 카탈로그 빈. {@code place.catalog.path}(로컬 폴더)를 쓰고, {@code place.catalog.s3-keys}(데이터 버킷 키, 쉼표 구분)가
 * 있으면 시작할 때 그 파일들을 임시 폴더로 받아 연다. 운영 이미지에는 카탈로그 파일이 들어 있지 않다.
 */
@Slf4j
@Configuration
public class PlaceCatalogConfig {

    @Bean
    public PlaceCatalog placeCatalog(@Value("${place.catalog.path:}") String path,
                                     @Value("${place.catalog.s3-keys:}") String s3Keys,
                                     @Value("${place.catalog.require-release:false}") boolean requireRelease,
                                     ObjectProvider<S3Client> s3, ObjectProvider<S3Properties> s3Properties,
                                     ObjectProvider<JdbcTemplate> jdbc) {
        List<String> keys = Arrays.stream(s3Keys.split(",")).map(String::trim).filter(k -> !k.isEmpty()).toList();
        if (keys.isEmpty() && !requireRelease) return new PlaceCatalog(path);
        // 승인된 판이 DB에 등록돼 있으면 설정을 바꾸지 않아도 그 판을 읽는다.
        try {
            var db = jdbc.getObject();
            var pins = PlaceCatalogRelease.pins(db);
            if (!pins.isEmpty()) return pinned(db, pins, keys, s3.getObject(), s3Properties.getObject().bucket());
            if (requireRelease) throw new IllegalStateException("승인된 카탈로그 판 없음");
        } catch (RuntimeException | IOException e) {
            if (requireRelease) throw new IllegalStateException("승인된 카탈로그 검증 실패", e);
            // 판을 못 읽은 나라는 아래에서 제외되고, 나머지 나라의 카탈로그는 계속 쓴다.
            log.error("승인된 카탈로그를 읽지 못했다", e);
        }
        // 카탈로그는 DB에 없는 장소를 보충할 뿐이라, 받지 못하면 꺼진 채로 띄우고 생성은 DB 장소로 계속한다.
        try {
            return new PlaceCatalog(download(s3.getObject(), s3Properties.getObject().bucket(), keys).toString(),
                    () -> outdated(List.of(), PlaceCatalogRelease.pins(jdbc.getObject())));
        } catch (RuntimeException | IOException e) {
            log.error("장소 카탈로그를 받지 못해 끈 채로 시작한다: keys={}", keys, e);
            return new PlaceCatalog("");
        }
    }

    private PlaceCatalog pinned(JdbcTemplate db, List<PlaceCatalogRelease.Pin> pins, List<String> keys,
                                S3Client client, String bucket) throws IOException {
        var managed = pins.stream().map(PlaceCatalogRelease.Pin::filename).toList();
        var remaining = keys.stream().filter(key -> !managed.contains(Path.of(key).getFileName().toString())).toList();
        var directory = download(client, bucket, remaining);
        PlaceCatalogRelease.download(client, bucket, pins, directory);
        if (!pins.equals(PlaceCatalogRelease.pins(db))) throw new IllegalStateException("카탈로그 판 변경 중");
        log.info("장소 카탈로그 적용 세대 {}", pins.stream().map(pin -> pin.country() + "/" + pin.generation()).toList());
        return new PlaceCatalog(directory.toString(), () -> outdated(pins, PlaceCatalogRelease.pins(db)));
    }

    static java.util.Set<String> outdated(List<PlaceCatalogRelease.Pin> loaded, List<PlaceCatalogRelease.Pin> current) {
        var countries = new java.util.HashSet<String>();
        for (var pin : loaded) if (!current.contains(pin)) countries.add(pin.country());
        for (var pin : current) if (!loaded.contains(pin)) countries.add(pin.country());
        return countries;
    }

    static Path download(S3Client s3, String bucket, List<String> keys) throws IOException {
        Path dir = Files.createTempDirectory("place-catalog");
        for (String key : keys) {
            Path target = dir.resolve(Path.of(key).getFileName().toString());
            s3.getObject(GetObjectRequest.builder().bucket(bucket).key(key).build(), target);
            log.info("장소 카탈로그 받음: s3://{}/{} ({} bytes)", bucket, key, Files.size(target));
        }
        return dir;
    }
}
