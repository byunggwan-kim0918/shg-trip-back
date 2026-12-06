package com.shg.trip.shgtrip.domain.place.catalog;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlaceCatalogReleaseTest {

    @TempDir
    Path folder;

    private static PlaceCatalogRelease.Pin release() {
        return new PlaceCatalogRelease.Pin("JP", 1,
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", "s3-version-1");
    }

    @Test
    void usesVersionAndValidatesHash() throws IOException {
        var client = mock(S3Client.class);
        when(client.getObject(any(GetObjectRequest.class), any(Path.class))).thenAnswer(call -> {
            GetObjectRequest request = call.getArgument(0);
            assertThat(request.key()).isEqualTo(release().key());
            assertThat(request.versionId()).isEqualTo("s3-version-1");
            assertThat(request.bucket()).isEqualTo("test-data");
            Files.createFile(call.getArgument(1));
            return GetObjectResponse.builder().versionId("s3-version-1").build();
        });
        PlaceCatalogRelease.download(client, "test-data", List.of(release()), folder);
        assertThat(folder.resolve("jp.parquet")).exists();
    }

    @Test
    void refusesDifferentFileContents() {
        var client = mock(S3Client.class);
        when(client.getObject(any(GetObjectRequest.class), any(Path.class))).thenAnswer(call -> {
            Files.writeString(call.getArgument(1), "unexpected");
            return GetObjectResponse.builder().versionId("s3-version-1").build();
        });
        assertThatThrownBy(() -> PlaceCatalogRelease.download(client, "test-data", List.of(release()), folder))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("SHA-256");
        assertThat(folder.resolve("jp.parquet")).doesNotExist();
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "s3-version-2")
    void refusesMissingOrDifferentResponseVersionEvenWithMatchingBytes(String responseVersion) throws IOException {
        var client = mock(S3Client.class);
        when(client.getObject(any(GetObjectRequest.class), any(Path.class))).thenAnswer(call -> {
            Files.createFile(call.getArgument(1));
            return GetObjectResponse.builder().versionId(responseVersion).build();
        });
        Path previous = Files.writeString(folder.resolve("jp.parquet"), "previous verified catalog");

        assertThatThrownBy(() -> PlaceCatalogRelease.download(client, "test-data", List.of(release()), folder))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("응답 버전");
        assertThat(previous).hasContent("previous verified catalog");
    }

    @Test
    void leavesPreviousCatalogsInPlaceWhenAReleaseObjectIsMissing() throws IOException {
        var client = mock(S3Client.class);
        var jp = release();
        var kr = new PlaceCatalogRelease.Pin("KR", 1, jp.sha256(), "s3-version-1");
        when(client.getObject(any(GetObjectRequest.class), any(Path.class))).thenAnswer(call -> {
            GetObjectRequest request = call.getArgument(0);
            if (request.key().equals(kr.key())) throw NoSuchKeyException.builder().statusCode(404).build();
            Files.createFile(call.getArgument(1));
            return GetObjectResponse.builder().versionId(jp.version()).build();
        });
        Path previous = Files.writeString(folder.resolve("jp.parquet"), "previous verified catalog");

        assertThatThrownBy(() -> PlaceCatalogRelease.download(client, "test-data", List.of(jp, kr), folder))
                .isInstanceOf(NoSuchKeyException.class);
        assertThat(previous).hasContent("previous verified catalog");
        assertThat(folder.resolve("kr.parquet")).doesNotExist();
    }
}
