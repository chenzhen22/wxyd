package com.cyz.mapper.mysqlMapper;

import com.cyz.dubbo.model.DubboRequest;
import org.apache.ibatis.annotations.Param;

import java.util.List;

/**
 * Dubbo 调用测试工具已保存请求 mapper（dubbo_request 表，按用户隔离）。
 */
public interface DubboRequestMapper {

    List<DubboRequest> listByUser(@Param("userId") Long userId);

    DubboRequest getById(@Param("id") Long id);

    /** 同一用户同一目录内判重 */
    DubboRequest getByUserFolderName(@Param("userId") Long userId,
                                     @Param("folder") String folder,
                                     @Param("name") String name);

    int insert(DubboRequest req);

    int update(DubboRequest req);

    /** 双重限定：id 归属校验在 SQL 层兜底 */
    int delete(@Param("id") Long id, @Param("userId") Long userId);

    /** 目录改名：该用户该目录下所有请求迁移 */
    int renameFolder(@Param("userId") Long userId,
                     @Param("oldFolder") String oldFolder,
                     @Param("newFolder") String newFolder);

    /** 目录删除：该目录下请求回落到根目录（不删数据） */
    int moveFolderToRoot(@Param("userId") Long userId, @Param("folder") String folder);
}
