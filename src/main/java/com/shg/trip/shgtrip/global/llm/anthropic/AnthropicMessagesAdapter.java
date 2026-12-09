package com.shg.trip.shgtrip.global.llm.anthropic;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.RequestOptions;
import com.anthropic.errors.AnthropicIoException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.BadRequestException;
import com.anthropic.errors.InternalServerException;
import com.anthropic.errors.NotFoundException;
import com.anthropic.errors.PermissionDeniedException;
import com.anthropic.errors.RateLimitException;
import com.anthropic.errors.UnauthorizedException;
import com.anthropic.errors.UnprocessableEntityException;
import com.anthropic.models.messages.CacheControlEphemeral;
import com.anthropic.models.messages.ContentBlock;
import com.anthropic.models.messages.JsonOutputFormat;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.TextBlockParam;
import com.anthropic.models.messages.ThinkingConfigDisabled;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolChoiceAuto;
import com.anthropic.models.messages.Usage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.shg.trip.shgtrip.global.llm.LlmException;
import com.shg.trip.shgtrip.global.llm.LlmException.Kind;
import com.shg.trip.shgtrip.global.llm.LlmProvider;
import com.shg.trip.shgtrip.global.llm.LlmProviderAdapter;
import com.shg.trip.shgtrip.global.llm.LlmRequest;
import com.shg.trip.shgtrip.global.llm.LlmResponse;
import com.shg.trip.shgtrip.global.llm.LlmResponse.Status;
import com.shg.trip.shgtrip.global.llm.LlmRoute;
import com.shg.trip.shgtrip.global.llm.LlmSchema;
import com.shg.trip.shgtrip.global.llm.LlmUsage;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Anthropic Messages API 호출 한 번. 운영에서는 공급자를 꺼 두어 {@code LlmGateway}가 여기까지 오지 않는다.
 * 고정 지침은 system 블록에 두고 캐시 표시를 단다.
 */
@Component
public class AnthropicMessagesAdapter implements LlmProviderAdapter {

    private final AnthropicClient client;
    private final ObjectMapper objectMapper;

    public AnthropicMessagesAdapter(AnthropicClient client, ObjectMapper objectMapper) {
        // 재시도는 LlmGateway가 한 번만 한다. SDK 재시도가 겹치면 시도 횟수와 비용이 설정보다 커진다.
        this.client = client.withOptions(o -> o.maxRetries(0));
        this.objectMapper = objectMapper;
    }

    @Override
    public LlmProvider provider() {
        return LlmProvider.ANTHROPIC;
    }

    @Override
    public LlmResponse call(LlmRoute route, LlmRequest request) {
        Message message;
        try {
            message = client.messages().create(params(route, request),
                    RequestOptions.builder().timeout(request.effectiveTimeout(route)).build());
        } catch (RateLimitException e) {
            throw new LlmException(Kind.RATE_LIMITED, "Anthropic HTTP 429", null, e);
        } catch (InternalServerException e) {
            throw new LlmException(Kind.TRANSIENT, "Anthropic HTTP " + e.statusCode(), null, e);
        } catch (NotFoundException e) {
            throw new LlmException(Kind.NOT_FOUND, "Anthropic HTTP 404", null, e);
        } catch (BadRequestException | UnprocessableEntityException e) {
            throw new LlmException(Kind.INVALID_REQUEST, "Anthropic HTTP " + e.statusCode(), null, e);
        } catch (UnauthorizedException | PermissionDeniedException e) {
            throw new LlmException(Kind.AUTH, "Anthropic HTTP " + e.statusCode(), null, e);
        } catch (AnthropicServiceException e) {
            throw new LlmException(e.statusCode() >= 500 ? Kind.TRANSIENT : Kind.INVALID_REQUEST,
                    "Anthropic HTTP " + e.statusCode(), null, e);
        } catch (AnthropicIoException e) {
            boolean timeout = e.getCause() instanceof java.io.InterruptedIOException;
            throw new LlmException(timeout ? Kind.TIMEOUT : Kind.UNKNOWN_OUTCOME, "Anthropic 응답 유실", null, e);
        }
        return read(message, request.schema(), route.model());
    }

    MessageCreateParams params(LlmRoute route, LlmRequest request) {
        MessageCreateParams.Builder b = MessageCreateParams.builder()
                .model(route.model())
                .maxTokens(route.outputTokens(request.maxOutputTokens()))
                .addUserMessage(request.user());
        if (request.system() != null) {
            b.systemOfTextBlockParams(List.of(TextBlockParam.builder().text(request.system())
                    .cacheControl(CacheControlEphemeral.builder().build()).build()));
        }
        OutputConfig.Builder output = null;
        if (route.reasoningOff()) {
            b.thinking(ThinkingConfigDisabled.builder().build());
        } else {
            output = OutputConfig.builder().effort(OutputConfig.Effort.of(route.effort().toLowerCase(Locale.ROOT)));
        }
        LlmSchema schema = request.schema();
        if (schema != null && schema.tool()) {
            b.addTool(tool(schema));
            if (route.forcedToolChoice()) b.toolToolChoice(schema.name());
            else b.toolChoice(ToolChoiceAuto.builder().build());
        } else if (schema != null) {
            if (output == null) output = OutputConfig.builder();
            output.format(JsonOutputFormat.builder().schema(formatSchema(schema.schema())).build());
        }
        if (output != null) b.outputConfig(output.build());
        return b.build();
    }

    @SuppressWarnings("unchecked")
    private static Tool tool(LlmSchema schema) {
        Tool.InputSchema.Properties.Builder props = Tool.InputSchema.Properties.builder();
        ((Map<String, Object>) schema.schema().getOrDefault("properties", Map.of()))
                .forEach((k, v) -> props.putAdditionalProperty(k, JsonValue.from(v)));
        Tool.InputSchema.Builder input = Tool.InputSchema.builder().properties(props.build());
        if (schema.schema().get("required") instanceof List<?> required) {
            input.required(required.stream().map(String::valueOf).toList());
        }
        Tool.Builder tool = Tool.builder().name(schema.name()).inputSchema(input.build());
        if (schema.description() != null) tool.description(schema.description());
        return tool.build();
    }

    private static JsonOutputFormat.Schema formatSchema(Map<String, Object> schema) {
        JsonOutputFormat.Schema.Builder b = JsonOutputFormat.Schema.builder();
        schema.forEach((k, v) -> b.putAdditionalProperty(k, JsonValue.from(v)));
        return b.build();
    }

    LlmResponse read(Message message, LlmSchema schema, String model) {
        LlmUsage usage = usage(message, model);
        StopReason stop = message.stopReason().orElse(null);
        String text = message.content().stream().filter(ContentBlock::isText).map(b -> b.asText().text())
                .collect(Collectors.joining());
        if (StopReason.MAX_TOKENS.equals(stop)) return new LlmResponse(Status.TRUNCATED, text, null, usage, message.id(), 0);
        if (StopReason.REFUSAL.equals(stop)) return new LlmResponse(Status.REFUSED, text, null, usage, message.id(), 0);
        if (schema == null) return new LlmResponse(Status.COMPLETED, text, null, usage, message.id(), 0);
        try {
            JsonNode structured = schema.tool()
                    ? message.content().stream().filter(ContentBlock::isToolUse)
                    .filter(b -> schema.name().equals(b.asToolUse().name())).findFirst()
                    .map(b -> b.asToolUse()._input().convert(JsonNode.class)).orElse(null)
                    : objectMapper.readTree(text);
            if (structured == null || !structured.isObject()) {
                return new LlmResponse(Status.MALFORMED, text, null, usage, message.id(), 0);
            }
            return new LlmResponse(Status.COMPLETED, structured.toString(), structured, usage, message.id(), 0);
        } catch (IOException | RuntimeException e) {
            return new LlmResponse(Status.MALFORMED, text, null, usage, message.id(), 0);
        }
    }

    private static LlmUsage usage(Message message, String model) {
        Usage u = message.usage();
        if (u == null) return null;
        String answered = message.model() == null ? model : message.model().asString();
        return new LlmUsage(LlmProvider.ANTHROPIC, answered, u.inputTokens(), u.cacheReadInputTokens().orElse(0L),
                u.cacheCreationInputTokens().orElse(0L), 0, u.outputTokens(), 0, true);
    }
}
