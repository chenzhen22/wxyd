package com.cyz.config;

import com.cyz.mapper.mysqlMapper.MysqlMapper;
import com.cyz.mapper.mysqlMapper.NoteIndexMapper;
import com.cyz.mapper.mysqlMapper.OpsMapper;
import com.cyz.note.service.NoteDataService;
import com.cyz.pojo.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

@Component
@Slf4j
public class DataInitializer implements ApplicationRunner {

    @Autowired
    private MysqlMapper mysqlMapper;

    @Autowired
    private NoteIndexMapper noteIndexMapper;

    @Autowired
    private NoteDataService noteDataService;

    @Autowired
    private Sm4KeyHolder sm4KeyHolder;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private OpsMapper opsMapper;

    @Value("${wxyd.admin.username:admin}")
    private String adminUsername;

    @Value("${wxyd.admin.password:}")
    private String adminPassword;

    @Override
    public void run(ApplicationArguments args) {
        ensureGithubLoginColumn();
        ensurePasswordNullable();
        ensureEmailColumn();
        ensureGiteeLoginColumn();
        ensureNoteIndexTable();
        ensureNoteIndexPopulated();
        ensureRadarPatrolTables();
        ensureLoginLogTable();
        ensureDayInfoTables();
        ensureWbGatewayTables();
        ensureBatchTaskTable();
        ensureDubboRequestTable();
        ensureOpsAuditTable();
        ensureMenuItems();
        int count = mysqlMapper.countUsers();
        if (count > 0) {
            log.info("[INIT] users 表已有 {} 个用户，跳过超管播种", count);
            return;
        }
        if (adminPassword == null || adminPassword.isEmpty()) {
            log.warn("[INIT] wxyd.admin.password 未配置，跳过超管播种（请在 env.properties 设置后重启）");
            return;
        }
        User u = new User();
        u.setUsername(adminUsername);
        u.setPassword(sm4KeyHolder.encrypt(adminPassword));
        u.setDisplayName("超级管理员");
        u.setRole(0);
        u.setStatus(0);
        mysqlMapper.insertUser(u);
        log.info("[INIT] 已初始化超级管理员: {}，请及时修改密码", adminUsername);
    }

    /**
     * 幂等确保 users 表存在 github_login 列（对应 sql/V7__github_login.sql）。
     * 部署环境未安装 mysql 客户端，故在启动时自检并自动补齐；已存在则跳过。
     * 若因权限等原因失败，仅记录提示，请手动执行 V7__github_login.sql。
     */
    private void ensureGithubLoginColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='users' AND COLUMN_NAME='github_login'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] users.github_login 列已存在，跳过 V7 迁移");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `users` " +
                    "ADD COLUMN `github_login` VARCHAR(64) NULL COMMENT 'GitHub 登录名，用于 OAuth 关联' AFTER `password`, " +
                    "ADD UNIQUE KEY `uk_github_login` (`github_login`)");
            log.info("[INIT] 已自动执行 V7 迁移：users 表增加 github_login 列");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V7 迁移失败（请手动执行 sql/V7__github_login.sql）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保 users.password 可空（对应 sql/V8__password_nullable.sql）：
     * GitHub 登录用户没有密码，password 为 NULL；密码登录路径已兼容 null（直接视为密码错误）。
     */
    private void ensurePasswordNullable() {
        try {
            String nullable = jdbcTemplate.queryForObject(
                    "SELECT IS_NULLABLE FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='users' AND COLUMN_NAME='password'",
                    String.class);
            if ("YES".equals(nullable)) {
                log.info("[INIT] users.password 已可空，跳过 V8 迁移");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `users` " +
                    "MODIFY `password` VARCHAR(256) NULL COMMENT 'SM4 密文 hex（GitHub 登录用户为 NULL）'");
            log.info("[INIT] 已自动执行 V8 迁移：users.password 改为可空");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V8 迁移失败（请手动执行 sql/V8__password_nullable.sql）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保 users 表存在 email 列（对应 sql/V9__email_register.sql）：
     * 邮箱验证码注册流程写入；唯一索引防重复注册。
     */
    private void ensureEmailColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='users' AND COLUMN_NAME='email'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] users.email 列已存在，跳过 V9 迁移");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `users` " +
                    "ADD COLUMN `email` VARCHAR(128) NULL COMMENT '注册邮箱，邮箱注册流程写入' AFTER `github_login`, " +
                    "ADD UNIQUE KEY `uk_email` (`email`)");
            log.info("[INIT] 已自动执行 V9 迁移：users 表增加 email 列");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V9 迁移失败（请手动执行 sql/V9__email_register.sql）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保 users 表存在 gitee_login 列（对应 sql/V10__gitee_login.sql）：
     * Gitee OAuth 登录写入；唯一索引防重复关联。
     */
    private void ensureGiteeLoginColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='users' AND COLUMN_NAME='gitee_login'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] users.gitee_login 列已存在，跳过 V10 迁移");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `users` " +
                    "ADD COLUMN `gitee_login` VARCHAR(64) NULL COMMENT 'Gitee 登录名，用于 OAuth 关联' AFTER `email`, " +
                    "ADD UNIQUE KEY `uk_gitee_login` (`gitee_login`)");
            log.info("[INIT] 已自动执行 V10 迁移：users 表增加 gitee_login 列");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V10 迁移失败（请手动执行 sql/V10__gitee_login.sql）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保笔记检索索引表存在（对应 sql/V11__note_index.sql）：
     * 个人知识库 v2 的全文检索索引，md 文件仍为真相源，本表仅承载检索。
     * content 列只入库「属主自己笔记」的正文（产品决策 Q1）；他人 public 笔记仅存元数据，
     * content_indexed=0 表示正文未入库，查询层据此只做标题匹配。
     * 部署环境无 mysql 客户端，故启动时自检建表；已存在则跳过。
     * 失败仅记录提示，不阻断启动（检索可降级为目录扫描兜底）。
     */
    private void ensureNoteIndexTable() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='note_index'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] note_index 表已存在，跳过 V11 迁移");
                return;
            }
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `note_index` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`owner_id` BIGINT NOT NULL COMMENT '笔记属主用户 id'," +
                    "`note_name` VARCHAR(64) NOT NULL COMMENT '净化后的标题，与文件名一致'," +
                    "`title` VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'frontmatter.name 原始标题'," +
                    "`category` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '分类，受控词表或用户自建'," +
                    "`tags` VARCHAR(500) NOT NULL DEFAULT '' COMMENT '标签，逗号分隔'," +
                    "`source_key` VARCHAR(128) NOT NULL DEFAULT '' COMMENT '来源条目 key，空=非摘录'," +
                    "`is_public` TINYINT NOT NULL DEFAULT 1 COMMENT '1=公开 0=私有'," +
                    "`content_indexed` TINYINT NOT NULL DEFAULT 0 COMMENT '1=content 已入库 0=仅元数据（他人public不入库）'," +
                    "`content` MEDIUMTEXT COMMENT '正文全文，仅 content_indexed=1 时有值'," +
                    "`preview` VARCHAR(512) NOT NULL DEFAULT '' COMMENT '列表预览，150 字'," +
                    "`owner_name` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '属主展示名，冗余避免列表 N+1'," +
                    "`update_time` DATETIME NOT NULL COMMENT '文件最后修改时间'," +
                    "PRIMARY KEY (`id`)," +
                    "UNIQUE KEY `uk_owner_note` (`owner_id`,`note_name`)," +
                    "KEY `idx_public_time` (`is_public`,`update_time`)," +
                    "KEY `idx_source` (`source_key`)," +
                    "KEY `idx_owner_time` (`owner_id`,`update_time`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='笔记检索索引，md 文件为真相源'");
            log.info("[INIT] 已自动执行 V11 迁移：创建 note_index 笔记检索索引表");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V11 迁移失败（请手动执行 sql/V11__note_index.sql）：{}", e.getMessage());
        }
    }

    /**
     * 索引为空但磁盘有笔记时自动重建（对应 V11 note_index 的升级体验修复）。
     * <p>
     * 背景：v2 笔记列表/检索改走 note_index 索引，升级部署后若不手动执行
     * POST /note/rebuildIndex，老用户的笔记列表会显示为空 —— 看起来像"笔记丢了"，
     * 实际 md 文件完好。故启动时自检：索引空但笔记目录存在文件 → 自动重建一次。
     * 索引非空则跳过（避免每次启动都全量扫描）。
     */
    private void ensureNoteIndexPopulated() {
        try {
            Integer cnt = noteIndexMapper.countAll();
            if (cnt != null && cnt > 0) {
                log.info("[INIT] note_index 已有 {} 行，跳过自动重建", cnt);
                return;
            }
            int total = noteDataService.rebuildIndex();
            if (total > 0) {
                log.info("[INIT] 索引为空，已自动重建：共 {} 篇笔记入索引", total);
            } else {
                log.info("[INIT] 索引为空且笔记目录无文件，跳过重建（全新安装）");
            }
        } catch (Exception e) {
            log.error("[INIT] 笔记索引自动重建失败（可手动执行 POST /note/rebuildIndex）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保羊毛雷达/巡检日报表存在（对应 sql/V12__radar_patrol.sql）；
     * patrol_asset 已废弃（零配置系统自检），启动时 DROP 清理。
     */
    private void ensureRadarPatrolTables() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `radar_subscribe` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`user_id` BIGINT NOT NULL COMMENT '订阅属主'," +
                    "`keyword` VARCHAR(64) NOT NULL COMMENT '命中关键词（标题或摘要 LIKE）'," +
                    "`channel` VARCHAR(10) NOT NULL COMMENT 'dingtalk | email'," +
                    "`robot_id` BIGINT NULL COMMENT 'channel=dingtalk 时必填'," +
                    "`email` VARCHAR(128) NULL COMMENT 'channel=email 时必填'," +
                    "`last_post_id` BIGINT NOT NULL DEFAULT 0 COMMENT '已推送到的 scan_post.id'," +
                    "`enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '1=启用 0=暂停'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)," +
                    "UNIQUE KEY `uk_user_keyword_channel` (`user_id`,`keyword`,`channel`)," +
                    "KEY `idx_user` (`user_id`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='羊毛雷达订阅'");
            // 巡检已改为零配置系统自检（2026-10-20），patrol_asset 废弃：幂等 DROP 清理旧表
            jdbcTemplate.execute("DROP TABLE IF EXISTS `patrol_asset`");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `patrol_setting` (" +
                    "`user_id` BIGINT NOT NULL," +
                    "`push_hour` TINYINT NOT NULL DEFAULT 8 COMMENT '日报推送小时（0-23）'," +
                    "`channel` VARCHAR(10) NOT NULL COMMENT 'dingtalk | email'," +
                    "`robot_id` BIGINT NULL," +
                    "`email` VARCHAR(128) NULL," +
                    "`enabled` TINYINT NOT NULL DEFAULT 1," +
                    "PRIMARY KEY (`user_id`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='巡检日报推送设置'");
            log.info("[INIT] 已自动执行 V12 迁移：radar_subscribe / patrol_setting（patrol_asset 已 DROP 清理）");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V12 迁移失败（请手动执行 sql/V12__radar_patrol.sql）：{}", e.getMessage());
        }
    }

    /** menu_item seed：{menuKey, platform, name, icon, hashUrl, sortNo, adminOnly, fixed}，desktop 在前 */
    private static final String[][] MENU_SEED = {
            {"userManage", "desktop", "用户管理", "👤", "#/userManage", "10", "0", "0"},
            {"messageBoard", "desktop", "留言板", "💬", "#/messageBoard", "20", "0", "0"},
            {"robotManage", "desktop", "钉钉机器人", "🤖", "#/robotManage", "30", "0", "0"},
            {"groupChat", "desktop", "群聊", "👥", "#/groupChat", "40", "0", "0"},
            {"javaApi", "desktop", "Java8-API", "☕", "#/javaApi", "50", "0", "0"},
            {"shellScript", "desktop", "Shell脚本", "🐚", "#/shellScript", "60", "0", "0"},
            {"note", "desktop", "记忆笔记", "📝", "#/note", "70", "0", "0"},
            {"shareFile", "desktop", "文件共享", "📁", "#/shareFile", "80", "0", "0"},
            {"pdfTool", "desktop", "证据材料整理", "📑", "#/pdfTool", "90", "0", "0"},
            {"sqlTool", "desktop", "SQL 查询", "🗄️", "#/sqlTool", "100", "1", "0"},
            {"dubboCall", "desktop", "Dubbo调用", "🔌", "#/dubboCall", "110", "0", "0"},
            {"archiveTool", "desktop", "归档下载", "📦", "#/archiveTool", "120", "0", "0"},
            {"welfare", "desktop", "福利专区", "🎁", "#/welfare", "130", "0", "0"},
            {"dayinfo", "desktop", "金融日报", "📈", "#/dayinfo", "135", "0", "0"},
            {"gateway", "desktop", "模型网关", "🔑", "#/gateway", "137", "0", "0"},

            {"batchTask", "desktop", "批次任务", "🗂️", "#/batchTask", "136", "1", "0"},

            {"opsConsole", "desktop", "运维管理台", "🛠️", "/api/ops.html", "138", "1", "0"},
            {"loginLog", "desktop", "登录日志", "📜", "#/loginLog", "145", "0", "0"},
            /* 模型管理/巡检日报/菜单管理/版本控制已迁入运维管理台（opsConsole），
               原工作台菜单行由 migrateMenuItemsToOpsConsole() 启动时删除 */
            /* message/group 原为底部 tab（hashUrl 空），V4.0 工作台改版后移入工作台网格（存量库走 V31） */
            {"message", "h5", "留言板", "💬", "#/message", "15", "0", "1"},
            {"group", "h5", "群聊", "👥", "#/group", "25", "0", "1"},
            {"user", "h5", "用户管理", "👤", "#/user", "110", "1", "0"},
            {"welfare", "h5", "福利专区", "🎁", "#/welfare", "120", "0", "0"},
            {"dayinfo", "h5", "金融日报", "📈", "#/dayinfo", "125", "0", "0"},
            {"gateway", "h5", "模型网关", "🔑", "#/gateway", "127", "0", "0"},

            {"batchTask", "h5", "批次任务", "🗂️", "#/batchTask", "128", "1", "0"},

            {"opsConsole", "h5", "运维管理台", "🛠️", "/api/ops.html", "129", "1", "0"},
            {"loginlog", "h5", "登录日志", "📜", "#/loginlog", "135", "0", "0"},
            {"robot", "h5", "钉钉机器人", "🤖", "#/robot", "140", "0", "0"},
            {"notes", "h5", "记忆笔记", "📝", "#/notes", "150", "0", "0"},
            {"share", "h5", "文件共享", "📁", "#/share", "160", "0", "0"},
            {"shell", "h5", "Shell脚本", "🐚", "#/shell", "170", "0", "0"},
            {"javaapi", "h5", "Java API", "☕", "#/javaapi", "180", "0", "0"},
            {"sql", "h5", "SQL查询", "🗄️", "#/sql", "190", "1", "0"},
            {"dubbo", "h5", "Dubbo调用", "🔌", "#/dubbo", "200", "0", "0"},
            {"archive", "h5", "归档下载", "📦", "#/archive", "210", "0", "0"},
            {"pdfTool", "h5", "证据材料整理", "📑", "#/pdfTool", "220", "0", "0"},
            /* modelManage/patrol/menuManage/appVersion 的 h5 行同模型管理 desktop 行：
               已迁入运维管理台（opsConsole），seed 移除 + 启动时 migrateMenuItemsToOpsConsole() 删除 */
    };

    /** 存量 menu_config 迁移映射：旧 desktop key → H5 key（旧 menu_config 用 desktop key 两端共用） */
    private static final String[][] MENU_KEY_MIGRATION = {
            {"userManage", "user"},
            {"messageBoard", "message"},
            {"robotManage", "robot"},
            {"groupChat", "group"},
            {"javaApi", "javaapi"},
            {"shellScript", "shell"},
            {"note", "notes"},
            {"shareFile", "share"},
            {"sqlTool", "sql"},
            {"dubboCall", "dubbo"},
            {"archiveTool", "archive"},
            {"welfare", "welfare"},
            {"patrol", "patrol"},
            {"pdfTool", "pdfTool"},
            {"menuManage", "menuManage"},
    };

    /** 已迁入运维管理台（opsConsole）的原工作台菜单 key（desktop 与 h5 行一并清理） */
    private static final String[] MIGRATED_TO_OPS_KEYS = {"modelManage", "patrol", "menuManage", "appVersion"};

    /**
     * V13 未发布前的开发库兜底：幂等给 menu_item 补 deleted 列（软删除，防止删除后重启被 seed/迁移复活）。
     */
    private void ensureMenuItemDeletedColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='menu_item' AND COLUMN_NAME='deleted'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] menu_item.deleted 列已存在，跳过补列");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `menu_item` " +
                    "ADD COLUMN `deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '1=已软删除，列表不显示且不被 seed/迁移复活' AFTER `fixed`");
            log.info("[INIT] 已自动升级 menu_item：增加 deleted 列");
        } catch (Exception e) {
            log.error("[INIT] menu_item 补 deleted 列失败（请手动执行 sql/V13__menu_item.sql）：{}", e.getMessage());
        }
    }

    /** menu_config 表是否存在（全新安装可能尚未执行 V6__menu_config.sql） */
    private boolean menuConfigTableExists() {
        Integer cnt = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM information_schema.TABLES " +
                        "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='menu_config'",
                Integer.class);
        return cnt != null && cnt > 0;
    }

    /**
     * 幂等升级 menu_config 增加 platform 维度（旧表仅按 menu_key 唯一，h5/desktop 共用一行配置）。
     * 列与唯一键各自独立检查、独立执行：若上次升级在两条 ALTER 之间中断（已加列但唯一键仍是 uk_menu_key），
     * 整体跳过会导致 ON DUPLICATE KEY 仍按 menu_key 判重 —— h5 保存会覆盖 desktop 行。
     */
    private void ensureMenuConfigPlatform() {
        if (!menuConfigTableExists()) {
            log.info("[INIT] menu_config 表不存在（全新安装未执行 V6），跳过 platform 升级与权限迁移");
            return;
        }
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='menu_config' AND COLUMN_NAME='platform'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] menu_config.platform 列已存在，跳过补列");
            } else {
                jdbcTemplate.execute("ALTER TABLE `menu_config` " +
                        "ADD COLUMN `platform` VARCHAR(10) NOT NULL DEFAULT 'desktop' COMMENT 'h5 | desktop，旧数据视为桌面' AFTER `menu_key`");
                log.info("[INIT] 已自动升级 menu_config：增加 platform 列");
            }
        } catch (Exception e) {
            log.error("[INIT] menu_config 补 platform 列失败（请手动执行 sql/V13__menu_item.sql 升级段）：{}", e.getMessage());
        }
        try {
            Integer idx = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.STATISTICS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='menu_config' AND INDEX_NAME='uk_key_platform'",
                    Integer.class);
            if (idx != null && idx > 0) {
                log.info("[INIT] menu_config 唯一键 uk_key_platform 已存在，跳过索引升级");
                return;
            }
            Integer oldIdx = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.STATISTICS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='menu_config' AND INDEX_NAME='uk_menu_key'",
                    Integer.class);
            if (oldIdx != null && oldIdx > 0) {
                jdbcTemplate.execute("ALTER TABLE `menu_config` " +
                        "DROP INDEX `uk_menu_key`, ADD UNIQUE KEY `uk_key_platform` (`menu_key`, `platform`)");
            } else {
                jdbcTemplate.execute("ALTER TABLE `menu_config` " +
                        "ADD UNIQUE KEY `uk_key_platform` (`menu_key`, `platform`)");
            }
            log.info("[INIT] 已自动升级 menu_config：唯一键重建为 (menu_key, platform)");
        } catch (Exception e) {
            log.error("[INIT] menu_config 唯一键升级失败（请手动执行 sql/V13__menu_item.sql 升级段）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保金融日报两表存在（对应 sql/V15__day_info.sql）：
     * day_info 按 (type, info_date) 唯一，外部推送同日覆盖；day_info_subscribe 多订阅（V16 去一人一条限制）。
     */
    private void ensureDayInfoTables() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `day_info` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`type` VARCHAR(32) NOT NULL DEFAULT 'finance' COMMENT '日报类型，finance=金融日报'," +
                    "`info_date` DATE NOT NULL COMMENT '日报所属日期（按 type+date 唯一）'," +
                    "`title` VARCHAR(255) NOT NULL DEFAULT '' COMMENT '标题，默认「金融日报 YYYY-MM-DD」'," +
                    "`content` MEDIUMTEXT COMMENT 'md 原文'," +
                    "`brief` TEXT NULL COMMENT '简洁版内容，订阅推送用；空则后端自动截取正文'," +
                    "`notified` TINYINT NOT NULL DEFAULT 1 COMMENT '订阅提醒发送标记：0=待推送 1=已发送/无需发送'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)," +
                    "UNIQUE KEY `uk_type_date` (`type`,`info_date`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='金融日报（外部加密推送，每日一条）'");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `day_info_subscribe` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`user_id` BIGINT NOT NULL COMMENT '订阅属主，一人多条'," +
                    "`channel` VARCHAR(10) NOT NULL COMMENT 'dingtalk | email'," +
                    "`robot_id` BIGINT NULL COMMENT 'channel=dingtalk 时必填'," +
                    "`email` VARCHAR(128) NULL COMMENT 'channel=email 时必填'," +
                    "`enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '1=启用 0=暂停'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)," +
                    "KEY `idx_user` (`user_id`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='金融日报订阅提醒'");
            ensureDayInfoSubscribeMulti();
            ensureDayInfoBriefColumn();
            ensureDayInfoNotifiedColumn();
            log.info("[INIT] 已自动执行 V15-V18 迁移：day_info / day_info_subscribe（多订阅）/ brief / notified");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V15/V16 迁移失败（请手动执行 sql/V15__day_info.sql、V16__dayinfo_subscribe_multi.sql）：{}", e.getMessage());
        }
    }

    /**
     * V18 升级兜底：day_info 若无 notified 列（订阅提醒发送标记）则幂等补列。
     * 默认值 1：存量历史行不回灌提醒；新插入行由 service 显式写 0。
     */
    private void ensureDayInfoNotifiedColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='day_info' AND COLUMN_NAME='notified'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] day_info.notified 列已存在，跳过 V18 补列");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `day_info` " +
                    "ADD COLUMN `notified` TINYINT NOT NULL DEFAULT 1 " +
                    "COMMENT '订阅提醒发送标记：0=待推送 1=已发送/无需发送' AFTER `brief`");
            log.info("[INIT] 已自动执行 V18 迁移：day_info 增加 notified 列");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V18 迁移失败（请手动执行 sql/V18__day_info_notified.sql）：{}", e.getMessage());
        }
    }

    /**
     * V17 升级兜底：day_info 若无 brief 列（简洁版，订阅推送用）则幂等补列。
     */
    private void ensureDayInfoBriefColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='day_info' AND COLUMN_NAME='brief'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] day_info.brief 列已存在，跳过 V17 补列");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `day_info` " +
                    "ADD COLUMN `brief` TEXT NULL COMMENT '简洁版内容，订阅推送用；空则后端自动截取正文' AFTER `content`");
            log.info("[INIT] 已自动执行 V17 迁移：day_info 增加 brief 列");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V17 迁移失败（请手动执行 sql/V17__day_info_brief.sql）：{}", e.getMessage());
        }
    }

    /**
     * V16 升级兜底：旧库 day_info_subscribe 若仍带 uk_user 唯一键（一人一条），
     * 幂等改为普通索引 idx_user，支持一人多订阅（多个钉钉机器人 + 多个邮箱）。
     */
    private void ensureDayInfoSubscribeMulti() {
        try {
            Integer uk = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.STATISTICS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='day_info_subscribe' AND INDEX_NAME='uk_user'",
                    Integer.class);
            if (uk == null || uk == 0) {
                log.info("[INIT] day_info_subscribe 无 uk_user，跳过 V16 升级");
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `day_info_subscribe` " +
                    "DROP KEY `uk_user`, ADD KEY `idx_user` (`user_id`)");
            log.info("[INIT] 已自动执行 V16 迁移：day_info_subscribe 支持多订阅");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V16 迁移失败（请手动执行 sql/V16__dayinfo_subscribe_multi.sql）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保登录日志表存在（对应 sql/V14__login_log.sql）。
     * 部署环境无 mysql 客户端，故启动时自检建表；已存在则跳过。
     * 失败仅记录提示，不阻断启动（登录日志写入本身也是尽力而为）。
     */
    private void ensureLoginLogTable() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='login_log'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] login_log 表已存在，跳过 V14 建表");
                return;
            }
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `login_log` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`user_id` BIGINT NULL COMMENT '登录用户 id；失败尝试且用户不存在时为 NULL'," +
                    "`username` VARCHAR(64) NOT NULL COMMENT '尝试登录的用户名/邮箱，OAuth 为登录名'," +
                    "`event` VARCHAR(20) NOT NULL COMMENT 'login_success | login_fail | logout'," +
                    "`channel` VARCHAR(20) NOT NULL COMMENT 'password | github | gitee | email'," +
                    "`ip` VARCHAR(64) NULL COMMENT '客户端 IP'," +
                    "`detail` VARCHAR(255) NULL COMMENT '失败原因等补充信息'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)," +
                    "KEY `idx_user_id` (`user_id`)," +
                    "KEY `idx_create_time` (`create_time`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='登录日志（保留 90 天）'");
            log.info("[INIT] 已自动执行 V14 迁移：创建 login_log 登录日志表");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V14 迁移失败（请手动执行 sql/V14__login_log.sql）：{}", e.getMessage());
        }
    }

    /**
     * 幂等确保菜单注册表存在（对应 sql/V13__menu_item.sql）：
     * 1. 自检建表；2. 补 deleted 列兜底旧开发库；3. INSERT IGNORE 幂等补种（保留已有运营改动，软删行不受影响）；
     * 4. menu_config 升级 platform 维度；5. 存量 menu_config 权限迁移到 H5 key（仅当目标 h5 行存在且未软删）。
     * 失败仅记录提示，不阻断启动（菜单读取直接走 menu_item 表）。
     */
    /**
     * V19：AI 工具模型网关（wb_gateway_key 每用户 API Key + wb_gateway_config 模型开关）。
     * 幂等建表 + 配置行播种；失败仅记录提示，可手动执行 sql/V19__wb_gateway.sql。
     */
    private void ensureWbGatewayTables() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `wb_gateway_key` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`user_id` BIGINT NOT NULL COMMENT 'Key 属主'," +
                    "`name` VARCHAR(50) NOT NULL DEFAULT '' COMMENT '备注名'," +
                    "`api_key` VARCHAR(255) NOT NULL COMMENT 'Key 明文的 SM4 密文（随机 IV，不可等值查询）'," +
                    "`key_hash` CHAR(64) NOT NULL COMMENT 'Key 明文的 SM3 摘要（等值查询用）'," +
                    "`model` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '用户自选模型（空=按请求模型/默认），仅模型开关开启时生效'," +
                    "`model_override` TINYINT NULL COMMENT 'NULL=跟随全局开关 1=强制开 0=强制关（仅管理员可设）'," +
                    "`enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '1=启用 0=停用'," +
                    "`active_date` DATE NULL COMMENT '生效日期：仅当天有效，次日自动停用需用户重新启用'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "`last_used_time` DATETIME NULL COMMENT '最近一次网关调用时间'," +
                    "PRIMARY KEY (`id`)," +
                    "UNIQUE KEY `uk_key_hash` (`key_hash`)," +
                    "KEY `idx_user` (`user_id`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI 工具网关 API Key（每用户最多 5 把）'");
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `wb_gateway_config` (" +
                    "`id` BIGINT NOT NULL COMMENT '固定单行 id=1'," +
                    "`model_switch` TINYINT NOT NULL DEFAULT 1 COMMENT '1=开：用户自选模型生效 0=关：静默映射到免费模型（对用户不可见）'," +
                    "`free_priority` VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '免费模型手动优先级（逗号分隔 id，空=自动）'," +

                    "`fallback_models` VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '兜底模型（逗号分隔 id，免费模型都不可用时的最后手段，按顺序）'," +
                    "`qoder_auto_checkin` TINYINT NOT NULL DEFAULT 1 COMMENT '1=每天自动领取签到积分 0=关闭'," +
                    "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型网关全局配置（仅管理员可改）'");
            jdbcTemplate.update("INSERT IGNORE INTO wb_gateway_config (id, model_switch) VALUES (1, 1)");
            ensureWbGatewayKeyOverrideColumn();
            ensureWbGatewayKeyActiveDateColumn();
            ensureWbGatewayFreePriorityColumn();

            ensureWbGatewayFallbackModelsColumn();
            ensureQoderAutoCheckinColumn();
            ensureWbGatewayUsageTable();
            ensureWbGatewayUsagePayloadColumns();
            log.info("[INIT] 已自动执行 V19-V21 迁移：wb_gateway_key / wb_gateway_config / wb_gateway_usage（模型网关）");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V19 迁移失败（请手动执行 sql/V19__wb_gateway.sql）：{}", e.getMessage());
        }
    }
    /**
     * V20 升级兜底：wb_gateway_key 若无 model_override 列（Key 级模型开关）则幂等补列。
     */
    private void ensureWbGatewayKeyOverrideColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='wb_gateway_key' AND COLUMN_NAME='model_override'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `wb_gateway_key` ADD COLUMN `model_override` TINYINT NULL " +
                    "COMMENT 'NULL=跟随全局开关 1=强制开 0=强制关（静默映射免费模型，仅管理员可设）' AFTER `model`");
            log.info("[INIT] 已自动执行 V20 迁移：wb_gateway_key 补 model_override 列（Key 级模型开关）");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V20 迁移失败（请手动执行 sql/V20__wb_gateway_key_override.sql）：{}", e.getMessage());
        }
    }

    /**
     * V24：批次任务表（batch_task）+ 播种 aiAgent 任务（每天 08:00 执行 /apps/GIT/aiAgent 下的 agent.py）。
     * 幂等建表 + INSERT IGNORE（已有配置不被覆盖）；失败仅提示，可手动执行 sql/V24__batch_task.sql。
     */
    private void ensureBatchTaskTable() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `batch_task` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`task_code` VARCHAR(50) NOT NULL COMMENT '任务ID（唯一短码，也是日志文件名）'," +
                    "`name` VARCHAR(100) NOT NULL DEFAULT '' COMMENT '任务名称'," +
                    "`work_dir` VARCHAR(500) NOT NULL DEFAULT '' COMMENT '任务目录（进程工作目录）'," +
                    "`script` VARCHAR(1000) NOT NULL DEFAULT '' COMMENT '执行脚本/命令（bash -lc）'," +
                    "`exec_mode` VARCHAR(16) NOT NULL DEFAULT 'serial' COMMENT 'serial=串行（运行中跳过） parallel=允许并发'," +
                    "`plan` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '执行计划 cron（6 段），空=仅手动'," +
                    "`enabled` TINYINT NOT NULL DEFAULT 1 COMMENT '1=启用 0=停用'," +
                    "`timeout_sec` INT NOT NULL DEFAULT 3600 COMMENT '超时秒数'," +
                    "`last_run_time` DATETIME NULL," +
                    "`next_run_time` DATETIME NULL," +
                    "`run_count` INT NOT NULL DEFAULT 0," +
                    "`last_status` VARCHAR(16) NOT NULL DEFAULT '' COMMENT 'ok|fail|timeout|running'," +
                    "`last_exit_code` INT NULL," +
                    "`last_duration_ms` BIGINT NULL," +
                    "`last_log` TEXT NULL COMMENT '最近一次执行日志尾部'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)," +
                    "UNIQUE KEY `uk_task_code` (`task_code`)," +
                    "KEY `idx_next_run` (`enabled`,`next_run_time`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='批次任务'");
            // 内置任务：金融日报智能体（每天 08:00）
            seedBatchTask("aiAgent", "金融日报智能体", "/apps/GIT/aiAgent",
                    ".venv/bin/python agent.py", "0 0 8 * * ?", 3600);
            // 内置任务：福利羊毛抓取（每 10 分钟）
            seedBatchTask("dataScan", "福利羊毛抓取", "/apps/GIT/dataScan",
                    ".venv/bin/python -m datascan.main --once", "0 */10 * * * ?", 600);
            // 内置任务：金融日报生成触发（每天 08:00，经免登录令牌接口调内置智能体）
            seedBatchTask("dayinfoAgent", "金融日报生成触发", "/tmp",
                    "TOKEN=$(unzip -p /apps/project/wxyd/app-1.0.0.jar BOOT-INF/classes/env.properties "
                            + "| grep '^wxyd.dayinfo.agent.trigger-token=' | cut -d= -f2-); "
                            + "curl -sS -X POST http://127.0.0.1:8090/api/common/dayinfo/agent/trigger "
                            + "-H \"X-Trigger-Token: $TOKEN\"",
                    "0 0 8 * * ?", 600);
            log.info("[INIT] batch_task 表就绪（批次任务：aiAgent 每日 08:00 / dataScan 每 10 分钟 / dayinfoAgent 每日 08:00 触发日报）");
        } catch (Exception e) {
            log.error("[INIT] batch_task 建表/播种失败（请手动执行 sql/V24__batch_task.sql）：{}", e.getMessage());
        }
    }

    /**
     * V29：Dubbo 调用测试工具已保存请求表（按用户隔离，支持目录分组）。
     * 幂等建表；失败仅提示，可手动建表。
     */
    private void ensureDubboRequestTable() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='dubbo_request'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] dubbo_request 表已存在，跳过建表");
                return;
            }
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `dubbo_request` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`user_id` BIGINT NOT NULL COMMENT '请求属主'," +
                    "`name` VARCHAR(100) NOT NULL COMMENT '请求名称，同一用户同一目录内唯一'," +
                    "`folder` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '目录名，空串=根目录（不分组）'," +
                    "`registry_address` VARCHAR(255) NOT NULL DEFAULT '' COMMENT '注册中心地址'," +
                    "`service_name` VARCHAR(255) NOT NULL DEFAULT '' COMMENT 'Dubbo 服务名'," +
                    "`version` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '服务版本'," +
                    "`timeout` INT NOT NULL DEFAULT 30000 COMMENT '超时毫秒'," +
                    "`interface_name` VARCHAR(255) NOT NULL DEFAULT '' COMMENT '接口全名'," +
                    "`method_name` VARCHAR(128) NOT NULL DEFAULT '' COMMENT '方法名'," +
                    "`param_json` MEDIUMTEXT COMMENT '请求参数 JSON 原文'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "`update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)," +
                    "UNIQUE KEY `uk_user_folder_name` (`user_id`,`folder`,`name`)," +
                    "KEY `idx_user` (`user_id`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Dubbo 调用测试工具已保存请求'");
            log.info("[INIT] 已执行迁移：创建 dubbo_request 表（Dubbo 调用请求按用户/目录存储）");
        } catch (Exception e) {
            log.error("[INIT] dubbo_request 建表失败（请手动建表）：{}", e.getMessage());
        }
    }

    /**
     * 运维管理台审计表 ops_audit：记录重启/清日志/备份/恢复等写操作。
     * SQL 见 mapper/OpsMapper.xml（countAuditTable / createAuditTable）。
     * 幂等建表；失败仅提示，不阻断启动（审计写入本身也是尽力而为）。
     */
    private void ensureOpsAuditTable() {
        try {
            if (opsMapper.countAuditTable() > 0) {
                log.info("[INIT] ops_audit 表已存在，跳过建表");
                return;
            }
            opsMapper.createAuditTable();
            log.info("[INIT] 已执行迁移：创建 ops_audit 表（运维管理台操作审计）");
        } catch (Exception e) {
            log.error("[INIT] ops_audit 建表失败（请手动建表）：{}", e.getMessage());
        }
    }

    /**
     * V25 升级兜底：wb_gateway_config 若无 free_priority 列（免费模型手动优先级）则幂等补列。
     */
    private void ensureWbGatewayFreePriorityColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='wb_gateway_config' AND COLUMN_NAME='free_priority'",
                    Integer.class);
            if (cnt != null && cnt > 0) return;
            jdbcTemplate.execute("ALTER TABLE `wb_gateway_config` ADD COLUMN `free_priority` VARCHAR(1000) NOT NULL DEFAULT '' " +
                    "COMMENT '免费模型手动优先级（逗号分隔 id，空=自动）' AFTER `model_switch`");
            log.info("[INIT] 已自动执行 V25 迁移：wb_gateway_config 补 free_priority 列（免费模型优先级）");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V25 迁移失败（请手动执行 sql/V25__wb_gateway_free_priority.sql）：{}", e.getMessage());
        }
    }

    /**
     * V28 升级兜底：wb_gateway_config 补 fallback_models 列（免费模型都不可用时的兜底模型，付费）。
     */
    private void ensureWbGatewayFallbackModelsColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='wb_gateway_config' AND COLUMN_NAME='fallback_models'",
                    Integer.class);
            if (cnt != null && cnt > 0) return;
            jdbcTemplate.execute("ALTER TABLE `wb_gateway_config` ADD COLUMN `fallback_models` VARCHAR(1000) NOT NULL DEFAULT '' " +
                    "COMMENT '兜底模型（逗号分隔 id，免费模型都不可用时的最后手段，按顺序）' AFTER `free_priority`");
            log.info("[INIT] 已自动执行 V28 迁移：wb_gateway_config 补 fallback_models 列（兜底模型）");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V28 迁移失败（请手动执行 sql/V28__wb_gateway_fallback_models.sql）：{}", e.getMessage());
        }
    }

    /**
     * V26 升级兜底：wb_gateway_config 补 qoder_auto_checkin 列（每天自动领取签到积分）。
     */
    private void ensureQoderAutoCheckinColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='wb_gateway_config' AND COLUMN_NAME='qoder_auto_checkin'",
                    Integer.class);
            if (cnt != null && cnt > 0) return;
            jdbcTemplate.execute("ALTER TABLE `wb_gateway_config` ADD COLUMN `qoder_auto_checkin` TINYINT NOT NULL DEFAULT 1 " +
                    "COMMENT '1=每天自动领取签到积分 0=关闭' AFTER `free_priority`");
            log.info("[INIT] 已自动执行 V26 迁移：wb_gateway_config 补 qoder_auto_checkin 列");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V26 迁移失败（请手动执行 sql/V26__qoder_auto_checkin.sql）：{}", e.getMessage());
        }
    }

    /** 批次任务播种：按 task_code 幂等插入，已有配置（含用户改过的计划）不被覆盖 */
    private void seedBatchTask(String code, String name, String workDir, String script, String plan, int timeoutSec) {
        jdbcTemplate.update("INSERT IGNORE INTO `batch_task` " +
                        "(`task_code`,`name`,`work_dir`,`script`,`exec_mode`,`plan`,`enabled`,`timeout_sec`,`next_run_time`) " +
                        "VALUES (?,?,?,?,?,?,?,?,?)",
                code, name, workDir, script, "serial", plan, 1, timeoutSec,
                com.cyz.batch.service.BatchTaskService.nextRun(plan));
    }

    /**
     * V23 升级兜底：wb_gateway_key 若无 active_date 列（Key 仅当天有效）则幂等补列。
     */
    private void ensureWbGatewayKeyActiveDateColumn() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='wb_gateway_key' AND COLUMN_NAME='active_date'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                return;
            }
            jdbcTemplate.execute("ALTER TABLE `wb_gateway_key` ADD COLUMN `active_date` DATE NULL " +
                    "COMMENT '生效日期：仅当天有效，次日自动停用需用户重新启用' AFTER `enabled`");
            log.info("[INIT] 已自动执行 V23 迁移：wb_gateway_key 补 active_date 列（Key 当天有效）");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V23 迁移失败（请手动执行 sql/V23__wb_gateway_key_daily.sql）：{}", e.getMessage());
        }
    }
    /**
     * V21：模型网关令牌消耗统计表（每次对话请求一条）。
     */
    private void ensureWbGatewayUsageTable() {
        try {
            jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `wb_gateway_usage` (" +
                    "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                    "`user_id` BIGINT NOT NULL COMMENT '调用者'," +
                    "`key_id` BIGINT NOT NULL COMMENT '使用的网关 Key'," +
                    "`protocol` VARCHAR(16) NOT NULL DEFAULT 'anthropic' COMMENT 'anthropic | openai'," +
                    "`requested_model` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '客户端请求的模型名'," +
                    "`used_model` VARCHAR(64) NOT NULL DEFAULT '' COMMENT '实际使用的上游模型（映射后）'," +
                    "`stream` TINYINT NOT NULL DEFAULT 0 COMMENT '1=流式 0=非流式'," +
                    "`input_tokens` BIGINT NOT NULL DEFAULT 0," +
                    "`output_tokens` BIGINT NOT NULL DEFAULT 0," +
                    "`duration_ms` BIGINT NOT NULL DEFAULT 0," +
                    "`status` VARCHAR(16) NOT NULL DEFAULT 'ok' COMMENT 'ok | error'," +
                    "`error_kind` VARCHAR(32) NULL COMMENT '失败类别（invalid_request/auth_error/...）'," +
                    "`account` VARCHAR(128) NOT NULL DEFAULT '' COMMENT '服务本请求的账号/来源'," +
                    "`request_data` MEDIUMTEXT NULL COMMENT '客户端请求数据 JSON（超长截断）'," +
                    "`response_data` MEDIUMTEXT NULL COMMENT '应答数据 JSON（聚合后的内容/工具调用/usage，超长截断）'," +
                    "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                    "PRIMARY KEY (`id`)," +
                    "KEY `idx_user` (`user_id`)," +
                    "KEY `idx_create_time` (`create_time`)," +
                    "KEY `idx_used_model` (`used_model`)" +
                    ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='模型网关令牌消耗统计'");
            log.info("[INIT] 已自动执行 V21 迁移：wb_gateway_usage（令牌消耗统计）");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V21 迁移失败（请手动执行 sql/V21__wb_gateway_usage.sql）：{}", e.getMessage());
        }
    }

    /**
     * V22 升级兜底：wb_gateway_usage 若无 request_data / response_data 列则幂等补列。
     * V27：补 account 列（调用明细大字段改存 /apps/shareFile/gateway/ 后，DB 只留账号/来源元数据）。
     */
    private void ensureWbGatewayUsagePayloadColumns() {
        try {
            for (String[] col : new String[][]{
                    {"request_data", "MEDIUMTEXT NULL COMMENT '客户端请求数据 JSON（超长截断）'"},
                    {"response_data", "MEDIUMTEXT NULL COMMENT '应答数据 JSON（聚合后的内容/工具调用/usage，超长截断）'"},
                    {"account", "VARCHAR(128) NOT NULL DEFAULT '' COMMENT '服务本请求的账号/来源'"}}) {
                Integer cnt = jdbcTemplate.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.COLUMNS " +
                                "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='wb_gateway_usage' AND COLUMN_NAME=?",
                        Integer.class, col[0]);
                if (cnt != null && cnt > 0) continue;
                jdbcTemplate.execute("ALTER TABLE `wb_gateway_usage` ADD COLUMN `" + col[0] + "` " + col[1]);
            }
            log.info("[INIT] 已自动执行 V22 迁移：wb_gateway_usage 补 request_data / response_data 列");
        } catch (Exception e) {
            log.error("[INIT] 自动执行 V22 迁移失败（请手动执行 sql/V22__wb_gateway_usage_payload.sql）：{}", e.getMessage());
        }
    }
    private void ensureMenuItems() {
        try {
            Integer cnt = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.TABLES " +
                            "WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME='menu_item'",
                    Integer.class);
            if (cnt != null && cnt > 0) {
                log.info("[INIT] menu_item 表已存在，跳过 V13 建表");
            } else {
                jdbcTemplate.execute("CREATE TABLE IF NOT EXISTS `menu_item` (" +
                        "`id` BIGINT NOT NULL AUTO_INCREMENT," +
                        "`menu_key` VARCHAR(50) NOT NULL COMMENT '前端模块名/路由名'," +
                        "`platform` VARCHAR(10) NOT NULL COMMENT 'h5 | desktop'," +
                        "`name` VARCHAR(50) NOT NULL COMMENT '显示名'," +
                        "`icon` VARCHAR(20) NOT NULL DEFAULT '' COMMENT 'emoji 图标'," +
                        "`hash_url` VARCHAR(100) NOT NULL DEFAULT '' COMMENT 'hash 路由如 #/welfare；空=固定tab入口'," +
                        "`sort_no` INT NOT NULL DEFAULT 0," +
                        "`admin_only` TINYINT NOT NULL DEFAULT 0 COMMENT '1=仅管理员可见'," +
                        "`fixed` TINYINT NOT NULL DEFAULT 0 COMMENT '1=结构性入口，菜单管理页禁止删除'," +
                        "`deleted` TINYINT NOT NULL DEFAULT 0 COMMENT '1=已软删除，列表不显示且不被 seed/迁移复活'," +
                        "`create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP," +
                        "PRIMARY KEY (`id`)," +
                        "UNIQUE KEY `uk_key_platform` (`menu_key`,`platform`)" +
                        ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='菜单注册表'");
                log.info("[INIT] 已自动执行 V13 迁移：创建 menu_item 菜单注册表");
            }
            ensureMenuItemDeletedColumn();
            for (String[] row : MENU_SEED) {
                jdbcTemplate.update("INSERT IGNORE INTO menu_item " +
                                "(`menu_key`,`platform`,`name`,`icon`,`hash_url`,`sort_no`,`admin_only`,`fixed`) " +
                                "VALUES (?,?,?,?,?,?,?,?)",
                        row[0], row[1], row[2], row[3], row[4],
                        Integer.parseInt(row[5]), Integer.parseInt(row[6]), Integer.parseInt(row[7]));
            }
            migrateMenuItemsToOpsConsole();
            ensureMenuConfigPlatform();
            if (!menuConfigTableExists()) {
                // 全新安装未执行 V6：无存量权限可迁移（跳过提示已在 ensureMenuConfigPlatform 打印）
                return;
            }
            Map<String, Map<String, Object>> configs = new HashMap<>();
            for (Map<String, Object> c : mysqlMapper.listMenuConfigs()) {
                configs.put(c.get("menuKey") + "|" + c.get("platform"), c);
            }
            int copied = 0;
            Set<String> itemKeys = new HashSet<>();
            for (Map<String, Object> item : mysqlMapper.listMenuItems()) {
                itemKeys.add(item.get("menuKey") + "|" + item.get("platform"));
            }
            for (String[] pair : MENU_KEY_MIGRATION) {
                // 旧 menu_config 不带 platform，升级后存量行被回填为 desktop
                Map<String, Object> src = configs.get(pair[0] + "|desktop");
                if (src == null || configs.containsKey(pair[1] + "|h5")) {
                    continue;
                }
                // 防止删除后重启被迁移逻辑复活：listMenuItems 已过滤 deleted=1，
                // 目标 h5 菜单项无行或已软删时跳过拷贝，否则会把旧 desktop 配置拷回并生成孤儿 menu_config 行
                if (!itemKeys.contains(pair[1] + "|h5")) {
                    continue;
                }
                mysqlMapper.upsertMenuConfig(pair[1], "h5", ((Number) src.get("visible")).intValue(),
                        (String) src.get("userIds"));
                copied++;
            }
            if (copied > 0) {
                log.info("[INIT] 已迁移 {} 条 menu_config 到 H5 key", copied);
            }
        } catch (Exception e) {
            log.error("[INIT] menu_item 建表/seed 失败（请手动执行 sql/V13__menu_item.sql）：{}", e.getMessage());
        }
    }

    /**
     * 工作台 → 运维管理台菜单迁移：模型管理/巡检日报/菜单管理/版本控制四个模块的
     * 前端已迁入独立运维台页面（ops.html，菜单行 opsConsole 由上方 seed 幂等补种），
     * 启动时物理删除 menu_item 中对应 key 的 desktop 与 h5 行（含历史软删行），
     * 避免工作台/H5 出现指向已迁移模块的死入口。
     * 物理删除幂等（行不存在时影响行数为 0）；对应 menu_config 权限行不清理（孤儿配置不影响读取）。
     */
    private void migrateMenuItemsToOpsConsole() {
        try {
            StringBuilder in = new StringBuilder();
            for (String key : MIGRATED_TO_OPS_KEYS) {
                if (in.length() > 0) in.append(',');
                in.append('\'').append(key).append('\'');
            }
            int n = jdbcTemplate.update("DELETE FROM menu_item WHERE menu_key IN (" + in + ")");
            if (n > 0) {
                log.info("[INIT] 已迁移菜单：删除 {} 行已迁往运维管理台的工作台菜单（{}）", n, String.join("/", MIGRATED_TO_OPS_KEYS));
            }
        } catch (Exception e) {
            log.error("[INIT] 迁往运维管理台的菜单行删除失败（可手动 DELETE）：{}", e.getMessage());
        }
    }
}
