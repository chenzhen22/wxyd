-- TRAE 企业版通道（2026-12-04）：provider 最优先配置
-- 逗号分隔的 provider id（如 trae-cn）；路由时这些 provider 排最前（在其可用前提下）。
ALTER TABLE `wb_gateway_config`
    ADD COLUMN `priority_providers` VARCHAR(200) NOT NULL DEFAULT ''
    COMMENT 'provider 最优先（逗号分隔 provider id，如 trae-cn；空=按可用性自动排序）' AFTER `fallback_models`;
