package com.lrj.platform.knowledge;

/** 认证主体来自可信上下文，不能按展示文本的规则修剪、改名或替换成另一个主体。 */
public final class KnowledgeIdentity {
    private KnowledgeIdentity() {}

    /** Java strip 不覆盖不换行空格。首尾同时检查 Unicode 分隔符，任意位置拒绝 C0、C1 及 DEL。 */
    public static boolean isExact(String value) {
        if (value == null || value.isEmpty()
                || boundarySpace(value.charAt(0)) || boundarySpace(value.charAt(value.length() - 1))) {
            return false;
        }
        // 有效代理对合成一个码点。孤立代理码元写入 UTF-8 会被替换为问号，不能让两个主体共用字节。
        return value.codePoints().noneMatch(cp -> Character.isISOControl(cp)
                || (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE));
    }

    private static boolean boundarySpace(char ch) {
        return Character.isWhitespace(ch) || Character.isSpaceChar(ch);
    }

    /** 返回原标识。异常不包含主体值，调用方在访问依赖前完成校验。 */
    public static String requireExact(String value) {
        if (!isExact(value)) throw new IllegalArgumentException("KNOWLEDGE_IDENTITY_INVALID");
        return value;
    }

    /** 旧令牌允许缺少部门。显式提供的部门不得因规范化而指向其他授权关系。 */
    public static String optionalDepartment(String value) {
        return value == null || value.isEmpty() ? null : requireExact(value);
    }
}
