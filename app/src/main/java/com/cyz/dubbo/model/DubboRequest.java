package com.cyz.dubbo.model;

import lombok.Data;

/**
 * Dubbo 调用测试工具的已保存请求（按用户存储，支持目录分组）。
 * <p>目录 folder 为用户自起的分组名，空串表示根目录（不分组）。</p>
 */
@Data
public class DubboRequest {

    private Long id;
    private Long userId;
    /** 请求名称（同一用户同一目录内唯一） */
    private String name;
    /** 目录名，空串=根目录 */
    private String folder;
    private String registryAddress;
    private String serviceName;
    private String version;
    private Integer timeout;
    private String interfaceName;
    private String methodName;
    /** 请求参数 JSON 原文 */
    private String paramJson;
    private String createTime;
    private String updateTime;
}
