package com.lrj.platform.protocol.eval;

/**
 * 单条评测用例的执行结果：是否通过、HTTP 状态、错误信息、响应片段、耗时，及 oracle 断言是否命中
 * ({@code oracleMatched}) 与其期望值。见 {@link EvalCase}、{@link EvalRunReply}。
 */
public record EvalCaseResult(String id,
                             boolean passed,
                             int status,
                             String error,
                             String responseSnippet,
                             long durationMs,
                             boolean oracleMatched,
                             String oracleExpected,
                             String workspaceTrace) {

    public EvalCaseResult(String id, boolean passed, int status, String error, String responseSnippet,
                          long durationMs, boolean oracleMatched, String oracleExpected) {
        this(id, passed, status, error, responseSnippet, durationMs, oracleMatched, oracleExpected, null);
    }

    /** 只接受由应用返回的规范 UUID，不把响应正文、密钥或任意头作为关联字段。 */
    public EvalCaseResult withTrace(String trace) {
        if (trace == null || !trace.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")) return this;
        return new EvalCaseResult(id, passed, status, error, responseSnippet, durationMs, oracleMatched, oracleExpected, trace);
    }

    public EvalCaseResult(String id,
                          boolean passed,
                          int status,
                          String error,
                          String responseSnippet,
                          long durationMs) {
        this(id, passed, status, error, responseSnippet, durationMs, true, null);
    }
}
