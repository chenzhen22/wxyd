-- V35: 批次任务播种「金融日报生成触发」（每天 08:00 经免登录令牌接口调内置智能体）
-- 全新安装由 DataInitializer.ensureBatchTaskTable 启动自检自动播种（本文件为手工执行备份）。
-- 依赖：wxyd.dayinfo.agent.trigger-token 已在 env.properties 配置（留空=接口禁用）。
INSERT IGNORE INTO `batch_task`
  (`task_code`,`name`,`work_dir`,`script`,`exec_mode`,`plan`,`enabled`,`timeout_sec`,`next_run_time`)
VALUES
  ('dayinfoAgent','金融日报生成触发','/tmp',
   'TOKEN=$(unzip -p /apps/project/wxyd/app-1.0.0.jar BOOT-INF/classes/env.properties | grep ''^wxyd.dayinfo.agent.trigger-token='' | cut -d= -f2-); curl -sS -X POST http://127.0.0.1:8090/api/common/dayinfo/agent/trigger -H "X-Trigger-Token: $TOKEN"',
   'serial','0 0 8 * * ?',1,600,NULL);
