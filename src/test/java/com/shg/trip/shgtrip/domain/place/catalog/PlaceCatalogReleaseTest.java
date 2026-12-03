package com.shg.trip.shgtrip.domain.place.catalog;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;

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
            return GetObjectResponse.builder().build();
        });
        PlaceCatalogRelease.download(client, "test-data", List.of(release()), folder);
        assertThat(folder.resolve("jp.parquet")).exists();
    }

    @Test
    void refusesDifferentFileContents() {
        var client = mock(S3Client.class);
        when(client.getObject(any(GetObjectRequest.class), any(Path.class))).thenAnswer(call -> {
            Files.writeString(call.getArgument(1), "unexpected");
            return GetObjectResponse.builder().build();
        });
        assertThatThrownBy(() -> PlaceCatalogRelease.download(client, "test-data", List.of(release()), folder))
                .isInstanceOf(IOException.class);
        assertThat(folder.resolve("jp.parquet")).doesNotExist();
    }
}
