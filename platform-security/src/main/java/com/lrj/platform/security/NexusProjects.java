package com.lrj.platform.security;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/** 按应用挂载的项目路由，禁止按用户名、前缀或外部请求头选择密钥。 */
public final class NexusProjects {
    private record Target(String tenant, String alias) {}
    private final Map<Target, String[]> routes = new HashMap<>();

    /** 在装配阶段校验整份映射，轮换后重新装载实例。 */
    public NexusProjects(String file) {
        try {
            for (String line : Files.readAllLines(Path.of(file))) {
                if (line.isBlank()) continue;
                String[] row = line.split("\\t", -1);
                String alias = row.length == 4 ? row[3] : "*";
                if ((row.length != 3 && row.length != 4) || !alias.matches("[a-z][a-z0-9-]{0,63}|\\*") || row[0].isBlank() || !row[0].equals(row[0].strip())
                        || row[0].equals("anonymous") || !row[1].matches("[1-9][0-9]{0,8}")
                        || !row[2].matches("[!-~]{1,512}") || routes.putIfAbsent(new Target(row[0], alias), row) != null) {
                    throw new IllegalArgumentException("Nexus 项目映射格式错误或租户重复");
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("无法读取 Nexus 项目映射");
        }
        if (routes.isEmpty()) throw new IllegalArgumentException("Nexus 项目映射为空");
    }

    /** 专用能力使用独立地址，禁止把项目令牌发往原供应商默认地址。 */
    public static String endpoint(String url) {
        var target = java.net.URI.create(url);
        if (target.getHost() == null || target.getUserInfo() != null || target.getQuery() != null
                || target.getFragment() != null || !java.util.Set.of("http", "https").contains(target.getScheme())
                || !target.getPath().matches("/v1/?")) {
            throw new IllegalArgumentException("Nexus 需要独立的 /v1 推理地址");
        }
        return url;
    }

    /** 发布校验和推理共用同一映射，检查时不生成请求标识或读取授权头。 */
    public int project(String tenant, String model) {
        return Integer.parseInt(resolve(tenant, model)[1]);
    }

    private String[] resolve(String tenant, String model) {
        String[] row = routes.getOrDefault(new Target(tenant, model), routes.get(new Target(tenant, "*")));
        if (row == null) throw new IllegalStateException("当前租户未绑定 Nexus 项目");
        return row;
    }

    /** 每次独立推理生成幂等键，业务追踪中只记录对账信息。 */
    public Map<String, String> headers(String tenant, String model) {
        String[] row = resolve(tenant, model);
        var headers = new HashMap<String, String>();
        headers.put("Authorization", "Bearer " + row[2]);
        headers.put("X-Expected-Project", row[1]);
        headers.put("Idempotency-Key", UUID.randomUUID().toString());
        headers.put("X-Nexus-Cache", "off");
        org.slf4j.LoggerFactory.getLogger(NexusProjects.class).info(
                "Nexus project={} requestKey={}", row[1], headers.get("Idempotency-Key"));
        return headers;
    }
}
