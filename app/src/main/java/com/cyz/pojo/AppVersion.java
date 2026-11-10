package com.cyz.pojo;

import lombok.Data;

/**
 * 安卓 APK 版本记录（app_version 表）。
 * force 用 force_flag 列名（force 为 MySQL 关键字），属性名保持 force。
 */
@Data
public class AppVersion {
    private Long id;
    private Integer versionCode;
    private String versionName;
    private Integer force;
    private String apkPath;
    private Long fileSize;
    private String md5;
    private String remark;
    private String createTime;
    private String createUser;
}
