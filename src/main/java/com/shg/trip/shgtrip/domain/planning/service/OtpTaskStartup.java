package com.shg.trip.shgtrip.domain.planning.service;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.AssignPublicIp;
import software.amazon.awssdk.services.ecs.model.LaunchType;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.time.Instant;
import java.util.function.BooleanSupplier;

/** 운영에서 수명 제한과 공급자 주소 연결을 검증한 고정 태스크 판만 허용한다. */
@Component
@ConditionalOnProperty(name = "routing.otp-tasks.enabled", havingValue = "true")
@EnableConfigurationProperties(OtpTaskStartup.Config.class)
@Slf4j
class OtpTaskStartup {
    @ConfigurationProperties("routing.otp-tasks")
    record Config(String cluster, String subnet, String securityGroup, Map<String,Target> providers) {}
    record Target(String version, String taskDefinition) {}
    private final Config config;
    private final StringRedisTemplate redis;
    private final EcsClient ecs;
    private final Clock clock;
    private final Map<Target, Endpoint> endpoints = new ConcurrentHashMap<>();

    private record Endpoint(String host, Instant recheckAt) {}

    @org.springframework.beans.factory.annotation.Autowired
    OtpTaskStartup(Config config, StringRedisTemplate redis) {
        this(config, redis, EcsClient.builder().overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(4))
                .apiCallAttemptTimeout(Duration.ofSeconds(3))).build());
    }

    OtpTaskStartup(Config config, StringRedisTemplate redis, EcsClient ecs) {
        this(config, redis, ecs, Clock.systemUTC());
    }

    OtpTaskStartup(Config config, StringRedisTemplate redis, EcsClient ecs, Clock clock) {
        this.config = config;
        this.redis = redis;
        this.ecs = ecs;
        this.clock = clock;
    }

    @PreDestroy void close() { ecs.close(); }

    boolean managed(String provider) {
        return config.providers().containsKey(provider);
    }

    Optional<String> privateAddress(String provider, String version) {
        var target = config.providers().get(provider);
        if (!validTarget(target, version)) return Optional.empty();
        var now = clock.instant();
        return Optional.ofNullable(endpoints.compute(target, (key, old) -> {
            if (old != null && now.isBefore(old.recheckAt())) return old;
            String host = discover(key);
            return new Endpoint(host, clock.instant().plusSeconds(host == null ? 2 : 5));
        }).host());
    }

    private String discover(Target target) {
        try {
            var arns = ecs.listTasks(r -> r.cluster(config.cluster()).startedBy(owner(target))
                    .overrideConfiguration(o -> o.apiCallTimeout(Duration.ofMillis(900)))).taskArns();
            if (arns.size() != 1) return null;
            var tasks = ecs.describeTasks(r -> r.cluster(config.cluster()).tasks(arns.getFirst())
                    .overrideConfiguration(o -> o.apiCallTimeout(Duration.ofMillis(900)))).tasks();
            if (tasks.size() != 1) return null;
            var task = tasks.getFirst();
            if (!"RUNNING".equals(task.lastStatus())
                    || task.taskDefinitionArn() == null
                    || !(target.taskDefinition().equals(task.taskDefinitionArn())
                    || task.taskDefinitionArn().endsWith("/" + target.taskDefinition()))) return null;
            return task.attachments().stream().filter(a -> "ElasticNetworkInterface".equals(a.type()))
                    .filter(a -> a.details().stream().anyMatch(d ->
                            "subnetId".equals(d.name()) && config.subnet().equals(d.value())))
                    .flatMap(a -> a.details().stream())
                    .filter(d -> "privateIPv4Address".equals(d.name()))
                    .map(d -> privateIpv4(d.value())).flatMap(Optional::stream).findFirst().orElse(null);
        } catch (RuntimeException failure) {
            log.debug("OTP 주소 확인 실패 cause={}", failure.getClass().getSimpleName());
            return null;
        }
    }

    private static Optional<String> privateIpv4(String value) {
        if (value == null || !value.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return Optional.empty();
        int[] parts = java.util.Arrays.stream(value.split("\\.")).mapToInt(Integer::parseInt).toArray();
        if (java.util.Arrays.stream(parts).anyMatch(part -> part > 255) || parts[0] == 0 || parts[0] == 127
                || parts[0] >= 224 || parts[0] == 169 && parts[1] == 254) return Optional.empty();
        return Optional.of(parts[0] + "." + parts[1] + "." + parts[2] + "." + parts[3]);
    }

    private static boolean validTarget(Target target, String version) {
        return target != null && version != null && version.matches("[0-9a-f]{64}")
                && version.equals(target.version()) && target.taskDefinition().matches(".+:[1-9][0-9]*");
    }

    void ensure(String provider, String version, BooleanSupplier active) {
        Target target = config.providers().get(provider);
        if (!validTarget(target, version) || !active.getAsBoolean()) return;
        String owner = owner(target);
        // Valkey 장애 조치로 잠금이 유실돼도 같은 시간대의 ECS 요청은 동일한 토큰을 사용한다.
        String token = owner + "-" + clock.instant().getEpochSecond() / 900;
        String key = "otp:start:" + owner;
        String lease = java.util.UUID.randomUUID().toString();
        try {
            // 응답 유실까지 같은 기동으로 취급한다. 소유권 경합 시 다른 작업은 준비 확인만 한다.
            if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(key, lease, Duration.ofMinutes(15)))) return;
            if (!active.getAsBoolean() || !ecs.listTasks(r -> r.cluster(config.cluster()).startedBy(owner)).taskArns().isEmpty()
                    || !active.getAsBoolean()) {
                // 실행을 요청하기 전 취소됐거나 기존 태스크를 발견한 경우에만 즉시 반환한다.
                redis.execute(new org.springframework.data.redis.core.script.DefaultRedisScript<>(
                        "if redis.call('get',KEYS[1]) == ARGV[1] then return redis.call('del',KEYS[1]) else return 0 end",
                        Long.class), java.util.List.of(key), lease);
                return;
            }
            var result = ecs.runTask(r -> r.cluster(config.cluster()).taskDefinition(target.taskDefinition())
                    .count(1).launchType(LaunchType.FARGATE).startedBy(owner).clientToken(token)
                    .networkConfiguration(n -> n.awsvpcConfiguration(v -> v.subnets(config.subnet())
                            .securityGroups(config.securityGroup()).assignPublicIp(AssignPublicIp.DISABLED))));
            if (!result.failures().isEmpty() || result.tasks().size()!=1) log.warn("OTP 기동 미확인 owner={}",owner);
            else log.info("OTP 기동 owner={}",owner);
        } catch (RuntimeException failure) {
            log.warn("OTP 기동 확인 실패 owner={} cause={}",owner,failure.getClass().getSimpleName());
        }
    }

    private static String owner(Target t) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest((t.taskDefinition()+"@"+t.version()).getBytes(StandardCharsets.UTF_8));
            return "otp-"+HexFormat.of().formatHex(digest,0,16);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
