-- V33: 安卓 APK 版本管理
-- app_version 表 + PC「版本控制」菜单注册（adminOnly）
-- 存量库执行本文件即可；全新库由 DataInitializer 播种菜单（表仍需本文件）。

CREATE TABLE IF NOT EXISTS `app_version` (
  `id`           BIGINT       NOT NULL AUTO_INCREMENT,
  `version_code` INT          NOT NULL COMMENT 'APK 内 versionCode',
  `version_name` VARCHAR(32)  NOT NULL COMMENT 'APK 内 versionName',
  `force_flag`   TINYINT      NOT NULL DEFAULT 0 COMMENT '1=强制升级（force 是 MySQL 关键字，列名加 _flag）',
  `apk_path`     VARCHAR(255) NOT NULL COMMENT '落盘路径 {wxyd.apk.dir}/{versionName}/wxyd-{versionName}.apk',
  `file_size`    BIGINT       NOT NULL DEFAULT 0,
  `md5`          CHAR(32)     NOT NULL DEFAULT '' COMMENT 'APK 文件 MD5，下载端校验',
  `remark`       VARCHAR(255) NOT NULL DEFAULT '' COMMENT '升级说明',
  `create_time`  DATETIME     NOT NULL DEFAULT CURRENT_TIMESTAMP,
  `create_user`  VARCHAR(64)  NOT NULL DEFAULT '',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_code` (`version_code`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='安卓 APK 版本表';

-- 菜单注册（desktop，adminOnly=1；仅管理员一级，超管校验在接口层做）
INSERT INTO `menu_item` (`menu_key`,`platform`,`name`,`icon`,`hash_url`,`sort_no`,`admin_only`,`fixed`)
VALUES ('appVersion','desktop','版本控制','📦','#/appVersion',141,1,0)
ON DUPLICATE KEY UPDATE `deleted`=0;
