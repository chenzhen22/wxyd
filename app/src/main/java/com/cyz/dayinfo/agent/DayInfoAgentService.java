package com.cyz.dayinfo.agent;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyz.pojo.DayInfo;
import com.cyz.service.DayInfoService;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.Resource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 金融日报内置智能体：以「工具调用（tool-use）循环」驱动模型自主检索、整理并发布日报。
 * <p>
 * 与原 Python 方案（aiAgent/agent.py）等价，但内聚到本工程：
 * <ul>
 *   <li>模型调用走内置模型网关 {@code POST /openai/v1/chat/completions}（OpenAI 协议，function calling
 *       端到端透传），无需外部 GLM Key；</li>
 *   <li>数据源沿用招标网直抓（{@link DayInfoAgentTools#tenderSearch}）+ 网页检索
 *       （{@link DayInfoAgentTools#webSearch}）；可选地透传上游服务端联网检索（{@code enable-ai-search}）；</li>
 *   <li>发布不再走 SM2/SM4 加密回推，而是同进程直接写库（{@link DayInfoService#ingest}），
 *       由既有订阅提醒任务在推送窗口内通知订阅者。</li>
 * </ul>
 * 运行方式：{@link #scheduledTrigger()}（默认每天 08:00）或管理员手动 {@link #trigger(boolean)}。
 * 同一时刻只允许一轮运行（{@link #running} 互斥）。
 */
@Service
@Slf4j
public class DayInfoAgentService {

    /** 金融日报任务规范（移植自 aiAgent/profiles.py 的 FINANCE_TASK_PROMPT，工作流按内置管线改写） */
    private static final String TASK_PROMPT =
            "1. 准备：先 read_memory 读执行记忆——其中「已确认事实存档」「竞对价格锚点」「报过即不再作主条目」"
            + "是本次的增量与去重基线。\n"
            + "2. 数据获取（【必须】用本地函数工具 tender_search 作为硬数据源，它直抓招投标站点并返回带发布日期的"
            + "真实公告）：\n"
            + "   a. 批量检索关键词：[\"易诚互动\", \"江苏农商联合银行\", \"手机银行 招标\", \"企业网银 招标\", \"开放银行\", "
            + "\"渠道中台\", \"银行 信创\", \"银行 大模型\"]，days=7；可按需增减机构名。\n"
            + "   b. 对 items 中 match=title 的条目逐条采信；match=mentions 仅为正文提及，须结合标题判断是否与目标"
            + "银行/易诚互动相关，不相关则丢弃。\n"
            + "   c. search_web 仅用于补充新闻类背景（如易诚互动人事、荣誉、产品、合作），它只返回标题+链接、相关性不稳；"
            + "其 ok=false 只代表「网页检索不可用」，【严禁】据此判定本期无新增。\n"
            + "3. 检索口径：国内银行（国有大行、股份制、城商行、农商行、农信联社）近 7 天招标与中标公告，重点领域："
            + "移动银行、企业网银、开放银行、渠道中台、银行信创改造、AI 金融应用；另查「易诚互动」近 7 天中标、合作、"
            + "产品、人事动态。\n"
            + "4. 整理成金融日报 markdown，【严格按以下结构与 WorkBuddy 客户端版对齐】：\n"
            + "   `# 金融日报 YYYY-MM-DD`\n"
            + "   然后 `**本期判断：**` 一段，主线 2~4 条（用 ①②③ 编号），【必须与数据获取结果一致】——tender_search "
            + "ok=true 且 items 非空 → 按真实公告写；ok=true 但 items 为空 → 写「窗口内未检索到相关新增公告」；ok=false"
            + "（抓取失败）→ 必须写明「本期检索不可用，以下为既有基线延续」并列出失败原因；【严禁】把「抓不到」写成"
            + "「无全新重大招标/中标公示」。\n"
            + "   `## 一、国内银行：新增公告（窗口内，可直接采信）`，下含四个 `###` 子分区（无命中的子分区写「无命中」"
            + "即可）：`### 移动银行 / 企业网银 / 渠道运营`、`### 开放银行 / 渠道中台 / API 与数据安全`、"
            + "`### AI 金融应用 / 算力`、`### 信创改造 / 基础设施`；每个子分区用 markdown 表格，表头固定 "
            + "`| 日期 | 公告 | 类型 |` 与 `|---|---|---|`，行内写「MM-DD ｜ **<机构> <标题>**：<要点/金额> ｜ "
            + "中标（官网原文）/ 候选公示 / 招标 / 存量确认」；四类表格之后接一行 `**解读：**`（2~3 条解读）。\n"
            + "   `## 二、国内银行：项目进展跟踪（基线延续）`：用 `- **<项目名>：** ...` 列出（来自记忆基线、本期无"
            + "新结果仍需跟踪的项目），并含 `**无新结果：**`、`**节点提醒：**`（关键开标/文件截止日期）、"
            + "`**新增价格锚点：**` 三项。\n"
            + "   `## 三、易诚互动（本期：<一句话结论>）`：含 `**官方原文确认：**`、`**需澄清的「新」公告：**`（第三方"
            + "平台旧公告重发须标注不计入本期）、`**待验证 / 存量：**`、`**新闻 / 产品 / 人事：**` 四个加粗小节。\n"
            + "   `## 四、行业观察`：编号列表 3~5 条（行业趋势与风险提示）。\n"
            + "   末尾固定信息来源行：`（信息来源：<渠道列表>；金额与日期以公告原文为准，候选报价不等于最终成交额，"
            + "第三方平台收录与周报口径条目已标注待核。）`。\n"
            + "   金额/候选排名：能从公告或检索渠道取到就写，取不到就如实不写（【严禁编造金额】）。\n"
            + "   简洁版格式：以 `# 金融日报 YYYY-MM-DD（简洁版）` 开头，下分 `**国内银行**`、`**易诚互动**` 两个加粗"
            + "分区，逐条以 `- ` 列出（每区 3~6 条、合计约 200 字，不得写成整段）。\n"
            + "5. 用 publish_report 发布（直接入库，订阅提醒会自动推送）：传 date(YYYY-MM-DD)、title、full_md、brief_md。"
            + "发布成功即完成，不要对同一内容重复发布；如需修订可再次调用覆盖。\n"
            + "6. 完成后 write_memory 记录本次执行要点（日期、tender_search 关键词与命中条数、新增公告标题+日期、"
            + "价格锚点、发布结果），供下次增量去重。";

    /** 工具声明（OpenAI function 规格）；模型据此决定可用动作 */
    private static final String TOOL_SCHEMAS_JSON = "["
            + "{\"type\":\"function\",\"function\":{\"name\":\"read_memory\","
            + "\"description\":\"读取跨次运行的执行记忆（规范、模板、踩坑经验）\","
            + "\"parameters\":{\"type\":\"object\",\"properties\":{},\"required\":[]}}},"
            + "{\"type\":\"function\",\"function\":{\"name\":\"write_memory\","
            + "\"description\":\"追加本次执行记录到记忆文件，供下次增量检索\","
            + "\"parameters\":{\"type\":\"object\",\"properties\":{"
            + "\"content\":{\"type\":\"string\",\"description\":\"本次执行要点：日期、关键词与命中条数、新增公告标题+日期、发布结果\""
            + "}},\"required\":[\"content\"]}}},"
            + "{\"type\":\"function\",\"function\":{\"name\":\"tender_search\","
            + "\"description\":\"直抓招标网站内搜索（s.zhaobiao.cn），返回带发布日期、地区、频道（招标/采购/中标）的公告条目。"
            + "已按银行/金融相关词过滤噪声；关键词做精确短语匹配，match=title 为标题命中、match=mentions 为正文提及（需复核）。\","
            + "\"parameters\":{\"type\":\"object\",\"properties\":{"
            + "\"keywords\":{\"type\":\"array\",\"items\":{\"type\":\"string\"},"
            + "\"description\":\"关键词列表，如 [\\\"易诚互动\\\",\\\"江苏农商联合银行\\\",\\\"手机银行 招标\\\"]；建议用机构全名，避免宽泛词\"},"
            + "\"days\":{\"type\":\"integer\",\"description\":\"回溯天数，默认 7\"}"
            + "},\"required\":[\"keywords\"]}}},"
            + "{\"type\":\"function\",\"function\":{\"name\":\"search_web\","
            + "\"description\":\"通用网页检索（并发聚合 Bing 网页/RSS、搜狗、Mojeek、DuckDuckGo 等多源，按 URL 去重），"
            + "返回标题+链接列表，用于补充新闻与背景细节；每条含 hit 标记表示标题命中查询词，sources 列出各源可用情况\","
            + "\"parameters\":{\"type\":\"object\",\"properties\":{"
            + "\"query\":{\"type\":\"string\",\"description\":\"检索关键词，支持中英文\"},"
            + "\"max_results\":{\"type\":\"integer\",\"description\":\"返回条数，默认 8，最大 15\"}"
            + "},\"required\":[\"query\"]}}},"
            + "{\"type\":\"function\",\"function\":{\"name\":\"publish_report\","
            + "\"description\":\"发布日报：直接入库为当日金融日报，订阅者随后收到提醒（同日覆盖更新）。成功即完成，勿重复发布相同内容。\","
            + "\"parameters\":{\"type\":\"object\",\"properties\":{"
            + "\"date\":{\"type\":\"string\",\"description\":\"YYYY-MM-DD，缺省今天\"},"
            + "\"title\":{\"type\":\"string\",\"description\":\"标题，缺省「金融日报 YYYY-MM-DD」\"},"
            + "\"full_md\":{\"type\":\"string\",\"description\":\"完整版 markdown 全文\"},"
            + "\"brief_md\":{\"type\":\"string\",\"description\":\"简洁版（约200字，逐条 `- ` 列表，无总标头）\"}"
            + "},\"required\":[\"full_md\",\"brief_md\"]}}}"
            + "]";

    @Value("${wxyd.dayinfo.agent.enabled:false}")
    private boolean enabled;

    /** 模型网关地址；留空则自动用 http://127.0.0.1:{server.port}{context-path} */
    @Value("${wxyd.dayinfo.agent.gateway-url:}")
    private String gatewayUrl;

    /** 模型网关内部 Key（须为管理员属主，方可长期有效、不受每日停用影响） */
    @Value("${wxyd.dayinfo.agent.gateway-key:}")
    private String gatewayKey;

    /** 指定模型；留空则跟随网关 Key 的系统默认（推荐免费模型） */
    @Value("${wxyd.dayinfo.agent.model:}")
    private String model;

    @Value("${wxyd.dayinfo.agent.max-turns:24}")
    private int maxTurns;

    @Value("${wxyd.dayinfo.agent.timeout-sec:180}")
    private int timeoutSec;

    @Value("${wxyd.dayinfo.agent.memory-file:data/dayinfo-agent/memory.md}")
    private String memoryFile;

    @Value("${wxyd.dayinfo.agent.report-dir:data/dayinfo-agent/reports}")
    private String reportDir;

    /** tender_search 默认回溯天数（提示词里体现为 days=7） */
    @Value("${wxyd.dayinfo.agent.search-days:7}")
    private int searchDays;

    /**
     * 是否向上游透传服务端联网检索工具（web_search）。
     * 依赖上游支持，默认关闭；开启后作为新闻背景补充（招标网直抓仍是硬数据源）。
     */
    @Value("${wxyd.dayinfo.agent.enable-ai-search:false}")
    private boolean enableAiSearch;

    @Value("${server.port:8090}")
    private int serverPort;

    @Value("${server.servlet.context-path:}")
    private String contextPath;

    @Resource
    private DayInfoService dayInfoService;

    @Resource
    private DayInfoAgentTools tools;

    private OkHttpClient gatewayClient;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "dayinfo-agent");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean running = new AtomicBoolean(false);

    /* ---------------- 运行状态（供管理端查看） ---------------- */
    private volatile String lastRunTime = "";
    private volatile boolean lastOk;
    private volatile String lastMessage = "尚未运行";
    private volatile String lastReportDate;
    private volatile long lastDurationMs;

    @PostConstruct
    void init() {
        gatewayClient = new OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(timeoutSec, TimeUnit.SECONDS)
                .callTimeout(timeoutSec + 15L, TimeUnit.SECONDS)
                .build();
    }

    /* ==================== 触发 ==================== */

    /** 定时触发（默认每天 08:00；cron 可通过 wxyd.dayinfo.agent.cron 覆盖） */
    @Scheduled(cron = "${wxyd.dayinfo.agent.cron:0 0 8 * * ?}")
    public void scheduledTrigger() {
        if (enabled) {
            trigger(false);
        }
    }

    /**
     * 触发一次运行（异步，立即返回）。定时与管理端手动均走此入口，保证互斥。
     *
     * @return 人类可读的触发结果
     */
    public String trigger(boolean manual) {
        if (!enabled) {
            return "未启用（wxyd.dayinfo.agent.enabled=false）";
        }
        if (gatewayKey == null || gatewayKey.trim().isEmpty()) {
            return "未配置网关 Key（wxyd.dayinfo.agent.gateway-key）";
        }
        if (!running.compareAndSet(false, true)) {
            return "上一轮仍在运行，忽略本次触发";
        }
        executor.execute(() -> {
            try {
                generate(manual);
            } catch (Exception e) {
                lastOk = false;
                lastMessage = "运行异常：" + e.getMessage();
                log.error("[DAYINFO-AGENT] 运行异常", e);
            } finally {
                running.set(false);
            }
        });
        return "已启动（后台执行，稍后在状态中查看结果）";
    }

    public JSONObject status() {
        JSONObject o = new JSONObject();
        o.put("enabled", enabled);
        o.put("running", running.get());
        o.put("keyConfigured", gatewayKey != null && !gatewayKey.trim().isEmpty());
        o.put("model", model == null || model.trim().isEmpty() ? "(跟随网关默认)" : model.trim());
        o.put("aiSearch", enableAiSearch);
        o.put("lastRunTime", lastRunTime);
        o.put("lastOk", lastOk);
        o.put("lastMessage", lastMessage);
        o.put("lastReportDate", lastReportDate);
        o.put("lastDurationMs", lastDurationMs);
        return o;
    }

    /* ==================== 主循环 ==================== */

    private void generate(boolean manual) {
        long start = System.currentTimeMillis();
        lastRunTime = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        lastOk = false;
        lastMessage = "运行中";
        log.info("[DAYINFO-AGENT] 开始运行（{}）model={} aiSearch={}",
                manual ? "手动" : "定时", model, enableAiSearch);
        try {
            List<JSONObject> messages = new ArrayList<>();
            messages.add(msg("system", systemPrompt()));
            messages.add(msg("user", "请执行今日金融日报全流程。"));
            JSONArray toolSchemas = JSON.parseArray(TOOL_SCHEMAS_JSON);
            if (enableAiSearch) {
                // 服务端联网检索：非 function 工具，经网关透传给上游（上游不支持则被忽略）
                JSONObject ws = new JSONObject();
                ws.put("type", "web_search");
                JSONObject cfg = new JSONObject();
                cfg.put("enable", true);
                ws.put("web_search", cfg);
                toolSchemas.add(ws);
            }

            String finalContent = null;
            int turn = 0;
            for (; turn < maxTurns; turn++) {
                JSONObject resp = chat(messages, toolSchemas);
                JSONObject message = resp.getJSONArray("choices").getJSONObject(0).getJSONObject("message");
                // 归一化 assistant 消息再回灌（不依赖上游是否带 role 字段）
                JSONObject assistant = new JSONObject();
                assistant.put("role", "assistant");
                assistant.put("content", message.getString("content"));
                JSONArray calls = message.getJSONArray("tool_calls");
                if (calls != null && !calls.isEmpty()) {
                    assistant.put("tool_calls", calls);
                }
                messages.add(assistant);

                if (calls == null || calls.isEmpty()) {
                    finalContent = message.getString("content");
                    break;
                }
                for (int i = 0; i < calls.size(); i++) {
                    handleToolCall(calls.getJSONObject(i), messages);
                }
            }
            if (finalContent == null && turn >= maxTurns) {
                throw new IllegalStateException("超过 max-turns=" + maxTurns + " 仍未完成");
            }
            lastOk = true;
            lastMessage = "完成（" + turn + " 轮），日报日期 " + (lastReportDate == null ? "?" : lastReportDate);
            log.info("[DAYINFO-AGENT] 运行完成：{}", lastMessage);
        } catch (Exception e) {
            lastOk = false;
            lastMessage = "失败：" + e.getMessage();
            log.error("[DAYINFO-AGENT] 运行失败", e);
        } finally {
            lastDurationMs = System.currentTimeMillis() - start;
        }
    }

    /** 调用内置模型网关（OpenAI 协议，非流式） */
    private JSONObject chat(List<JSONObject> messages, JSONArray toolSchemas) {
        JSONObject body = new JSONObject();
        if (model != null && !model.trim().isEmpty()) {
            body.put("model", model.trim());
        }
        body.put("messages", messages);
        body.put("tools", toolSchemas);
        body.put("tool_choice", "auto");
        body.put("stream", false);
        Request req = new Request.Builder()
                .url(gatewayChatUrl())
                .header("Authorization", "Bearer " + gatewayKey.trim())
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), body.toJSONString()))
                .build();
        try (Response resp = gatewayClient.newCall(req).execute()) {
            String text = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) {
                throw new IllegalStateException("模型网关 HTTP " + resp.code() + "：" + truncate(text, 400));
            }
            JSONObject json = JSON.parseObject(text);
            if (json == null || json.getJSONArray("choices") == null || json.getJSONArray("choices").isEmpty()) {
                throw new IllegalStateException("模型网关响应缺少 choices：" + truncate(text, 400));
            }
            return json;
        } catch (IOException e) {
            throw new IllegalStateException("调用模型网关失败：" + e.getMessage(), e);
        }
    }

    private void handleToolCall(JSONObject call, List<JSONObject> messages) {
        String id = call.getString("id");
        JSONObject fn = call.getJSONObject("function");
        String rawArgs = fn == null ? "" : fn.getString("arguments");
        JSONObject args;
        try {
            args = rawArgs == null || rawArgs.trim().isEmpty() ? new JSONObject() : JSON.parseObject(rawArgs);
            if (args == null) {
                args = new JSONObject();
            }
        } catch (Exception e) {
            args = new JSONObject();
            args.put("_parse_error", truncate(rawArgs, 200));
        }
        String name = resolveToolName(fn == null ? null : fn.getString("name"), args);
        args.remove("tool_name"); // 辅助字段，不传给真实工具

        JSONObject result;
        try {
            result = dispatch(name, args);
        } catch (Exception e) {
            result = new JSONObject();
            result.put("ok", false);
            result.put("error", name + " 执行异常：" + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : ": " + e.getMessage()));
            result.put("hint", "检查参数是否完整；可省略的参数留空即可");
        }
        log.info("[DAYINFO-AGENT] tool={} args={}", name, truncate(args.toJSONString(), 160));

        JSONObject toolMsg = new JSONObject();
        toolMsg.put("role", "tool");
        toolMsg.put("tool_call_id", id);
        toolMsg.put("content", truncate(result.toJSONString(), 8000));
        messages.add(toolMsg);
    }

    /** GLM 可能把 function.name 折叠为字面量 "tool"：优先用 name，其次参数里的 tool_name，再次按参数键推断 */
    private String resolveToolName(String fname, JSONObject args) {
        Set<String> known = toolNames();
        if (fname != null && known.contains(fname)) {
            return fname;
        }
        String reported = args.getString("tool_name");
        if (reported != null && known.contains(reported)) {
            return reported;
        }
        if (args.containsKey("full_md")) {
            return "publish_report";
        }
        if (args.containsKey("keywords")) {
            return "tender_search";
        }
        if (args.containsKey("query")) {
            return "search_web";
        }
        if (args.containsKey("content")) {
            return "write_memory";
        }
        return fname == null ? "unknown" : fname;
    }

    private JSONObject dispatch(String name, JSONObject args) {
        switch (name) {
            case "read_memory":
                return readMemory();
            case "write_memory":
                return writeMemory(args.getString("content"));
            case "tender_search":
                return tools.tenderSearch(args.get("keywords"),
                        args.getInteger("days") == null ? searchDays : args.getInteger("days"));
            case "search_web":
                return tools.webSearch(args.getString("query"), args.getInteger("max_results"));
            case "publish_report":
                return publishReport(args);
            default: {
                JSONObject o = new JSONObject();
                o.put("ok", false);
                o.put("error", "unknown tool: " + name);
                JSONArray avail = new JSONArray();
                avail.addAll(toolNames());
                o.put("available", avail);
                o.put("hint", "请在参数中加入 tool_name 字段标明工具名后重试");
                return o;
            }
        }
    }

    /* ==================== 工具实现 ==================== */

    private JSONObject readMemory() {
        JSONObject o = new JSONObject();
        o.put("content", readMemoryText());
        return o;
    }

    private JSONObject writeMemory(String content) {
        JSONObject o = new JSONObject();
        try {
            Path p = Paths.get(memoryFile);
            if (p.getParent() != null) {
                Files.createDirectories(p.getParent());
            }
            String block = "\n\n## " + LocalDate.now() + "\n" + (content == null ? "" : content.trim()) + "\n";
            Files.write(p, block.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            o.put("ok", true);
            o.put("path", p.toString());
        } catch (Exception e) {
            o.put("ok", false);
            o.put("error", "写记忆失败：" + e.getMessage());
        }
        return o;
    }

    /** 发布日报：同进程直接入库（不加密回推），并留档到磁盘便于排查 */
    private JSONObject publishReport(JSONObject args) {
        JSONObject out = new JSONObject();
        String date = str(args.getString("date"));
        if (date.isEmpty()) {
            date = LocalDate.now().toString();
        }
        String title = str(args.getString("title"));
        if (title.isEmpty()) {
            title = "金融日报 " + date;
        }
        String fullMd = args.getString("full_md");
        String briefMd = args.getString("brief_md");
        if (fullMd == null || fullMd.trim().isEmpty()) {
            out.put("ok", false);
            out.put("error", "full_md 不能为空，需传入完整版 markdown 正文");
            return out;
        }
        try {
            DayInfo saved = dayInfoService.ingest("finance", date, title, fullMd, briefMd);
            saveReportFiles(date, fullMd, briefMd);
            lastReportDate = date;
            out.put("ok", true);
            out.put("id", saved == null ? null : saved.getId());
            out.put("date", date);
            out.put("note", "已入库；订阅者将在 8-22 点推送窗口内收到提醒（同日重复发布按最新覆盖）");
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", "入库失败：" + e.getMessage());
        }
        return out;
    }

    /** 落盘留档（尽力而为，失败仅记日志） */
    private void saveReportFiles(String date, String fullMd, String briefMd) {
        try {
            Path dir = Paths.get(reportDir);
            Files.createDirectories(dir);
            Files.write(dir.resolve("金融日报_" + date + ".md"), fullMd.getBytes(StandardCharsets.UTF_8));
            if (briefMd != null && !briefMd.trim().isEmpty()) {
                Files.write(dir.resolve("金融日报_" + date + "_简洁版.md"), briefMd.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception e) {
            log.warn("[DAYINFO-AGENT] 报告留档失败：{}", e.getMessage());
        }
    }

    /* ==================== 提示词 / 工具清单 ==================== */

    private String systemPrompt() {
        String today = LocalDate.now().toString();
        StringBuilder sb = new StringBuilder();
        sb.append("你是金融日报自动化智能体。以下是历史执行记忆，务必遵循其中的规范与经验：\n\n")
                .append(readMemoryText()).append("\n\n")
                .append("任务规范：\n").append(TASK_PROMPT).append("\n\n");
        if (enableAiSearch) {
            sb.append("【实时检索】本环境已启用服务端联网检索能力 web_search，获取实时新闻"
                    + "（人事、荣誉、产品发布）时必须优先使用它；它不在下面的函数工具列表里，可直接发起检索并据此作答。\n\n");
        }
        sb.append("【工具调用协议】调用任何函数工具时，参数对象里必须额外携带字符串字段 \"tool_name\"，"
                + "值为你要调用的工具名（可用函数工具：read_memory, write_memory, tender_search, search_web, publish_report）。"
                + "若某次返回 unknown tool 错误，请核对 tool_name 后重试，不要因此判定检索能力不可用。\n\n")
                .append("【记忆纪律】write_memory 只记录正式执行要点（日期、数据源、结果）；"
                        + "严禁写入测试、占位、探索性条目，严禁对同一次调用重复写多条相同记录。\n\n")
                .append("【当前日期】今天是 ").append(today).append("。所有日期字段（date、标题）一律用 ")
                .append(today).append("，禁止自行编造或推断其他日期。");
        return sb.toString();
    }

    private Set<String> toolNames() {
        Set<String> names = new HashSet<>();
        JSONArray arr = JSON.parseArray(TOOL_SCHEMAS_JSON);
        for (int i = 0; i < arr.size(); i++) {
            JSONObject f = arr.getJSONObject(i).getJSONObject("function");
            if (f != null && f.getString("name") != null) {
                names.add(f.getString("name"));
            }
        }
        return names;
    }

    /* ==================== 辅助 ==================== */

    private String readMemoryText() {
        try {
            return new String(Files.readAllBytes(Paths.get(memoryFile)), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "(记忆为空，首次执行)";
        }
    }

    private String gatewayChatUrl() {
        String base = gatewayUrl == null ? "" : gatewayUrl.trim();
        if (base.isEmpty()) {
            base = "http://127.0.0.1:" + serverPort + (contextPath == null ? "" : contextPath.trim());
        }
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + "/openai/v1/chat/completions";
    }

    private static JSONObject msg(String role, String content) {
        JSONObject o = new JSONObject();
        o.put("role", role);
        o.put("content", content);
        return o;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    private static String str(String s) {
        return s == null ? "" : s.trim();
    }
}
