package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.metering.CostCalculator;
import com.lrj.platform.gateway.NexusReceipt;
import com.lrj.platform.metering.CostProperties;
import com.lrj.platform.security.TenantContext;
import com.lrj.platform.security.WorkspaceLedger;
import dev.langchain4j.model.chat.listener.*;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
import java.util.*;

/** 在调用开始时固定身份与应用，流式回调切线程时仍按原租户归集，不记录模型输入和响应。 */
@Component
@ConditionalOnProperty(name="app.workspace.ledger", havingValue="true")
final class UsageJournal implements ChatModelListener {
    private record Origin(TenantContext.Tenant actor, String app, String trace, long start) {}
    private static final String ORIGIN="workspace.origin";
    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final Optional<CostProperties> pricing;
    UsageJournal(StringRedisTemplate redis,ObjectMapper json,Optional<CostProperties> pricing) {
        this.redis=redis;
        this.json=json;
        this.pricing=pricing;
    }

    @Override public void onRequest(ChatModelRequestContext ctx) {
        if(TenantContext.captureRaw()==null)return;
        ctx.attributes().put(ORIGIN,new Origin(TenantContext.current(),MDC.get("workspaceApp"),
                Optional.ofNullable(MDC.get("workspaceTrace")).orElse(MDC.get("traceId")),System.nanoTime()));
    }

    @Override public void onResponse(ChatModelResponseContext ctx) {
        var usage=ctx.chatResponse().tokenUsage();
        String model=ctx.chatRequest().parameters().modelName();
        if(model==null)model=ctx.chatResponse().metadata().modelName();
        Double cost = usage == null ? null : estimate(model, usage.inputTokenCount(), usage.outputTokenCount());
        record(ctx.attributes().get(ORIGIN),model,200,usage==null||usage.totalTokenCount()==null?null:
                usage.totalTokenCount().longValue(),cost,NexusReceipt.from(ctx.chatResponse()));
    }

    /** 与运营账本共享价格配置，缺少任一计量字段时保留未知。 */
    Double estimate(String model, Integer input, Integer output) {
        if (input == null || output == null || pricing.isEmpty()) return null;
        var props = pricing.get();
        var rate = props.resolveRate(model);
        if (!props.isEnabled() || !"USD".equalsIgnoreCase(props.getCurrency())
                || (rate.getInput() <= 0 && rate.getOutput() <= 0)) return null;
        return new CostCalculator(props).compute(model, CostCalculator.Tokens.of(input, output)).totalUsd();
    }

    @Override public void onError(ChatModelErrorContext ctx) {
        record(ctx.attributes().get(ORIGIN),ctx.chatRequest().parameters().modelName(),502,null,null,null);
    }

    /** 每次执行仅记一笔，不保存问题、检索片段、工具参数或输出。 */
    record Run(long at, String agent, boolean success, Integer hits, int tools) {}

    void execution(String tenant, String agent, boolean success, Integer hits, int tools) {
        try {
            var run = new Run(System.currentTimeMillis(), agent, success, hits, tools);
            redis.execute(WorkspaceLedger.APPEND, List.of(WorkspaceLedger.prefix(tenant)+"agent-runs"),
                    json.writeValueAsString(run));
        } catch (RuntimeException ignored) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("智能体执行统计写入失败");
        }
    }

    private void record(Object value,String model,int status,Long tokens,Double cost,NexusReceipt receipt) {
        if(!(value instanceof Origin o))return;
        var e=new WorkspaceLedger.Event(System.currentTimeMillis(),o.actor().userId(),"MODEL","conversation",
                status,(System.nanoTime()-o.start())/1000000,model,o.app(),tokens,cost,o.trace(),o.actor().department(),
                receipt==null?null:receipt.request(),receipt==null?null:receipt.project(),
                receipt==null?null:receipt.deployment(),receipt==null?null:receipt.revision());
        try {
            redis.execute(WorkspaceLedger.APPEND,List.of(WorkspaceLedger.prefix(o.actor().tenantId())+"events"),
                    json.writeValueAsString(e));
        } catch(RuntimeException ignored) {
            org.slf4j.LoggerFactory.getLogger(getClass()).warn("模型计量明细写入失败");
        }
    }
}
