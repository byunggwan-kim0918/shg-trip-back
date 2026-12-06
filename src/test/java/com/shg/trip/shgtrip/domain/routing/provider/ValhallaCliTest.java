package com.shg.trip.shgtrip.domain.routing.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.routing.RoutingHttp;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.*;

class ValhallaCliTest {
    @TempDir Path dir;

    @Test
    void 고정_명령에_파일만_전달하고_실패와_취소_뒤에도_회수한다() throws Exception {
        var probe = dir.resolve("probe");
        Files.writeString(probe, """
                #!/bin/sh
                echo "$$" > "$0.pid"
                echo "$1" > "$0.path"
                exec /bin/sleep 15
                """);
        assertThat(probe.toFile().setExecutable(true)).isTrue();
        var slow = new ValhallaCli(List.of(probe.toString()));
        var interrupted = new AtomicBoolean();
        Thread worker = Thread.startVirtualThread(() -> {
            try {
                slow.run("{}", Duration.ofSeconds(5));
            } catch (Exception e) {
                interrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        Path file = dir.resolve("probe.path");
        try {
            for (int i = 0; i < 200 && (!Files.exists(file) || Files.size(file) == 0); i++) Thread.sleep(10);
            assertThat(file).exists();
            assertThatThrownBy(() -> slow.run("{}", Duration.ofMillis(50))).hasMessage("cli busy");
        } finally {
            worker.interrupt();
            worker.join(2000);
        }
        assertThat(interrupted).isTrue();
        assertThat(Path.of(Files.readString(file).trim())).doesNotExist();
        assertThat(ProcessHandle.of(Long.parseLong(Files.readString(dir.resolve("probe.pid")).trim()))).isEmpty();
        assertThatThrownBy(() -> slow.run("{}", Duration.ofMillis(150))).hasMessage("cli timeout");
        assertThat(Path.of(Files.readString(file).trim())).doesNotExist();
        var echo = new ValhallaCli(List.of("/bin/cat"));
        assertThat(echo.run("$(exit 1)", Duration.ofSeconds(2)).body()).isEqualTo("$(exit 1)");
    }

    @Test
    void 잘못된_체크섬은_실행_전에_차단한다() throws Exception {
        Path tiles = Files.writeString(dir.resolve("tiles"), "graph");
        Path config = Files.writeString(dir.resolve("config"), """
                {"mjolnir":{"tile_extract":"%s","use_lru_mem_cache":true,
                "lru_mem_cache_hard_control":true,"max_cache_size":1000}}
                """.formatted(tiles));
        assertThatThrownBy(() -> ValhallaCli.prepare(config.toUri().toString(), "0".repeat(64), new ObjectMapper()))
                .hasMessageContaining("SHA-256");
    }
}
