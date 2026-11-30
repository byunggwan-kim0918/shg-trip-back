package com.shg.trip.shgtrip.global.llm;

import com.anthropic.client.AnthropicClient;
import com.anthropic.models.messages.Message;
import com.anthropic.services.blocking.MessageService;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * {@code messages().create(...)} 응답마다 사용량을 {@link LlmUsageMeter}에 넘기는 클라이언트 래퍼.
 * 나머지 동작은 원래 클라이언트에 그대로 맡겨 SDK 재시도·시간 제한이 바뀌지 않는다.
 */
public final class MeteredAnthropicClient {

    private MeteredAnthropicClient() {
    }

    public static AnthropicClient wrap(AnthropicClient client, LlmUsageMeter meter) {
        return proxy(AnthropicClient.class, client, meter);
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(Class<T> type, T target, LlmUsageMeter meter) {
        InvocationHandler handler = (self, method, args) -> {
            Object result;
            try {
                result = method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
            if (result instanceof Message message && "create".equals(method.getName())) {
                meter.record(message);
            } else if (result instanceof MessageService service && !(result instanceof Proxy)) {
                return proxy(MessageService.class, service, meter);
            } else if (result instanceof AnthropicClient client && !(result instanceof Proxy)) {
                return proxy(AnthropicClient.class, client, meter);
            }
            return result;
        };
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
    }
}
