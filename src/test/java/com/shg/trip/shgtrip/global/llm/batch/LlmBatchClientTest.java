package com.shg.trip.shgtrip.global.llm.batch;

import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmRoutes;
import com.shg.trip.shgtrip.global.llm.LlmRoutingFixtures;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class LlmBatchClientTest {

    private final LlmBatchAdapter openai = adapter(LlmProvider.OPENAI, "batch_");
    private final LlmBatchAdapter anthropic = adapter(LlmProvider.ANTHROPIC, "msgbatch_");

    private static LlmBatchAdapter adapter(LlmProvider provider, String prefix) {
        LlmBatchAdapter a = mock(LlmBatchAdapter.class);
        when(a.provider()).thenReturn(provider);
        when(a.hasApiKey()).thenReturn(true);
        when(a.owns(anyString())).thenAnswer(inv -> inv.<String>getArgument(0).startsWith(prefix));
        return a;
    }

    private LlmBatchClient client(LlmRoutes routes) {
        return new LlmBatchClient(routes, List.of(openai, anthropic));
    }

    private static List<LlmBatchItem> items() {
        return List.of(new LlmBatchItem("place_1", LlmRequest.of(LlmTask.PLACE_ENRICH_BATCH, "지침", "장소", 100)));
    }

    @Test
    @DisplayName("새 제출은 작업 경로의 공급자로만 보낸다")
    void submitsToRouteProvider() {
        when(openai.submit(any(), anyList())).thenReturn("batch_1");

        assertThat(client(LlmRoutingFixtures.routes()).submit(LlmTask.PLACE_ENRICH_BATCH, items())).isEqualTo("batch_1");

        verify(anthropic, never()).submit(any(), anyList());
    }

    @Test
    @DisplayName("키가 없으면 제출할 수 없다고 알린다")
    void unavailableWithoutKey() {
        when(openai.hasApiKey()).thenReturn(false);

        assertThat(client(LlmRoutingFixtures.routes()).available(LlmTask.PLACE_LINK_BATCH)).isFalse();
    }

    @Test
    @DisplayName("꺼진 Anthropic에 남은 배치는 조회도 결과 받기도 하지 않는다")
    void blocksDisabledProviderBatches() {
        LlmBatchClient client = client(LlmRoutingFixtures.routes());

        LlmBatchPoll poll = client.poll("msgbatch_old", Long.MAX_VALUE);

        assertThat(poll.ready()).isFalse();
        assertThat(client.download(new LlmBatchPoll("msgbatch_old", List.of("https://x"), false))).isNull();
        verify(anthropic, never()).poll(anyString(), anyLong());
        verify(anthropic, never()).download(any());
    }

    @Test
    @DisplayName("배치 id 접두어로 만든 공급자를 찾아 조회한다")
    void routesPollByBatchId() {
        LlmBatchClient client = client(new LlmRoutes(LlmRoutingFixtures.applicationYml(
                Map.of("LLM_ENABLED_PROVIDERS", "openai,anthropic"))));
        LlmBatchPoll ready = new LlmBatchPoll("msgbatch_old", List.of("https://x"), false);
        when(anthropic.poll("msgbatch_old", 10L)).thenReturn(ready);
        when(openai.poll("batch_new", 10L)).thenReturn(LlmBatchPoll.timedOut("batch_new"));

        assertThat(client.poll("msgbatch_old", 10L)).isEqualTo(ready);
        assertThat(client.poll("batch_new", 10L).timedOut()).isTrue();
    }

    @Test
    @DisplayName("어느 공급자 것도 아닌 배치 id는 조회하지 않는다")
    void unknownBatchId() {
        LlmBatchClient client = client(LlmRoutingFixtures.routes());

        assertThat(client.poll("unknown_1", 10L).ready()).isFalse();
        verify(openai, never()).poll(anyString(), anyLong());
    }
}
