package com.shg.trip.shgtrip.domain.routing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * 그래프 빌드가 남긴 피드별 운행 기간·정류장 범위(scripts/routing의 feeds-coverage.json).
 * 그래프 전체 운행 기간 안이어도 한 피드(예: 한 도시 버스)는 먼저 끝날 수 있다. 그날 그 지역은 그 피드 운행이 빠진 채
 * 경로가 나오므로 시간표를 확정하지 않는다. 다른 지역·피드 경로는 건드리지 않는다.
 */
@Slf4j
public final class FeedCoverage {

    /** 정류장 범위 끝에서 이만큼 안은 그 피드 지역으로 본다. 범위 끝 정류장까지 걸어가는 출발지를 포함한다. */
    static final double AREA_BUFFER_DEGREES = 0.01;
    /** 파일을 다시 볼 간격. 그래프를 바꿀 때만 파일이 바뀐다. */
    private static final Duration RECHECK = Duration.ofMinutes(1);
    private static final DateTimeFormatter YMD = DateTimeFormatter.BASIC_ISO_DATE;

    /** 피드 하나(판을 이어 실었으면 판 전체). */
    public record Feed(String feed, Set<String> modes, double minLat, double minLng, double maxLat, double maxLng,
                       List<LocalDate[]> periods) {

        boolean near(GeoPoint p) {
            return p.lat() >= minLat - AREA_BUFFER_DEGREES && p.lat() <= maxLat + AREA_BUFFER_DEGREES
                    && p.lng() >= minLng - AREA_BUFFER_DEGREES && p.lng() <= maxLng + AREA_BUFFER_DEGREES;
        }

        boolean serves(LocalDate day) {
            return periods.stream().anyMatch(p -> !day.isBefore(p[0]) && !day.isAfter(p[1]));
        }

        /** 기간이 끝난 뒤면 마지막 운행일, 시작 전이면 첫 운행일. */
        LocalDate edge(LocalDate day) {
            LocalDate last = periods.stream().map(p -> p[1]).filter(d -> d.isBefore(day)).max(LocalDate::compareTo).orElse(null);
            return last != null ? last : periods.stream().map(p -> p[0]).min(LocalDate::compareTo).orElseThrow();
        }
    }

    private final List<Feed> feeds;
    private final String builtAt;
    private final String graphSha256;
    private final boolean staticTimetable;

    FeedCoverage(List<Feed> feeds) {
        this(feeds, null, null, false);
    }

    private FeedCoverage(List<Feed> feeds, String builtAt, String graphSha256, boolean staticTimetable) {
        this.feeds = List.copyOf(feeds);
        this.builtAt = builtAt;
        this.graphSha256 = graphSha256;
        this.staticTimetable = staticTimetable;
    }

    public static FeedCoverage empty() {
        return new FeedCoverage(List.of());
    }

    /** 서빙 중인 그래프를 지은 시각. 그래프를 바꾸면 달라지므로 판 식별에 쓴다. 파일이 없으면 null이다. */
    public String builtAt() {
        return builtAt;
    }

    static FeedCoverage read(JsonNode root) {
        List<Feed> out = new ArrayList<>();
        for (JsonNode f : root.path("feeds")) {
            JsonNode box = f.path("bbox");
            List<LocalDate[]> periods = new ArrayList<>();
            for (JsonNode p : f.path("periods")) {
                periods.add(new LocalDate[]{LocalDate.parse(p.get(0).asText(), YMD), LocalDate.parse(p.get(1).asText(), YMD)});
            }
            if (box.size() != 4 || periods.isEmpty()) continue;
            Set<String> modes = new TreeSet<>();
            f.path("modes").forEach(m -> modes.add(m.asText()));
            out.add(new Feed(f.path("feed").asText(), modes, box.get(0).asDouble(), box.get(1).asDouble(),
                    box.get(2).asDouble(), box.get(3).asDouble(), periods));
        }
        String builtAt = root.path("builtAt").asText(null);
        return new FeedCoverage(out, builtAt == null || builtAt.isBlank() ? null : builtAt, graphDigest(root),
                root.path("staticTimetable").isBoolean() && root.path("staticTimetable").booleanValue());
    }

    private static String graphDigest(JsonNode root) {
        String digest = root.path("graphSha256").asText("");
        return digest.matches("[a-f0-9]{64}") ? digest : null;
    }

    /** 출발지나 도착지 근처 피드 중 그날 운행 기간 밖인 것. */
    public List<Feed> lapsed(GeoPoint origin, GeoPoint destination, LocalDate day) {
        return feeds.stream().filter(f -> f.near(origin) || f.near(destination)).filter(f -> !f.serves(day)).toList();
    }

    /** 사유에 적을 피드 수. 큰 도시는 피드 수십 개가 한꺼번에 끝날 수 있다. */
    private static final int DESCRIBE_FEEDS = 3;

    public static String describe(List<Feed> lapsed, LocalDate day) {
        String named = String.join(", ", lapsed.stream().limit(DESCRIBE_FEEDS).map(f -> f.feed() + " " + f.modes()
                + (f.edge(day).isBefore(day) ? " ended " : " starts ") + f.edge(day)).toList());
        String more = lapsed.size() > DESCRIBE_FEEDS ? " and " + (lapsed.size() - DESCRIBE_FEEDS) + " more" : "";
        return "timetable for " + named + more + " not loaded on " + day + "; route may miss those services";
    }

    /** 파일이 바뀌면 다시 읽는다. 파일이 없거나 깨지면 피드 단위 판정을 끄고 그래프 운행 기간만 본다. */
    public static final class File {

        /** 서버를 띄울 때 같은 폴더에 쓰는 그래프 정보. 범위 파일이 없는 옛 그래프도 빌드 시각은 여기 있다. */
        static final String GRAPH_FILE = "graph.json";

        private final Path path;
        private final ObjectMapper mapper;
        private final Clock clock;
        private volatile FeedCoverage current = empty();
        private BasicFileAttributes attributes;
        private boolean unreadable;
        private volatile String graphVersion;
        private volatile Instant graphCheckedAt = Instant.MIN;

        public File(Path path, ObjectMapper mapper, Clock clock) {
            this.path = path;
            this.mapper = mapper;
            this.clock = clock;
        }

        public synchronized FeedCoverage get() {
            try {
                var latest = Files.readAttributes(path, BasicFileAttributes.class);
                if (attributes == null || !latest.lastModifiedTime().equals(attributes.lastModifiedTime())
                        || latest.size() != attributes.size()
                        || !java.util.Objects.equals(latest.fileKey(), attributes.fileKey())) {
                    current = read(mapper.readTree(path.toFile()));
                    attributes = latest;
                }
                unreadable = false;
            } catch (IOException | RuntimeException e) {
                if (!unreadable) log.warn("feed coverage unreadable path={} cause={}", path, e.getClass().getSimpleName());
                current = empty();
                attributes = null;
                unreadable = true;
            }
            return current;
        }

        /** 실행기가 판 해시와 실시간 갱신 여부를 함께 게시한 경우에만 정적 캐시를 사용한다. */
        public boolean hasVersionedStaticTimetable() {
            FeedCoverage snapshot = get();
            return snapshot.staticTimetable && snapshot.graphSha256 != null;
        }

        /** 서빙 중인 그래프의 SHA-256. 이전 메타데이터는 빌드 시각을 사용한다. */
        public synchronized String version() {
            FeedCoverage c = get();
            if (c.graphSha256 != null) return c.graphSha256;
            if (c.builtAt() != null) return c.builtAt();
            Instant now = clock.instant();
            if (graphCheckedAt.plus(RECHECK).isAfter(now)) return graphVersion;
            graphCheckedAt = now;
            try {
                JsonNode graph = mapper.readTree(path.resolveSibling(GRAPH_FILE).toFile());
                String digest = graphDigest(graph);
                String built = graph.path("builtAt").asText("");
                if (digest == null && !built.isBlank()) digest = built;
                graphVersion = digest;
            } catch (IOException | RuntimeException e) {
                graphVersion = null;
            }
            return graphVersion;
        }
    }
}
