package com.cyz.ops;

import com.cyz.mapper.mysqlMapper.OpsMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.annotation.Resource;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 运维管理台操作审计（ops_audit 表，SQL 见 mapper/OpsMapper.xml）。
 * <p>
 * 所有写操作（重启/清日志/备份/恢复）无论成功失败都记录一条；
 * 审计写入失败只告警，不影响主流程。params 落库前做脱敏与长度截断。
 */
@Service
@Slf4j
public class OpsAuditService {

    /** 敏感参数脱敏：password/pwd/secret/token 的值替换为 *** */
    private static final Pattern SENSITIVE = Pattern.compile("(?i)(password|pwd|secret|token)=[^,&\\s]*");

    /** 审计列表单次最大返回条数 */
    @Value("${wxyd.ops.audit-limit-max:500}")
    private int auditLimitMax;

    @Resource
    private OpsMapper opsMapper;

    /** 写一条审计（失败只告警不抛出） */
    public void record(Long userId, String username, String action, String params, String result, int costMs) {
        try {
            opsMapper.insertAudit(
                    userId == null ? 0L : userId,
                    cut(username, 64),
                    cut(action, 64),
                    cut(sanitize(params), 2000),
                    cut(result, 16),
                    costMs);
        } catch (Exception e) {
            log.warn("[OPS] 写审计失败 action={}：{}", action, e.getMessage());
        }
    }

    /** 审计列表（按 id 倒序；limit 上限取配置 wxyd.ops.audit-limit-max） */
    public List<Map<String, Object>> list(int limit) {
        int n = Math.max(1, Math.min(limit, auditLimitMax));
        return opsMapper.listAudit(n);
    }

    /** 参数脱敏：掩码敏感键值对 */
    private static String sanitize(String params) {
        if (params == null) return "";
        return SENSITIVE.matcher(params).replaceAll("$1=***");
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max) : s;
    }
}
