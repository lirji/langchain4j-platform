package com.lrj.platform.knowledge.authz;

import com.lrj.platform.knowledge.KnowledgeIdentity;

/**
 * SpiceDB 资源 id 编码（{@code <tenantId>_<id>} 约定）的唯一入口，避免多处手写拼接产生漂移。
 * 由服务端构造，不接受客户端传入完整 tenant-prefixed id。
 */
public final class KnowledgeResourceIds {

    private KnowledgeResourceIds() {}

    /** document 资源 id：{@code <tenantId>_<docId>}。 */
    public static String document(String tenantId, String docId) {
        return join(tenantId, docId);
    }

    /** space 资源 id：{@code <tenantId>_<spaceId>}。 */
    public static String space(String tenantId, String spaceId) {
        return join(tenantId, spaceId);
    }

    /** department 资源 id：{@code <tenantId>_<deptId>}，保留本地部门编号的原值。 */
    public static String department(String tenantId, String deptId) {
        return join(tenantId, KnowledgeIdentity.requireExact(deptId));
    }

    /** organization 资源 id：{@code <tenantId>}。 */
    public static String organization(String tenantId) {
        return tenantId;
    }

    /**
     * v1 以第一个下划线分隔租户和资源。与 Casdoor 组织前缀约定一致，禁止在租户中使用分隔符。
     * 局部文档编号可含下划线。拒绝不确定的历史归属，不尝试改名、截断、大小写归一或双查。
     */
    public static void requireTenant(String tenantId) {
        if (!KnowledgeIdentity.isExact(tenantId) || tenantId.indexOf('_') >= 0) {
            throw new IllegalArgumentException("KNOWLEDGE_AUTHZ_TENANT_INVALID");
        }
    }

    private static String join(String tenantId, String id) {
        requireTenant(tenantId);
        if (id == null || id.isBlank()) throw new IllegalArgumentException("KNOWLEDGE_AUTHZ_RESOURCE_INVALID");
        return tenantId + "_" + id;
    }
}
