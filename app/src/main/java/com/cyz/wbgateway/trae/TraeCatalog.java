package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyz.wbgateway.provider.ModelCatalog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * TRAE 模型目录：batch_get_detail_param 按「通道白名单优先级」合并去重；
 * 失败退 xdpool 兜底表。模型 id 统一加 trae: 前缀。
 * <p>
 * 企业版按量计费、无免费模型概念：freeIds() 恒空——不把 creditsRate=0 当免费，
 * 避免静默映射把企业额度当免费额度消耗。
 */
public class TraeCatalog implements ModelCatalog {

    public static final String PREFIX = "trae:";

    /** 通用通道在前（顺序即优先级），专用通道在后（只有通用不含才命中） */
    static final String[] CHANNELS = {
            "solo_agent", "solo_work_lite", "solo_agent_remote", "solo_work_remote", "solo_agent_lite",
            "chat_v3", "builder_v3", "solo_coder", "solo_design_lite", "solo_design_remote",
            "git_ai", "code_reviewer", "code_review_summary", "multimodal", "system_diagnosis"
    };

    public static class ModelInfo {
        public String id;            // 不带前缀的 config_name
        public String name;
        public String channel;       // function 通道
        public long contextWindow;
        public long maxOutputTokens;
        public boolean maxMode;
        public long maxModeContextWindow;
        public long maxModeOutputTokens;
    }

    private final List<ModelInfo> models;
    private final Map<String, ModelInfo> byId = new LinkedHashMap<>();
    private final String source;

    private TraeCatalog(List<ModelInfo> models, String source) {
        this.models = models;
        this.source = source;
        for (ModelInfo m : models) byId.put(m.id.toLowerCase(Locale.ROOT), m);
    }

    public static TraeCatalog empty() {
        return new TraeCatalog(new ArrayList<>(), "empty");
    }

    public List<ModelInfo> getModels() {
        return models;
    }

    public ModelInfo byId(String id) {
        if (id == null) return null;
        String raw = stripPrefix(id).toLowerCase(Locale.ROOT);
        return byId.get(raw);
    }

    /* ==================== live 解析（xdpool parseTraeBatchModelList） ==================== */

    public static TraeCatalog parse(JSONObject body) {
        List<ModelInfo> out = new ArrayList<>();
        if (body == null) return new TraeCatalog(out, "live");
        JSONArray groups = body.getJSONArray("function_configs");
        if (groups == null || groups.isEmpty()) groups = body.getJSONArray("FunctionConfigs");
        if (groups == null) return new TraeCatalog(out, "live");
        Map<String, ModelInfo> chosen = new LinkedHashMap<>();
        Map<String, Integer> chosenRank = new LinkedHashMap<>();
        for (int gi = 0; gi < groups.size(); gi++) {
            JSONObject group = groups.getJSONObject(gi);
            if (group == null) continue;
            String channel = str(group, "function", "Function");
            int rank = rankOf(channel);
            if (rank < 0) continue;
            JSONArray list = group.getJSONArray("config_info_list");
            if (list == null || list.isEmpty()) list = group.getJSONArray("ConfigInfoList");
            if (list == null) continue;
            for (int mi = 0; mi < list.size(); mi++) {
                JSONObject entry = list.getJSONObject(mi);
                if (entry == null) continue;
                ModelInfo m = parseEntry(entry, channel);
                if (m == null) continue;
                String key = m.id.toLowerCase(Locale.ROOT);
                Integer incumbentRank = chosenRank.get(key);
                if (incumbentRank == null || rank < incumbentRank) {
                    chosen.put(key, m);
                    chosenRank.put(key, rank);
                }
            }
        }
        return new TraeCatalog(new ArrayList<>(chosen.values()), "live");
    }

    private static ModelInfo parseEntry(JSONObject entry, String channel) {
        String id = str(entry, "config_name", "ConfigName");
        if (id.isEmpty()) return null;
        // 过滤：usage 非 chat_completion / 开关关 / 隐藏 / 自定义模型
        String usage = str(entry, "usage", "Usage");
        if (!usage.isEmpty() && !"chat_completion".equals(usage)) return null;
        Boolean enabledSwitch = bool(entry, "config_switch", "ConfigSwitch");
        if (Boolean.FALSE.equals(enabledSwitch)) return null;
        Boolean hidden = bool(entry, "is_invisible_to_user", "IsInvisibleToUser");
        if (Boolean.TRUE.equals(hidden)) return null;
        JSONObject display = entry.getJSONObject("display_config");
        if (display == null) display = entry.getJSONObject("DisplayConfig");
        Boolean custom = display == null ? null : bool(display, "is_custom_model", "IsCustomModel");
        if (Boolean.TRUE.equals(custom)) return null;

        ModelInfo m = new ModelInfo();
        m.id = id;
        m.name = display == null ? id : orDefault(str(display, "display_name", "DisplayName"), id);
        m.channel = channel;
        JSONObject ctx = entry.getJSONObject("context_window_tokens");
        if (ctx == null) ctx = entry.getJSONObject("ContextWindowTokens");
        if (ctx != null) {
            m.contextWindow = firstPositive(ctx, "dev", "Dev", "max", "Max");
            m.maxModeContextWindow = firstPositive(ctx, "max", "Max");
        }
        m.maxOutputTokens = detailMaxTokens(entry, "__dev");
        m.maxModeOutputTokens = detailMaxTokens(entry, "__max");
        m.maxMode = display != null && Boolean.TRUE.equals(bool(display, "max_mode", "MaxMode"));
        return m;
    }

    /** model_detail_list 取 preferredSuffix 结尾条目的 max_tokens（没有则取首条） */
    private static long detailMaxTokens(JSONObject entry, String preferredSuffix) {
        JSONArray details = entry.getJSONArray("model_detail_list");
        if (details == null || details.isEmpty()) details = entry.getJSONArray("ModelDetailList");
        if (details == null) return 0;
        JSONObject chosen = null;
        for (int i = 0; i < details.size(); i++) {
            JSONObject d = details.getJSONObject(i);
            if (d == null) continue;
            String name = str(d, "model_name", "ModelName");
            if (name.endsWith(preferredSuffix)) {
                chosen = d;
                break;
            }
            if (chosen == null) chosen = d;
        }
        return chosen == null ? 0 : Math.max(0, firstPositive(chosen, "max_tokens", "MaxTokens"));
    }

    /* ==================== fallback（xdpool 兜底表，去 isHidden） ==================== */

    private static final String[][] FALLBACK = {
            {"DeepSeek-V4-Flash-Official", "DeepSeek V4 Flash Official"},
            {"Doubao-Seed-2.1-Pro", "Doubao Seed 2.1 Pro"},
            {"seed-code-pro-0430", "Seed Code Pro 0430"},
            {"Doubao-Seed-2.1-Turbo", "Doubao Seed 2.1 Turbo"},
            {"Doubao-Seed-2.0-Code", "Doubao Seed 2.0 Code"},
            {"glm-5.2", "GLM-5.2"},
            {"glm-5-turbo", "GLM-5 Turbo"},
            {"glm-5", "GLM-5"},
            {"DeepSeek-V4-Pro", "DeepSeek V4 Pro"},
            {"DeepSeek-V4-Flash", "DeepSeek V4 Flash"},
            {"kimi-k3", "Kimi K3"},
            {"kimi-k2.7-code", "Kimi K2.7 Code"},
            {"kimi-k2.6", "Kimi K2.6"},
            {"minimax-m3", "MiniMax M3"},
            {"qwen-3.7-plus", "Qwen 3.7 Plus"},
            {"sagitta", "Sagitta"},
            {"aquila", "Aquila"},
    };

    /**
     * 企业版内置模型表（2026-12-03 实测）：
     * 企业租户的 batch_get_detail_param 返回<b>空</b>——模型名直传，不走目录下发。
     * 表名取自企业登录的 Trae 桌面端 model_list_map（solo_agent 通道，TenantID 439036672）。
     * 实测 glm-5.3 可通（真实上游 ep-…）；个人目录的 Doubao 大驼峰名在租户侧 4001，
     * 故保留桌面端记录的原名形态（如 doubao-seed-2.1-pro 小写），接入失败的管理员可
     * 用 models/refresh 重试或反馈修正表。
     */
    private static final String[][] ENTERPRISE_FALLBACK = {
            {"glm-5.3", "GLM-5.3"},
            {"glm-5.3-flash", "GLM-5.3-Flash"},
            {"glm-5.3-flashx", "GLM-5.3-FlashX"},
            {"Doubao-Seed-Evolving", "Doubao-Seed-Evolving"},
            {"doubao-seed-2.1-pro", "Doubao Seed 2.1 Pro"},
            {"doubao-seed-2.1-turbo", "Doubao Seed 2.1 Turbo"},
            {"Doubao_1_6", "Doubao-Seed-Code"},
            {"kimi-k3.1-pro", "Kimi K3.1 Pro"},
            {"kimi-k2.8-preview", "Kimi K2.8 Preview"},
            {"kimi-k2.7-code", "Kimi K2.7 Code"},
            {"kimi-k2.6", "Kimi K2.6"},
            {"DeepSeek-V4.1-Flash-1017", "DeepSeek V4.1 Flash"},
            {"DeepSeek-V4-Pro-Official", "DeepSeek V4 Pro 正式版"},
            {"minimax-m3", "MiniMax M3"},
            {"sagitta", "Sagitta"},
            {"aquila", "Aquila"},
            {"custom_gemini-3", "Gemini 3.1 Pro Preview"},
    };

    public static TraeCatalog fallback() {
        List<ModelInfo> out = new ArrayList<>();
        for (String[] row : FALLBACK) {
            ModelInfo m = new ModelInfo();
            m.id = row[0];
            m.name = row[1];
            m.channel = "solo_work_lite";
            m.contextWindow = 200_000L;
            m.maxOutputTokens = 32_000L;
            out.add(m);
        }
        return new TraeCatalog(out, "fallback");
    }

    /** 企业版目录：live 拉取为空时用企业内置表（channel=solo_agent，实测可通） */
    public static TraeCatalog enterpriseFallback() {
        List<ModelInfo> out = new ArrayList<>();
        for (String[] row : ENTERPRISE_FALLBACK) {
            ModelInfo m = new ModelInfo();
            m.id = row[0];
            m.name = row[1];
            m.channel = "solo_agent";
            m.contextWindow = 200_000L;
            m.maxOutputTokens = 32_000L;
            out.add(m);
        }
        return new TraeCatalog(out, "enterprise-fallback");
    }

    /* ==================== ModelCatalog ==================== */

    @Override
    public List<String> ids() {
        List<String> out = new ArrayList<>();
        for (ModelInfo m : models) out.add(PREFIX + m.id);
        return out;
    }

    @Override
    public List<String> freeIds() {
        return new ArrayList<>();   // 企业版无免费模型（见类注释）
    }

    @Override
    public String match(String requested) {
        if (requested == null) return null;
        ModelInfo m = byId(requested);
        return m == null ? null : PREFIX + m.id;
    }

    @Override
    public String source() {
        return source;
    }

    /* ==================== helpers ==================== */

    static String stripPrefix(String id) {
        return id != null && id.startsWith(PREFIX) ? id.substring(PREFIX.length()) : id;
    }

    private static int rankOf(String channel) {
        if (channel == null) return -1;
        for (int i = 0; i < CHANNELS.length; i++) {
            if (CHANNELS[i].equals(channel)) return i;
        }
        return -1;
    }

    private static long firstPositive(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.get(k);
            if (v instanceof Number) {
                long l = ((Number) v).longValue();
                if (l > 0) return l;
            } else if (v instanceof String && ((String) v).matches("\\d+")) {
                long l = Long.parseLong((String) v);
                if (l > 0) return l;
            }
        }
        return 0;
    }

    private static Boolean bool(JSONObject o, String... keys) {
        for (String k : keys) {
            Object v = o.get(k);
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof Number) return ((Number) v).intValue() != 0;
            if (v instanceof String) {
                String s = (String) v;
                if ("true".equalsIgnoreCase(s) || "1".equals(s)) return true;
                if ("false".equalsIgnoreCase(s) || "0".equals(s)) return false;
            }
        }
        return null;
    }

    private static String str(JSONObject o, String... keys) {
        for (String k : keys) {
            String v = o.getString(k);
            if (v != null && !v.trim().isEmpty()) return v.trim();
        }
        return "";
    }

    private static String orDefault(String v, String fallback) {
        return v == null || v.isEmpty() ? fallback : v;
    }
}
