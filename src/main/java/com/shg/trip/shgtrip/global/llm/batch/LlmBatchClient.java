package com.shg.trip.shgtrip.global.llm.batch;

import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmRoutes;
import com.shg.trip.shgtrip.global.llm.LlmTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/**
 * 배치 작업의 공급자 선택과 차단. 새 제출은 작업 경로의 공급자로만 보내고, 끈 공급자의 배치는 제출도 결과 받기도 하지 않는다.
 * 끈 공급자에 남은 배치의 결과 회수는 운영자가 그 공급자를 켜는 설정 변경으로만 한다.
 */
@Slf4j
@Component
@Profile("batch")
public class LlmBatchClient {

    private final LlmRoutes routes;
    private final Map<LlmProvider, LlmBatchAdapter> adapters = new EnumMap<>(LlmProvider.class);

    public LlmBatchClient(LlmRoutes routes, List<LlmBatchAdapter> adapters) {
        this.routes = routes;
        adapters.forEach(a -> this.adapters.put(a.provider(), a));
    }

    public LlmRoute route(LlmTask task) {
        return routes.route(task);
    }

    /** 이 작업을 지금 제출할 수 있는가(공급자가 켜져 있고 키가 있다). */
    public boolean available(LlmTask task) {
        LlmBatchAdapter adapter = adapterFor(routes.route(task).provider());
        return adapter != null && adapter.hasApiKey();
    }

    /** @return 배치 id. 제출하지 못했으면 null */
    public String submit(LlmTask task, List<LlmBatchItem> items) {
        LlmRoute route = routes.route(task);
        LlmBatchAdapter adapter = adapterFor(route.provider());
        if (adapter == null) {
            log.error("비활성 공급자 배치 제출 차단: {} ({})", route.provider().key, task.key);
            return null;
        }
        String id = adapter.submit(route, items);
        if (id != null) {
            log.info("배치 제출 task={} provider={} model={} batchId={} 요청 {}건", task.key, route.provider().key,
                    route.model(), id, items.size());
        }
        return id;
    }

    public LlmBatchPoll poll(String batchId, long deadlineMs) {
        LlmBatchAdapter adapter = owner(batchId);
        return adapter == null ? LlmBatchPoll.failed(batchId) : adapter.poll(batchId, deadlineMs);
    }

    public List<LlmBatchResult> download(LlmBatchPoll poll) {
        LlmBatchAdapter adapter = owner(poll.batchId());
        return adapter == null ? null : adapter.download(poll);
    }

    private LlmBatchAdapter owner(String batchId) {
        for (LlmBatchAdapter adapter : adapters.values()) {
            if (!adapter.owns(batchId)) continue;
            if (!routes.enabled(adapter.provider())) {
                log.error("비활성 공급자 배치 조회 차단: {} batchId={}. 결과 회수는 그 공급자를 켜는 승인된 설정 변경으로만 한다",
                        adapter.provider().key, batchId);
                return null;
            }
            return adapter;
        }
        log.error("공급자를 알 수 없는 배치 id: {}", batchId);
        return null;
    }

    private LlmBatchAdapter adapterFor(LlmProvider provider) {
        return routes.enabled(provider) ? adapters.get(provider) : null;
    }
}
