package com.shg.trip.shgtrip.domain.routing.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 읽기 전용으로 배포한 판 한 개를 사용한다. 공급자 수와 무관하게 앱 전체에 한 자리만 둔다. */
final class ValhallaCli {
    private static final Semaphore SLOT = new Semaphore(1, true);
    private static final int MAX_BYTES = 4 << 20;
    private final List<String> command;

    static ValhallaCli prepare(String configUri, String digest, ObjectMapper mapper) {
        try {
            if (digest == null) throw new IllegalArgumentException("Valhalla 타일 SHA-256 필요");
            URI uri = URI.create(configUri);
            if (!"file".equals(uri.getScheme())) throw new IllegalArgumentException("Valhalla 로컬 설정 file URI 필요");
            Path config = Path.of(uri).toRealPath();
            var graph = mapper.readTree(config.toFile()).path("mjolnir");
            Path tiles = Path.of(graph.path("tile_extract").asText());
            if (!tiles.isAbsolute() || !Files.isRegularFile(tiles) || Files.size(tiles) == 0
                    || !graph.path("tile_url").asText("").isBlank()
                    || !graph.path("traffic_extract").asText("").isBlank()
                    || !graph.path("lru_mem_cache_hard_control").asBoolean()
                    || !graph.path("use_lru_mem_cache").asBoolean()
                    || graph.path("max_cache_size").asLong() <= 0
                    || graph.path("max_cache_size").asLong() > (192L << 20)) {
                throw new IllegalArgumentException("Valhalla 로컬 타일 또는 메모리 한도 오류");
            }
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(tiles), sha)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            if (!HexFormat.of().formatHex(sha.digest()).equals(digest)) {
                throw new IllegalArgumentException("Valhalla 타일 SHA-256 불일치");
            }
            return new ValhallaCli(List.of("/usr/bin/nice", "-n", "10", "/usr/bin/prlimit",
                    "--core=0", "--cpu=4", "--data=536870912", "--",
                    "/usr/local/bin/valhalla_service", config.toString(), "route"));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new IllegalStateException("Valhalla 배포 파일을 검증할 수 없음", e);
        }
    }

    ValhallaCli(List<String> command) {
        this.command = List.copyOf(command);
    }

    RoutingHttp.Response run(String json, Duration timeout) throws IOException {
        long until = System.nanoTime() + RoutingHttp.clamp(timeout).toNanos();
        try {
            if (!SLOT.tryAcquire(until - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                throw new RoutingHttp.CallFailed("cli busy");
            }
            try {
                Path input = Files.createTempFile("road-", ".json",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                try {
                    Files.writeString(input, json);
                    var args = new java.util.ArrayList<>(command);
                    args.add(input.toString());
                    var builder = new ProcessBuilder(args).redirectError(ProcessBuilder.Redirect.DISCARD);
                    builder.environment().clear();
                    builder.environment().put("LD_LIBRARY_PATH", "/usr/local/lib");
                    if (Thread.interrupted()) throw new InterruptedException();
                    if (until <= System.nanoTime()) throw new TimeoutException();
                    return execute(builder.start(), until);
                } finally {
                    Files.deleteIfExists(input);
                }
            } finally {
                SLOT.release();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RoutingHttp.CallFailed("interrupted");
        } catch (TimeoutException e) {
            throw new RoutingHttp.CallFailed("cli timeout");
        } catch (ExecutionException e) {
            throw new IOException("cli output failed", e);
        }
    }

    private static RoutingHttp.Response execute(Process child, long until)
            throws IOException, InterruptedException, ExecutionException, TimeoutException {
        var stdout = child.getInputStream();
        try {
            var output = new FutureTask<>(() -> stdout.readNBytes(MAX_BYTES + 1));
            Thread.startVirtualThread(output);
            byte[] bytes = output.get(until - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (bytes.length > MAX_BYTES) throw new IOException("cli output limit");
            if (!child.waitFor(until - System.nanoTime(), TimeUnit.NANOSECONDS)) throw new TimeoutException();
            if (child.exitValue() > 1) throw new IOException("cli failed");
            return new RoutingHttp.Response(child.exitValue() == 0 ? 200 : 400,
                    new String(bytes, StandardCharsets.UTF_8));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
            child.onExit().join();
            stdout.close();
        }
    }
}
