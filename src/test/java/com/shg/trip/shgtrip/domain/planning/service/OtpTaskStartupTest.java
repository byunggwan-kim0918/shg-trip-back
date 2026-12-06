package com.shg.trip.shgtrip.domain.planning.service;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.ecs.model.Attachment;
import software.amazon.awssdk.services.ecs.model.DescribeTasksRequest;
import software.amazon.awssdk.services.ecs.model.DescribeTasksResponse;
import software.amazon.awssdk.services.ecs.model.KeyValuePair;
import software.amazon.awssdk.services.ecs.model.ListTasksRequest;
import software.amazon.awssdk.services.ecs.model.ListTasksResponse;
import software.amazon.awssdk.services.ecs.model.Task;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OtpTaskStartupTest {
    private static final String VERSION = "a".repeat(64);
    private static final String DEF = "sample-otp:1";
    private final EcsClient ecs = mock(EcsClient.class);
    private final Clock clock = mock(Clock.class);
    private final OtpTaskStartup service = new OtpTaskStartup(
            new OtpTaskStartup.Config("test-cluster", "approved-subnet", "sg",
                    Map.of("sample", new OtpTaskStartup.Target(VERSION, DEF))), null, ecs, clock);

    @Test
    void 같은_판의_교체_주소만_다시_찾고_복수_태스크는_사용하지_않는다() {
        Instant start = Instant.parse("2026-12-07T00:00:00Z");
        when(clock.instant()).thenReturn(start);
        assertThat(service.privateAddress("sample", "b".repeat(64))).isEmpty();
        verifyNoInteractions(ecs);
        when(ecs.listTasks(org.mockito.ArgumentMatchers.<Consumer<ListTasksRequest.Builder>>any()))
                .thenReturn(ListTasksResponse.builder().taskArns("task-a").build(),
                        ListTasksResponse.builder().taskArns("task-b").build(),
                        ListTasksResponse.builder().taskArns("task-b", "task-c").build());
        when(ecs.describeTasks(org.mockito.ArgumentMatchers.<Consumer<DescribeTasksRequest.Builder>>any()))
                .thenReturn(reply("10.200.1.8", "approved-subnet"), reply("10.200.1.9", "approved-subnet"));

        assertThat(service.privateAddress("sample", VERSION)).contains("10.200.1.8");
        assertThat(service.privateAddress("sample", VERSION)).contains("10.200.1.8");
        verify(ecs).describeTasks(org.mockito.ArgumentMatchers.<Consumer<DescribeTasksRequest.Builder>>any());
        when(clock.instant()).thenReturn(start.plusSeconds(6));
        assertThat(service.privateAddress("sample", VERSION)).contains("10.200.1.9");
        when(clock.instant()).thenReturn(start.plusSeconds(12));
        assertThat(service.privateAddress("sample", VERSION)).isEmpty();
        verify(ecs, times(2)).describeTasks(org.mockito.ArgumentMatchers.<Consumer<DescribeTasksRequest.Builder>>any());
    }

    @Test
    void 승인된_서브넷_외의_주소는_준비_중으로_남긴다() {
        when(clock.instant()).thenReturn(Instant.parse("2026-12-07T00:00:00Z"));
        when(ecs.listTasks(org.mockito.ArgumentMatchers.<Consumer<ListTasksRequest.Builder>>any()))
                .thenReturn(ListTasksResponse.builder().taskArns("task-x").build());
        when(ecs.describeTasks(org.mockito.ArgumentMatchers.<Consumer<DescribeTasksRequest.Builder>>any()))
                .thenReturn(reply("10.200.1.8", "other-subnet"));

        assertThat(service.privateAddress("sample", VERSION)).isEmpty();
    }

    private static DescribeTasksResponse reply(String address, String subnet) {
        return DescribeTasksResponse.builder().tasks(Task.builder()
                .lastStatus("RUNNING").taskDefinitionArn("arn:aws:ecs:region:account:task-definition/" + DEF)
                .attachments(Attachment.builder().type("ElasticNetworkInterface").details(
                        KeyValuePair.builder().name("privateIPv4Address").value(address).build(),
                        KeyValuePair.builder().name("subnetId").value(subnet).build()).build()).build()).build();
    }
}
