package com.lrj.platform.conversation.memory.profile.mapper;

/** 数据库读取投影，与领域/API对象分离；包装类型保留SQL NULL。 */
public class UserProfileStoreRow {
    /** 后台同步所需的所有者、任务版本与重试计数。 */
    public String ownerKey;
    public String tenantId;
    public String userId;
    public Long indexRev;
    public Integer indexFailures;
    /** AUDIT_ID 的数据库值。 */
    public Long auditId;
    /** RECORD_ID 的数据库值。 */
    public Long recordId;
    /** ACTION_CODE 的数据库值。 */
    public String actionCode;
    /** REVISION 的数据库值。 */
    public Long revision;
    /** OCCURRED_AT 的数据库值。 */
    public Long occurredAt;
    /** GENERATION 的数据库值。 */
    public Long generation;
    /** MEMORY_ENABLED 的数据库值。 */
    public Boolean memoryEnabled;
    /** MEMORY_ID 的数据库值。 */
    public String memoryId;
    /** MEMORY_TEXT 的数据库值。 */
    public String memoryText;
    /** MEMORY_TYPE 的数据库值。 */
    public String memoryType;
    /** CREATED_AT 的数据库值。 */
    public Long createdAt;
    /** SOURCE_CHAT_ID 的数据库值。 */
    public String sourceChatId;
    /** MEMORY_STATE 的数据库值。 */
    public String memoryState;
    /** PINNED 的数据库值。 */
    public Boolean pinned;
    /** EXPIRES_AT 的数据库值。 */
    public Long expiresAt;
    /** 模型自评百分数，用户修改后不继续显示旧值。 */
    public Integer confidence;
    /** 生命周期与只读授权投影。 */
    public Boolean autoExtract;
    public String visibility;
    public String audience;
    public Long useCount;
    public Long lastUsed;
}
