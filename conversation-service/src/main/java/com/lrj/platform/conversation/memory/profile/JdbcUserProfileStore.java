package com.lrj.platform.conversation.memory.profile;

import com.lrj.platform.conversation.memory.profile.mapper.UserProfileStoreMapper;
import com.lrj.platform.conversation.memory.profile.mapper.UserProfileStoreRow;
import com.lrj.platform.persistence.PlusMapperFactory;
import com.lrj.platform.persistence.Rows;

import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;

/** MySQL 权威画像存储；所有者锁统一保护候选、代次、容量、状态与审计。 */
public final class JdbcUserProfileStore implements GovernedProfileStore {
    private static final int MAX_ITEMS = 1000;
    private static final java.util.function.BiFunction<UserProfileStoreRow, Integer, Entry> ENTRY = (rs, row) -> new Entry(Rows.longValue(rs.recordId),
            rs.memoryId, rs.memoryText, rs.memoryType,
            Rows.longValue(rs.createdAt), rs.sourceChatId, rs.memoryState,
            Rows.longValue(rs.revision), Boolean.TRUE.equals(rs.pinned), rs.expiresAt, rs.confidence,
            rs.visibility, rs.audience, Rows.longValue(rs.useCount), rs.lastUsed);
    private final UserProfileStoreMapper db;
    private final TransactionTemplate transactions;
    private final int maxItems;

    /** 应用不执行 DDL；缺少 V6 迁移时启动失败，不能降级绕过治理。 */
    public JdbcUserProfileStore(DataSource dataSource, int maxItems) {
        if (maxItems < 1 || maxItems > MAX_ITEMS) throw new IllegalArgumentException("profile max-items must be between 1 and 1000");
        this.maxItems = maxItems;
        this.db = PlusMapperFactory.create(dataSource, UserProfileStoreMapper.class, 10);

        transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        transactions.setTimeout(10);
        db.readContract1();
        db.readContract2();
        db.readContract3();
        db.readVersions("", 0);
    }

    /** 保留内部已确认写入口用于迁移/兼容；模型抽取必须使用 offer。 */
    @Override
    public void add(String tenant, String user, MemoryItem item) { insert(tenant, user, item, null); }

    /** 候选与代次检查在同一所有者锁事务内，旧执行器不能覆盖用户删除。 */
    @Override
    public boolean offer(String tenant, String user, MemoryItem item, long generation) {
        return insert(tenant, user, item, generation);
    }

    private boolean insert(String tenant, String user, MemoryItem item, Long expectedGeneration) {
        if (item == null || item.text() == null || item.text().isBlank()) return false;
        validateText(item.text(), item.type());
        if (item.id() == null || item.id().length() > 128 || (item.sourceChatId() != null && item.sourceChatId().length() > 256))
            throw new IllegalArgumentException("invalid memory provenance");
        String owner = ownerKey(tenant, user);
        return Boolean.TRUE.equals(transactions.execute(status -> {
            Owner state = lockOwner(owner, tenant, user);
            if (!state.enabled() || (expectedGeneration != null && expectedGeneration != state.generation())) return false;
            List<Entry> existing = read(owner, true);
            // “喜欢”和“不喜欢”可能互为子串，候选仅去掉归一化后相同的内容。
            String normalized = ProfileMemoryText.normalize(item.text());
            if (normalized.isBlank() || existing.stream().anyMatch(row -> expectedGeneration == null
                    ? ProfileMemoryText.overlaps(row.text(), item.text())
                    : normalized.equals(ProfileMemoryText.normalize(row.text())))) return false;
            if (existing.size() >= maxItems) {
                // 模型候选不能淘汰用户已确认的事实，固定条目也不参与容量回收。
                var victim = existing.stream().filter(row -> !row.pinned())
                        .filter(row -> expectedGeneration == null || "PENDING".equals(row.state())).findFirst();
                if (victim.isEmpty()) return false;
                delete(owner, victim.get(), "EVICT");
            }
            persist(owner, item, expectedGeneration != null, null);
            return true;
        }));
    }

    /** 已有候选和已确认事实均不因一条长消息被挤出。重复请求返回当前待审状态。 */
    @Override
    public boolean offerBatch(String tenant, String user, MemoryProposalBatch batch) {
        if (!batch.valid()) throw new IllegalArgumentException("invalid memory batch");
        String owner = ownerKey(tenant, user);
        String prefix = batch.prefix(owner);
        return Boolean.TRUE.equals(transactions.execute(status -> {
            Owner state = lockOwner(owner, tenant, user);
            if (!state.enabled() || !state.autoExtract() || state.generation() != batch.generation()) return false;
            var rows = read(owner, true);
            var prior = rows.stream().filter(row -> row.id().startsWith(prefix)).toList();
            if (!prior.isEmpty()) return prior.stream().anyMatch(row -> "PENDING".equals(row.state()));
            var seen = new java.util.HashSet<String>();
            rows.forEach(row -> seen.add(ProfileMemoryText.normalize(row.text())));
            int added = 0;
            long now = System.currentTimeMillis();
            for (var fact : batch.facts()) {
                if (rows.size() + added >= maxItems) break;
                if (!seen.add(ProfileMemoryText.normalize(fact.text()))) continue;
                persist(owner, new MemoryItem(prefix + added, fact.text().strip(), fact.type(),
                        now, batch.chatId()), true, fact.confidence());
                added++;
            }
            return added > 0;
        }));
    }

    private void persist(String owner, MemoryItem item, boolean pending, Integer confidence) {
        if (db.writeInsert1(owner, item.id(), item.text(), item.type(), item.createdAtEpochMs(),
                item.sourceChatId(), pending ? "PENDING" : "ACTIVE", confidence) != 1) throw conflict();
        Long id = Rows.one(db.readInsert1(owner));
        audit(owner, Objects.requireNonNull(id), pending ? "PROPOSE" : "ADD", 0);
    }

    /** 只召回已确认且未过期的记忆；停用后立即返回空，不依赖缓存失效。 */
    @Override
    public List<MemoryItem> list(String tenant, String user) {
        Snapshot state = snapshot(tenant, user);
        return state.activeItems();
    }

    /** 将记忆标记为已删除并增加代次；保留墓碑和审计，旧抽取不能回填。 */
    @Override
    public int clear(String tenant, String user) {
        String owner = ownerKey(tenant, user);
        return Objects.requireNonNull(transactions.execute(status -> {
            Owner state = lockOwner(owner, tenant, user);
            db.eraseVersions(owner, null);
            int count = db.writeClear1(owner);
            bump(owner);
            audit(owner, 0, "CLEAR", state.generation() + 1);
            return count;
        }));
    }

    /** 代次在开始远程推理之前捕获；数据库不可用时不能用旧内存结果替代。 */
    @Override
    public long generation(String tenant, String user) {
        Snapshot state = snapshot(tenant, user);
        return state.enabled() && state.autoExtract() ? state.generation() : -1;
    }

    /** 同一短事务取开关和条目，避免开关与内容来自不同快照。 */
    @Override
    public Snapshot snapshot(String tenant, String user) {
        String owner = ownerKey(tenant, user);
        return Objects.requireNonNull(transactions.execute(status -> {
            Owner state = lockOwner(owner, tenant, user);
            return new Snapshot(state.enabled(), state.generation(), read(owner, true), state.autoExtract());
        }));
    }

    /** 状态迁移统一入口；版本不匹配必须失败，不能返回“已保存”。 */
    @Override
    public void decide(String tenant, String user, long recordId, Decision decision) {
        if (decision == null || decision.action() == null || decision.expectedVersion() == null || decision.expectedVersion() < 0)
            throw new IllegalArgumentException("action and non-negative expectedVersion required");
        String owner = ownerKey(tenant, user);
        transactions.executeWithoutResult(status -> {
            lockOwner(owner, tenant, user);
            List<Entry> rows = read(owner, true);
            Entry row = rows.stream().filter(e -> e.recordId() == recordId).findFirst()
                    .orElseThrow(() -> new MemoryGovernanceException("not_found", "memory not found"));
            if (row.version() != decision.expectedVersion()) throw conflict();
            Action action = decision.action();
            if ((action == Action.APPROVE || action == Action.REJECT) && !"PENDING".equals(row.state())) throw conflict();
            if ((action == Action.PIN || action == Action.UNPIN) && !"ACTIVE".equals(row.state())) throw conflict();
            // 替换必须是本人显式选择的两条记录。旧条目、审核与代次在同一事务内提交。
            if (action == Action.REPLACE || action == Action.MERGE) {
                if (!"PENDING".equals(row.state()) || decision.targetId() == null
                        || decision.targetVersion() == null) throw conflict();
                Entry previous = rows.stream().filter(e -> e.recordId() == decision.targetId()
                        && "ACTIVE".equals(e.state()) && e.version() == decision.targetVersion())
                        .findFirst().orElseThrow(JdbcUserProfileStore::conflict);
                if (!"USER".equals(previous.visibility())) throw conflict();
                if (action == Action.MERGE) {
                    validateText(decision.text(), decision.type());
                    if (rows.stream().anyMatch(other -> other != previous && other != row
                            && ProfileMemoryText.normalize(other.text()).equals(ProfileMemoryText.normalize(decision.text()))))
                        throw conflict();
                    // 合并保留原记录的固定和过期策略，用户编辑后的文本不沿用模型评分。
                    archive(owner, previous);
                    if (db.writeDecide1(decision.text(), decision.type(), previous.pinned(), previous.expiresAtEpochMs(),
                            true, owner, previous.recordId(), previous.version()) != 1) throw conflict();
                    delete(owner, row, "MERGED");
                    audit(owner, previous.recordId(), "MERGE", previous.version() + 1);
                    bump(owner);
                    return;
                }
                delete(owner, previous, "SUPERSEDED");
                bump(owner);
            }
            if (action == Action.FORGET || action == Action.REJECT) {
                delete(owner, row, action.name());
                bump(owner);
                return;
            }
            String text = action == Action.UPDATE ? decision.text() : row.text();
            String type = action == Action.UPDATE ? decision.type() : row.type();
            validateText(text, type);
            if (action == Action.UPDATE && rows.stream().anyMatch(other -> other.recordId() != recordId
                    && ProfileMemoryText.normalize(other.text()).equals(ProfileMemoryText.normalize(text)))) {
                throw conflict();
            }
            Long expires = action == Action.UPDATE ? decision.expiresAtEpochMs() : row.expiresAtEpochMs();
            if (expires != null && expires < 0) throw new IllegalArgumentException("expiry must be a non-negative UTC epoch value");
            boolean pinned = action == Action.PIN || (action != Action.UNPIN && row.pinned());
            if (action == Action.UPDATE) {
                archive(owner, row);
                bump(owner);
            }
            int changed = db.writeDecide1(text, type, pinned, expires, action == Action.UPDATE, owner, recordId, row.version());
            if (changed != 1) throw conflict();
            audit(owner, recordId, action.name(), row.version() + 1);
        });
    }

    /** 用户偏好变更也使在途任务失效，避免重新启用后旧任务回填。 */
    @Override
    public void settings(String tenant, String user, long expectedGeneration, boolean enabled) {
        String owner = ownerKey(tenant, user);
        transactions.executeWithoutResult(status -> {
            Owner state = lockOwner(owner, tenant, user);
            if (state.generation() != expectedGeneration) throw conflict();
            db.writeSettings1(enabled, owner);
            audit(owner, 0, enabled ? "ENABLE" : "DISABLE", state.generation() + 1);
        });
    }

    /** 所有分页读都限定所有者；只返回不含正文的有界审计。 */
    @Override
    public List<Audit> audit(String tenant, String user, long beforeId, int limit) {
        if (limit < 1 || limit > 100 || beforeId < 1) throw new IllegalArgumentException("invalid audit page");
        return Rows.map(db.readAudit1(ownerKey(tenant, user), beforeId, limit), (rs, row) -> new Audit(Rows.longValue(rs.auditId), Rows.longValue(rs.recordId), rs.actionCode, Rows.longValue(rs.revision), Rows.longValue(rs.occurredAt)));
    }

    private void archive(String owner, Entry row) {
        if (db.archive(owner, row.recordId(), System.currentTimeMillis()) != 1) throw conflict();
    }

    /** 范围变更和旧索引失效一起提交。 */
    @Override
    public void access(String tenant, String user, long id, Access command) {
        if (!command.valid()) throw new IllegalArgumentException("invalid memory audience");
        String owner = ownerKey(tenant, user);
        transactions.executeWithoutResult(status -> {
            lockOwner(owner, tenant, user);
            if (read(owner, true).stream().noneMatch(e -> e.recordId() == id && "ACTIVE".equals(e.state())))
                throw conflict();
            if (db.setAccess(owner, id, command.expectedVersion(), command.visibility(), command.audience()) != 1)
                throw conflict();
            bump(owner);
            audit(owner, id, "ACCESS_" + command.visibility(), command.expectedVersion() + 1);
        });
    }

    /** 关闭提取后旧任务无权提交。 */
    @Override
    public void extraction(String tenant, String user, long generation, boolean enabled) {
        String owner = ownerKey(tenant, user);
        transactions.executeWithoutResult(status -> {
            if (lockOwner(owner, tenant, user).generation() != generation) throw conflict();
            if (db.extraction(owner, enabled) != 1) throw conflict();
            audit(owner, 0, enabled ? "EXTRACT_ON" : "EXTRACT_OFF", generation + 1);
        });
    }

    /** 版本列表遵循与主记录相同的所有者限制。 */
    @Override
    public List<Version> versions(String tenant, String user, long id) {
        return Rows.map(db.readVersions(ownerKey(tenant, user), id),
                (r, i) -> new Version(r.revision, r.memoryText, r.memoryType, r.occurredAt));
    }

    /** 先全量验证，再计数。热度变化不重建向量或使正在编辑的版本失效。 */
    @Override
    public boolean used(String tenant, String user, long generation, List<Long> ids, List<Long> revisions) {
        if (ids == null || revisions == null || ids.size() != revisions.size() || ids.size() > 50
                || ids.stream().distinct().count() != ids.size()) return false;
        String owner = ownerKey(tenant, user);
        return Boolean.TRUE.equals(transactions.execute(status -> {
            var state = lockOwner(owner, tenant, user);
            if (state.generation() != generation || !state.enabled()) return false;
            var visible = new Snapshot(true, generation, read(owner, true), false).ranked();
            for (int i = 0; i < ids.size(); i++) {
                Long id = ids.get(i), version = revisions.get(i);
                if (id == null || version == null || visible.stream().noneMatch(e ->
                        e.recordId() == id && e.version() == version)) return false;
            }
            long now = System.currentTimeMillis();
            for (long id : ids) if (db.used(owner, id, now) != 1) throw conflict();
            return true;
        }));
    }

    private Owner lockOwner(String owner, String tenant, String user) {
        db.writeLockOwner1(owner, tenant, user);
        return Rows.one(Rows.map(db.readLockOwner1(owner), (rs, row) -> new Owner(Rows.longValue(rs.generation), Boolean.TRUE.equals(rs.memoryEnabled), Boolean.TRUE.equals(rs.autoExtract))));
    }

    private List<Entry> read(String owner, boolean locked) {
        List<Entry> rows = Rows.map(db.entries(owner, MAX_ITEMS + 1, locked), ENTRY);
        if (rows.size() > MAX_ITEMS) throw new IllegalStateException("persisted profile exceeds supported capacity");
        return rows;
    }

    private void bump(String owner) {
        if (db.writeBump1(owner) != 1) throw conflict();
    }

    private void delete(String owner, Entry row, String action) {
        db.eraseVersions(owner, row.recordId());
        if (db.writeDelete1(owner, row.recordId(), row.version()) != 1) throw conflict();
        audit(owner, row.recordId(), action, row.version() + 1);
    }

    private void audit(String owner, long recordId, String action, long version) {
        if (!"PROPOSE".equals(action) && db.dirtyIndex(owner) != 1) throw conflict();
        db.writeAudit1(owner, recordId, action, version, System.currentTimeMillis());
    }

    record IndexJob(String owner, String tenant, String user, long revision, int failures, List<Entry> rows) {}

    /** 与用户写入保持所有者、记忆的加锁顺序，返回时已释放数据库锁。 */
    IndexJob claimIndex(long now) {
        return transactions.execute(status -> {
            var task = db.dueIndex(now);
            if (task == null) return null;
            if (!task.ownerKey.equals(ownerKey(task.tenantId, task.userId))) throw new IllegalStateException();
            if (db.leaseIndex(task.ownerKey, now + 30000) != 1) throw conflict();
            var snapshot = new Snapshot(Boolean.TRUE.equals(task.memoryEnabled), 0, read(task.ownerKey, true), false);
            return new IndexJob(task.ownerKey, task.tenantId, task.userId, task.indexRev + 1,
                    task.indexFailures, snapshot.ranked());
        });
    }

    /** 已有更新或租约已被重新领取时，旧回执不能覆盖新任务。 */
    boolean finishIndex(IndexJob job, long due, int failures) {
        return db.finishIndex(job.owner(), job.revision(), due, failures) == 1;
    }

    private static void validateText(String text, String type) {
        if (text == null || text.isBlank() || text.length() > 2000 || (type != null && type.length() > 128))
            throw new IllegalArgumentException("memory text must contain 1..2000 characters and type at most 128");
    }

    private static MemoryGovernanceException conflict() {
        return new MemoryGovernanceException("conflict", "memory state or version changed; reload before retrying");
    }

    private static String ownerKey(String tenant, String user) {
        if (tenant == null || tenant.isBlank() || tenant.length() > 128 || user == null || user.isBlank() || user.length() > 256)
            throw new IllegalArgumentException("profile tenant/user identity is invalid");
        try {
            byte[] identity = (tenant.length() + ":" + tenant + user).getBytes(StandardCharsets.UTF_8);
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity));
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 required", impossible); }
    }

    private record Owner(long generation, boolean enabled, boolean autoExtract) {}
}
