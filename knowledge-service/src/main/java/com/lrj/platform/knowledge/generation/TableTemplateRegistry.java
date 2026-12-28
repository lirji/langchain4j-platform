package com.lrj.platform.knowledge.generation;

import com.lrj.platform.knowledge.lifecycle.TablePolicy;
import tools.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.*;

/** 分区目录中的不可变模板版本。只允许受信编排层构造，审批身份取自授权端口。 */
final class TableTemplateRegistry {
    enum Action { SUBMIT, READ, REVIEW, REVOKE, PREPARE }
    enum Decision { APPROVE, REJECT }

    /** 每次调用按当前身份复核权限，返回唯一主体标识，拒绝时抛异常。 */
    interface Access {
        String require(String partition, String source, Action action);
    }

    record Definition(List<TablePolicy.Binding> sheets, List<TablePolicy.PdfSeries> pdf) {
        Definition {
            sheets = List.copyOf(sheets);
            pdf = List.copyOf(pdf);
            if (!sheets.isEmpty() && !pdf.isEmpty() || sheets.size() + pdf.size() > 500)
                throw new IllegalArgumentException("TABLE_POLICY_INVALID");
        }
        TablePolicy compile(String partition, String source) {
            return new TablePolicy(partition, source, sheets, pdf);
        }
    }

    record Submission(String partition, String source, int revision, Definition definition,
                      String digest, String author, long submittedAt) {}
    record Review(String digest, Decision decision, String reviewer, long decidedAt) {}
    record Revocation(String digest, String actor, long revokedAt) {}
    record History(Submission submission, Review review, Revocation revocation) {}
    record Approved(TablePolicy policy, int revision, Map<String,String> conditions) {}

    private static final ObjectMapper JSON = new ObjectMapper();
    private final CatalogStore store;
    private final String partition;
    private final Access access;
    private final Clock clock;

    TableTemplateRegistry(CatalogStore store, String partition, Access access, Clock clock) {
        this.store = store;
        this.partition = partition;
        this.access = access;
        this.clock = clock;
    }

    String actor(String source, Action action) {
        if (!source.matches("[A-Za-z0-9_.-]{1,96}")) throw new IllegalArgumentException("TABLE_SOURCE_INVALID");
        String actor = access.require(partition, source, action);
        if (actor == null || actor.isBlank() || actor.length() > 256 || !actor.equals(actor.strip()))
            throw new SecurityException("TABLE_ACCESS_DENIED");
        return actor;
    }

    /** 同一导入类型的提交序号连续递增，拒绝并发覆盖与跳号。 */
    Submission submit(String source, int revision, Definition definition) {
        String author = actor(source, Action.SUBMIT);
        String key = key(source, revision);
        String head = "templates:head:" + source;
        String digest = definition.compile(partition, source).digest();
        var candidate = new Submission(partition, source, revision, definition, digest, author, clock.millis());
        String value = JSON.writeValueAsString(candidate);
        if (value.length() > 60000) throw new IllegalArgumentException("TABLE_POLICY_INVALID");
        if (store.read(key) == null) {
            commit(Map.of(key, "", head, revision == 1 ? "" : Integer.toString(revision-1)),
                    Map.of(key, value, head, Integer.toString(revision)), key, author, digest);
        }
        var stored = submission(source, revision);
        check(stored.author.equals(author) && stored.definition.equals(definition));
        return stored;
    }

    /** 审批精确指向审核人看到的摘要。终态记录不能覆盖。 */
    Review review(String source, int revision, String digest, Decision decision) {
        String reviewer = actor(source, Action.REVIEW);
        var submission = submission(source, revision);
        check(submission.digest.equals(digest));
        if (submission.author.equals(reviewer)) throw new SecurityException("TABLE_SELF_REVIEW");
        String key = key(source, revision);
        String review = key + ":review";
        if (store.read(review) == null) {
            var result = new Review(digest, Objects.requireNonNull(decision), reviewer, clock.millis());
            var expected = new HashMap<>(Map.of(key, JSON.writeValueAsString(submission), review, ""));
            var updates = new HashMap<>(Map.of(review, JSON.writeValueAsString(result)));
            // 每一代按照规格摘要反查审批版本，不读取可变的最新模板。
            if (decision == Decision.APPROVE) {
                expected.put(index(digest), "");
                updates.put(index(digest), Integer.toString(revision));
            }
            commit(expected, updates, review, reviewer, digest);
        }
        var stored = read(review, Review.class);
        check(stored.digest.equals(digest) && stored.decision == decision && stored.reviewer.equals(reviewer));
        return stored;
    }

    /** 撤销单独留痕并永久封闭当前摘要，恢复需要新的模板修订。 */
    Revocation revoke(String source, int revision, String digest) {
        String actor = actor(source, Action.REVOKE);
        String key = key(source, revision) + ":revoked";
        if (store.read(key) == null) {
            var approved = approved(source, digest);
            check(approved.revision == revision);
            commit(approved.conditions, Map.of(key, JSON.writeValueAsString(
                    new Revocation(digest, actor, clock.millis()))), key, actor, digest);
        }
        var saved = read(key, Revocation.class);
        check(saved.digest.equals(digest) && saved.actor.equals(actor));
        return saved;
    }

    History history(String source, int revision) {
        actor(source, Action.READ);
        String key = key(source, revision);
        return new History(submission(source, revision), read(key + ":review", Review.class),
                read(key + ":revoked", Revocation.class));
    }

    /** 同时返回提交条件，避免查询审批和任务绑定之间发生撤销。 */
    Approved resolve(String source, String digest) {
        actor(source, Action.PREPARE);
        return approved(source, digest);
    }

    private Approved approved(String source, String digest) {
        GenerationSpec.checkDigest(digest);
        String version = store.read(index(digest));
        check(version != null);
        int revision = Integer.parseInt(version);
        var saved = submission(source, revision);
        String key = key(source, revision);
        var review = read(key + ":review", Review.class);
        check(saved.digest.equals(digest) && review != null && review.decision == Decision.APPROVE
                && digest.equals(review.digest) && !saved.author.equals(review.reviewer)
                && store.read(key + ":revoked") == null);
        return new Approved(saved.definition.compile(partition, source), revision,
                Map.of(index(digest), version, key, JSON.writeValueAsString(saved),
                        key + ":review", JSON.writeValueAsString(review), key + ":revoked", ""));
    }

    private Submission submission(String source, int revision) {
        var saved = read(key(source, revision), Submission.class);
        check(saved != null && partition.equals(saved.partition) && source.equals(saved.source)
                && saved.revision == revision && saved.digest.equals(saved.definition.compile(partition, source).digest()));
        return saved;
    }

    private void commit(Map<String,String> expected, Map<String,String> updates, String key, String actor, String digest) {
        var conditions = new HashMap<>(expected);
        conditions.put("route", Objects.toString(store.read("route"), ""));
        String operation = GenerationSpec.hash(List.of(partition, key, actor, digest));
        store.commit(new CatalogStore.Change(operation, digest, conditions, updates, digest));
    }

    private static String key(String source, int revision) {
        if (revision < 1) throw new IllegalArgumentException("TABLE_REVISION_INVALID");
        return "templates:version:" + source + ":" + revision;
    }

    private static String index(String digest) { return "templates:approved:" + digest; }

    private <T> T read(String key, Class<T> type) {
        String value = store.read(key);
        return value == null ? null : JSON.readValue(value, type);
    }

    static void check(boolean allowed) {
        if (!allowed) throw new IllegalStateException("TABLE_TEMPLATE_CONFLICT");
    }
}
