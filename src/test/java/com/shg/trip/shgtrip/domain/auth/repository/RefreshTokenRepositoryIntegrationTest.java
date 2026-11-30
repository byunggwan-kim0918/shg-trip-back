package com.shg.trip.shgtrip.domain.auth.repository;

import com.shg.trip.shgtrip.domain.auth.entity.RefreshToken;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.test.context.ActiveProfiles;
import software.amazon.awssdk.services.s3.S3Client;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Tag("integration")
class RefreshTokenRepositoryIntegrationTest {

    @MockBean S3Client s3Client;
    @Autowired RefreshTokenRepository repository;

    @Test
    @DisplayName("사용자의 refresh 토큰을 모두 지운다(탈취 의심·탈퇴·비회원 합치기)")
    void deletesAllTokensOfUser() {
        long userId = 987_654_321L;
        repository.save(RefreshToken.builder().token("it-a-" + userId).userId(userId).expiration(60_000).build());
        repository.save(RefreshToken.builder().token("it-b-" + userId).userId(userId).expiration(60_000).build());
        repository.save(RefreshToken.builder().token("it-c-other").userId(userId + 1).expiration(60_000).build());

        repository.deleteByUserId(userId);

        assertThat(repository.findByUserId(userId)).isEmpty();
        assertThat(repository.findByToken("it-a-" + userId)).isEmpty();
        assertThat(repository.findByToken("it-c-other")).isPresent();
        repository.deleteByUserId(userId + 1);
    }
}
