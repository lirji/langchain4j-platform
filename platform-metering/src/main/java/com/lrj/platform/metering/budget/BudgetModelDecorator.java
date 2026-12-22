package com.lrj.platform.metering.budget;

import com.fasterxml.jackson.annotation.JsonAutoDetect;
import com.lrj.platform.gateway.ChatModelDecorator;
import com.lrj.platform.gateway.NexusRecovery;
import com.lrj.platform.metering.TokenBudgetChatModelListener;
import com.lrj.platform.security.TenantContext;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.model.ModelProvider;
import dev.langchain4j.model.chat.*;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.response.*;
import dev.langchain4j.model.openai.OpenAiChatRequestParameters;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.module.SimpleModule;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/** 准入异常必须在 listener 外抛出；成功结算与流式回调共享发起时的预留身份。 */
public final class BudgetModelDecorator implements ChatModelDecorator {
    private final BudgetLedger ledger;
    private final ReservationBudgetProperties props;
    // 计量固定读取消息字段，避免 Web 层命名策略或日期配置改变预留量。
    private static final JsonMapper BUDGET_JSON = JsonMapper.builder()
            // 按旧版两个 Unicode 转义计量补充字符，避免同一请求升级后少预留 8 字节。
            .disable(JsonWriteFeature.COMBINE_UNICODE_SURROGATES_IN_UTF8)
            .changeDefaultVisibility(visibility -> visibility.withFieldVisibility(JsonAutoDetect.Visibility.ANY))
            .addModule(new SimpleModule().addSerializer(ImageContent.class, new ValueSerializer<>() {
                @Override
                public void serialize(ImageContent image, JsonGenerator output, SerializationContext context) {
                    // 图片按独立额度预留，不将 base64 当作文本预算。
                    output.writeStartObject();
                    output.writeStringProperty("type", "image");
                    output.writeEndObject();
                }
            }))
            .build();

    public BudgetModelDecorator(BudgetLedger ledger, ReservationBudgetProperties props) {
        this.ledger = ledger; this.props = props;
    }

    @Override public boolean replaces(ChatModelListener listener) { return listener instanceof TokenBudgetChatModelListener; }

    @Override
    public ChatModel decorate(ChatModel delegate) {
        return new ChatModel() {
            @Override public ChatResponse chat(ChatRequest request, ChatRequestOptions options) {
                var prepared = prepare(request, delegate.defaultRequestParameters());
                var reservation = reserve(prepared);
                // 调用异常可能发生在提供商已计费之后；保持预留，禁止按零 usage 自动退款。
                ChatResponse response;
                try { response = delegate.chat(prepared.request(), options); }
                catch (RuntimeException failure) {
                    recover(reservation, failure);
                    throw failure;
                }
                settle(reservation, response);
                return response;
            }
            @Override public ChatRequestParameters defaultRequestParameters() { return delegate.defaultRequestParameters(); }
            @Override public ModelProvider provider() { return delegate.provider(); }
            @Override public Set<Capability> supportedCapabilities() { return delegate.supportedCapabilities(); }
            @Override public List<ChatModelListener> listeners() { return delegate.listeners(); }
        };
    }

    @Override
    public StreamingChatModel decorate(StreamingChatModel delegate) {
        return new StreamingChatModel() {
            @Override public void chat(ChatRequest request, ChatRequestOptions options, StreamingChatResponseHandler handler) {
                var prepared = prepare(request, delegate.defaultRequestParameters());
                var reservation = reserve(prepared);
                var terminal = new AtomicBoolean();
                delegate.chat(prepared.request(), options, new StreamingChatResponseHandler() {
                    @Override public void onPartialResponse(String value) { if (!terminal.get()) handler.onPartialResponse(value); }
                    @Override public void onPartialResponse(PartialResponse value, PartialResponseContext context) {
                        if (!terminal.get()) handler.onPartialResponse(value, context);
                    }
                    @Override public void onPartialThinking(PartialThinking value) { if (!terminal.get()) handler.onPartialThinking(value); }
                    @Override public void onPartialThinking(PartialThinking value, PartialThinkingContext context) {
                        if (!terminal.get()) handler.onPartialThinking(value, context);
                    }
                    @Override public void onPartialToolCall(PartialToolCall value) { if (!terminal.get()) handler.onPartialToolCall(value); }
                    @Override public void onPartialToolCall(PartialToolCall value, PartialToolCallContext context) {
                        if (!terminal.get()) handler.onPartialToolCall(value, context);
                    }
                    @Override public void onCompleteToolCall(CompleteToolCall value) { if (!terminal.get()) handler.onCompleteToolCall(value); }
                    @Override public void onCompleteResponse(ChatResponse response) {
                        if (!terminal.compareAndSet(false, true)) return;
                        try { settle(reservation, response); }
                        catch (RuntimeException e) { handler.onError(e); return; }
                        handler.onCompleteResponse(response);
                    }
                    @Override public void onError(Throwable error) {
                        if (terminal.compareAndSet(false, true)) {
                            recover(reservation, error);
                            handler.onError(error);
                        }
                    }
                });
            }
            @Override public ChatRequestParameters defaultRequestParameters() { return delegate.defaultRequestParameters(); }
            @Override public ModelProvider provider() { return delegate.provider(); }
            @Override public Set<Capability> supportedCapabilities() { return delegate.supportedCapabilities(); }
            @Override public List<ChatModelListener> listeners() { return delegate.listeners(); }
        };
    }

    private Prepared prepare(ChatRequest request, ChatRequestParameters defaults) {
        var merged = defaults.overrideWith(request.parameters());
        int output = merged.maxOutputTokens() == null ? props.getMaxOutputTokens() : merged.maxOutputTokens();
        if (output <= 0 || output > props.getMaxOutputTokens()) throw new IllegalArgumentException("model output exceeds budget limit");
        try {
            // UTF-8 字节给文本 token 的保守预算，加上角色/工具封装余量；图片另外预留上限。
            long bytes = BUDGET_JSON.writeValueAsBytes(request.messages()).length
                    + BUDGET_JSON.writeValueAsBytes(merged.toolSpecifications()).length;
            if (bytes > props.getMaxInputBytes()) throw new IllegalArgumentException("model input exceeds budget limit");
            long images = request.messages().stream().filter(m -> m instanceof dev.langchain4j.data.message.UserMessage)
                    .map(m -> (dev.langchain4j.data.message.UserMessage) m)
                    .flatMap(m -> m.contents().stream()).filter(c -> c instanceof ImageContent).count();
            var parameters = OpenAiChatRequestParameters.builder().overrideWith(merged).maxOutputTokens(output).build();
            return new Prepared(request.toBuilder().parameters(parameters).build(),
                    bytes + request.messages().size() * 256L + images * props.getImageTokenAllowance() + output);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("unable to bound model input", e);
        }
    }

    private BudgetLedger.Reservation reserve(Prepared p) {
        var tenant = TenantContext.current();
        if (TenantContext.ANONYMOUS.equals(tenant)) throw new IllegalStateException("authenticated model identity required");
        try { return ledger.reserve(tenant.tenantId(), tenant.userId(), UUID.randomUUID().toString(), p.tokens()); }
        catch (BudgetLedger.Exceeded | BudgetLedger.Conflict e) { throw e; }
        catch (RuntimeException unavailable) { throw new BudgetLedger.Unavailable(unavailable); }
    }

    /** 只有网关已确认成功且用量完整才结算，原模型失败仍返回上层。 */
    private void recover(BudgetLedger.Reservation reservation, Throwable failure) {
        NexusRecovery.usage(failure).ifPresent(tokens -> {
            try { ledger.settle(reservation, tokens); }
            catch (RuntimeException unavailable) { failure.addSuppressed(unavailable); }
        });
    }

    private void settle(BudgetLedger.Reservation reservation, ChatResponse response) {
        if (response == null || response.tokenUsage() == null) return;
        var usage = response.tokenUsage();
        if (usage.inputTokenCount() == null || usage.outputTokenCount() == null) return;
        if (usage.inputTokenCount() < 0 || usage.outputTokenCount() < 0)
            throw new IllegalStateException("model returned invalid token usage");
        try { ledger.settle(reservation, (long) usage.inputTokenCount() + usage.outputTokenCount()); }
        catch (BudgetLedger.Conflict e) { throw e; }
        catch (RuntimeException unavailable) { throw new BudgetLedger.Unavailable(unavailable); }
    }

    private record Prepared(ChatRequest request, long tokens) {}
}
