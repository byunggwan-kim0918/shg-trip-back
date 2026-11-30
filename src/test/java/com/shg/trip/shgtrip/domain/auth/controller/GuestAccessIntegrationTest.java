package com.shg.trip.shgtrip.domain.auth.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.domain.auth.repository.RefreshTokenRepository;
import com.shg.trip.shgtrip.domain.user.repository.UserRepository;
import com.shg.trip.shgtrip.global.security.JwtTokenProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 로그인 없이 받은 비회원 세션으로 쓸 수 있는 API와 막힌 API를 실제 보안 설정으로 확인한다. */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Tag("integration")
class GuestAccessIntegrationTest {

    @MockBean S3Client s3Client;

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired JwtTokenProvider jwtTokenProvider;
    @Autowired UserRepository userRepository;
    @Autowired RefreshTokenRepository refreshTokenRepository;
    @Autowired StringRedisTemplate redis;

    private final List<Long> users = new ArrayList<>();
    private final List<String> ips = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        users.forEach(id -> {
            refreshTokenRepository.deleteByUserId(id);
            userRepository.deleteById(id);
        });
        ips.forEach(ip -> redis.delete(List.of("guest:issue:" + ip, "rate:ip:" + ip)));
    }

    private String issueGuest() throws Exception {
        String ip = "198.20." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(256);
        ips.add(ip);
        MvcResult result = mvc.perform(post("/api/auth/guest").header("X-Client-Ip", ip))
                .andExpect(status().isOk())
                .andExpect(header().string("Set-Cookie", org.hamcrest.Matchers.containsString("refresh_token=")))
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString());
        String token = body.path("data").path("accessToken").asText();
        users.add(Long.parseLong(jwtTokenProvider.getClaims(token).getSubject()));
        return token;
    }

    @Test
    @DisplayName("비회원은 프로필·생성 한도를 조회하고, 회원 전용 API는 MEMBER_ONLY로 막힌다")
    void guestCanUseServiceButNotMemberOnlyApis() throws Exception {
        String token = issueGuest();

        mvc.perform(get("/api/users/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.guest").value(true));
        mvc.perform(get("/api/itineraries/generation-quota").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.guest").value(true))
                .andExpect(jsonPath("$.data.limit").value(5))
                .andExpect(jsonPath("$.data.remaining").value(5));
        mvc.perform(get("/api/itineraries").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk());
        mvc.perform(patch("/api/users/profile").header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"nickname\":\"비회원\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("AUTH_009"));
    }

    @Test
    @DisplayName("세션이 없으면 여전히 401이라 BFF가 비회원 세션을 먼저 받는다")
    void anonymousStillUnauthorized() throws Exception {
        mvc.perform(get("/api/itineraries/generation-quota")).andExpect(status().isUnauthorized());
    }

    @Test
    @DisplayName("같은 IP에서 시간당 비회원 발급 상한을 넘으면 429와 Retry-After를 준다")
    void guestIssueLimitedPerIp() throws Exception {
        String ip = "198.21." + ThreadLocalRandom.current().nextInt(256) + "." + ThreadLocalRandom.current().nextInt(256);
        ips.add(ip);
        for (int i = 0; i < 5; i++) {
            MvcResult ok = mvc.perform(post("/api/auth/guest").header("X-Client-Ip", ip))
                    .andExpect(status().isOk()).andReturn();
            String token = objectMapper.readTree(ok.getResponse().getContentAsString()).path("data").path("accessToken").asText();
            users.add(Long.parseLong(jwtTokenProvider.getClaims(token).getSubject()));
        }
        mvc.perform(post("/api/auth/guest").header("X-Client-Ip", ip))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(jsonPath("$.error.code").value("AUTH_008"));
        assertThat(users).hasSize(5);
    }
}
