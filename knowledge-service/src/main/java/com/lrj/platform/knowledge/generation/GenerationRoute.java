package com.lrj.platform.knowledge.generation;

import java.util.Objects;

/** 纯路由决策。持久层须对完整旧快照做条件提交，不能将本对象当作授权或租约。 */
public record GenerationRoute(String partition, String generation, long epoch, long readFence,
                              long sequence, Gate gate, boolean blocked, GenerationSpec spec) {
    public enum Gate { OPEN, DRAINING, FROZEN, SUSPENDED }
    public enum Purpose { LIVE, BUILD, CATCH_UP, GC, BOOTSTRAP }
    public record ReadView(String partition, String generation, long epoch, long readFence,
                           String profile, String embeddingSpace) {}
    public record WriteTarget(String partition, String generation, long epoch, String profile,
                              String operation, long fence, Purpose purpose) {}

    public GenerationRoute {
        Objects.requireNonNull(spec);
        Objects.requireNonNull(gate);
        if (partition.isBlank() || generation.isBlank() || epoch < 1 || readFence < 0 || sequence < 0
                || gate == Gate.OPEN && blocked || gate == Gate.SUSPENDED && !blocked)
            throw new IllegalArgumentException("invalid route");
    }

    /** 停读位在整个紧急回切中保持，旧读者不能借同代恢复继续输出。 */
    public ReadView view() {
        require(!blocked);
        return new ReadView(partition, generation, epoch, readFence, spec.fingerprint(), spec.space().id());
    }

    /** 受理时固化目标，排空后不得新受理。 */
    public WriteTarget admit(String operation, long fence) {
        require(gate == Gate.OPEN && !operation.isBlank() && fence > 0);
        return new WriteTarget(partition, generation, epoch, spec.fingerprint(), operation, fence, Purpose.LIVE);
    }

    /** 调用者必须先在目录中查到本次受理且资格仍有效。 */
    public void verifyLive(WriteTarget target, long currentFence) {
        require(!blocked && (gate == Gate.OPEN || gate == Gate.DRAINING) && target.purpose == Purpose.LIVE
                && partition.equals(target.partition) && generation.equals(target.generation)
                && epoch == target.epoch && currentFence > 0 && currentFence == target.fence
                && !target.operation.isBlank() && spec.fingerprint().equals(target.profile));
    }

    /** 仅验证迁移边，审批、排空计数和运行号由目录原子校验。 */
    public GenerationRoute transition(Gate next) {
        require(switch (gate) {
            case OPEN -> next == Gate.DRAINING || next == Gate.SUSPENDED;
            case SUSPENDED -> next == Gate.DRAINING;
            case DRAINING -> next == Gate.FROZEN || next == Gate.SUSPENDED || !blocked && next == Gate.OPEN;
            case FROZEN -> next == Gate.SUSPENDED || !blocked && next == Gate.OPEN;
        });
        boolean stop = next == Gate.SUSPENDED;
        return new GenerationRoute(partition, generation, epoch, stop && !blocked ? Math.incrementExact(readFence)
                : readFence, sequence, next, blocked || stop, spec);
    }

    /** 仅供完成独立复验的恢复操作调用。 */
    public GenerationRoute resumeRead() {
        require(gate == Gate.SUSPENDED);
        return new GenerationRoute(partition, generation, epoch, readFence, sequence, Gate.OPEN, false, spec);
    }

    /** 正切和回切使用同一套前置条件，纪元只增不减。 */
    public GenerationRoute activate(GenerationRoute expected, long watermark, String next, GenerationSpec profile) {
        require(gate == Gate.FROZEN && watermark == sequence && !generation.equals(next)
                && equals(expected));
        return new GenerationRoute(partition, next, Math.incrementExact(epoch), readFence, sequence,
                blocked ? Gate.SUSPENDED : Gate.OPEN, blocked, profile);
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalStateException("INDEX_STATE_CONFLICT");
    }
}
