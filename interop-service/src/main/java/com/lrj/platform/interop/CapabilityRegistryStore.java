package com.lrj.platform.interop;

import com.lrj.platform.protocol.interop.AgentCapabilityRegistry;

import java.util.Optional;

/** Durable last-known-good capability registry store. */
public interface CapabilityRegistryStore {

    Optional<AgentCapabilityRegistry> load();

    void save(AgentCapabilityRegistry registry);

    /** 历史快照没有新鲜度证明，只可用于回退。 */
    default Snapshot snapshot() {
        return new Snapshot(load(), 0, "");
    }

    /** 共享存储在发布前检查刷新起点是否仍有效。冲突时调用方应读取胜出的版本。 */
    default boolean publish(Snapshot observed, AgentCapabilityRegistry registry, long ttlMillis) {
        save(registry);
        return true;
    }

    /** token 仅用于并发比较，不能以 revision 字典序判断新旧。 */
    record Snapshot(Optional<AgentCapabilityRegistry> registry, long remainingMillis, String token) {}
}
