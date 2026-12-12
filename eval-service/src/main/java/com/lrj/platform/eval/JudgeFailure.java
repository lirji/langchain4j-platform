package com.lrj.platform.eval;

import com.lrj.platform.protocol.eval.EvalCaseResult;

/** 评审未完成，必须与答案低分分开报告，双跑两侧同时故障也不能放行。 */
final class JudgeFailure extends RuntimeException {
    JudgeFailure(String code) {
        super(code);
    }

    static boolean incomplete(EvalCaseResult result) {
        return !result.passed() && result.error() != null && result.error().startsWith("JUDGE_");
    }
}
