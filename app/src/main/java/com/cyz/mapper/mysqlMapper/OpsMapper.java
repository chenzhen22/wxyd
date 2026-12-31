package com.cyz.mapper.mysqlMapper;

import org.apache.ibatis.annotations.Param;

import java.util.List;
import java.util.Map;

/**
 * 运维管理台 mapper（ops_audit 审计表读写、建表自检、数据库探活）。
 */
public interface OpsMapper {

    /** 写一条操作审计 */
    int insertAudit(@Param("userId") long userId, @Param("username") String username,
                    @Param("action") String action, @Param("params") String params,
                    @Param("result") String result, @Param("costMs") int costMs);

    /** 审计列表（按 id 倒序，最多 limit 条） */
    List<Map<String, Object>> listAudit(@Param("limit") int limit);

    /** 数据库探活（select 1） */
    Integer ping();

    /** ops_audit 表是否已存在（0/1） */
    int countAuditTable();

    /** 幂等创建 ops_audit 表 */
    int createAuditTable();
}
