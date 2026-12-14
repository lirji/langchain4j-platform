package com.lrj.platform.conversation.memory.profile;

import java.util.List;

/** 持久化治理契约；开发用内存实现不冒充支持跨实例代次与审计。 */
public interface GovernedProfileStore extends UserProfileStore {
    /** 在对话/抽取前捕获代次，停用返回 -1。 */
    long generation(String tenant, String user);
    /** 原子校验代次并写入待确认候选；过期任务或容量不足返回 false。 */
    boolean offer(String tenant, String user, MemoryItem item, long generation);
    /** 单次事务提交本轮候选，按输入顺序去重并限制容量。 */
    boolean offerBatch(String tenant, String user, MemoryProposalBatch batch);
    /** 读取当前用户治理视图，包括尚未确认和已过期的条目。 */
    Snapshot snapshot(String tenant, String user);
    /** 在当前用户范围内进行版本受控的状态变更。 */
    void decide(String tenant, String user, long recordId, Decision decision);
    /** 使用用户代次作为开关变更的并发条件。 */
    void settings(String tenant, String user, long expectedGeneration, boolean enabled);
    /** 稳定游标分页；身份来自调用上下文，不能从客户端覆盖。 */
    List<Audit> audit(String tenant, String user, long beforeId, int limit);

    /** 指定作用域只读，管理权始终归所有者。 */
    void access(String tenant, String user, long id, Access access);
    /** 自动提取和手动记忆分别控制。 */
    void extraction(String tenant, String user, long generation, boolean enabled);
    /** 仅返回本人仍保留的修订。 */
    List<Version> versions(String tenant, String user, long id);
    /** 模型调用前复核可见性与版本，记录实际入选。 */
    boolean used(String tenant, String user, long generation, List<Long> ids, List<Long> revisions);

    record Version(long version, String text, String type, long occurredAtEpochMs) {}
    record Access(Long expectedVersion, String visibility, String audience) {
        /** 只允许服务端已定义的完整角色集合，禁止通配符。 */
        boolean valid() {
            if (expectedVersion == null || visibility == null || audience == null) return false;
            return switch (visibility) {
                case "USER" -> audience.isEmpty();
                case "SESSION" -> audience.matches("[A-Za-z0-9_-]{1,96}");
                case "TASK" -> audience.matches("[A-Za-z0-9_-]{1,128}");
                case "AGENT", "SHARED" -> {
                    var roles = java.util.Arrays.asList(audience.split(",", -1));
                    yield roles.size() == roles.stream().distinct().count()
                            && roles.stream().allMatch(java.util.Set.of("assistant", "worker", "synthesis")::contains)
                            && ("AGENT".equals(visibility) ? roles.size() == 1 : roles.size() > 1);
                }
                default -> false;
            };
        }
    }
    enum Action { APPROVE, REJECT, FORGET, UPDATE, PIN, UNPIN, REPLACE, MERGE }
    record Decision(Long expectedVersion, Action action, String text, String type, Long expiresAtEpochMs,
                    Long targetId, Long targetVersion) {
        public Decision(Long expectedVersion, Action action, String text, String type, Long expiresAtEpochMs) {
            this(expectedVersion, action, text, type, expiresAtEpochMs, null, null);
        }
    }
    record Snapshot(boolean enabled, long generation, List<Entry> items, boolean autoExtract) {
        /** 所有召回入口统一排除待确认、已过期及已停用的记忆。 */
        List<MemoryItem> activeItems() {
            return activeEntries().stream().map(Entry::legacy).toList();
        }

        /** 固定优先，同组按衰减重要性与记录号排序。排序不改变管理列表的原有顺序。 */
        List<Entry> ranked() {
            long now = System.currentTimeMillis();
            return activeEntries().stream().sorted(java.util.Comparator.comparing(Entry::pinned)
                    .thenComparingInt(row -> row.score(now)).thenComparingLong(Entry::recordId).reversed()).toList();
        }

        private List<Entry> activeEntries() {
            return visible("USER", "").toList();
        }

        /** 共享权限只对精确匹配的角色生效，作用域间互不继承。 */
        java.util.stream.Stream<Entry> visible(String scope, String key) {
            if (!enabled) return java.util.stream.Stream.empty();
            long now = System.currentTimeMillis();
            return items.stream().filter(row -> "ACTIVE".equals(row.state()))
                    .filter(row -> row.expiresAtEpochMs() == null || row.expiresAtEpochMs() > now)
                    .filter(row -> ("AGENT".equals(scope) && "SHARED".equals(row.visibility()))
                            ? java.util.Arrays.asList(row.audience().split(",")).contains(key)
                            : scope.equals(row.visibility()) && key.equals(row.audience()));
        }
    }
    record Entry(long recordId, String id, String text, String type, long createdAtEpochMs,
                 String sourceChatId, String state, long version, boolean pinned, Long expiresAtEpochMs, Integer confidence,
                 String visibility, String audience, long useCount, Long lastUsed) {
        /** 30 天衰减，频率提升有上限。固定项始终优先，不自动删除低分条目。 */
        @com.fasterxml.jackson.annotation.JsonProperty("importance")
        public int importance() {
            return score(System.currentTimeMillis());
        }

        int score(long now) {
            double days = Math.max(0d, (double) now - (lastUsed == null ? createdAtEpochMs : lastUsed)) / 86400000;
            return (int) Math.round(40 / (1 + days / 30) + Math.min(30, 8 * Math.log1p(useCount))
                    + (confidence == null ? 15 : confidence * 0.2) + (pinned ? 10 : 0));
        }

        /** 旧外部 DTO 保持不变；治理字段只由新接口提供。 */
        MemoryItem legacy() { return new MemoryItem(id, text, type, createdAtEpochMs, sourceChatId); }
    }
    record Audit(long auditId, long recordId, String action, long version, long occurredAtEpochMs) {}
}
