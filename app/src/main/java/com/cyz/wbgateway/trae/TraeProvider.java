package com.cyz.wbgateway.trae;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.cyz.wbgateway.WbUpstreamException;
import com.cyz.wbgateway.provider.ModelCatalog;
import com.cyz.wbgateway.provider.UpstreamProvider;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * TRAE（企业版）适配器：单账号手动凭据 + SOLO 协议。
 * 模型 id 统一前缀 trae:，与 WorkBuddy/Qoder 目录并存互不冲突。
 * <p>
 * open() 候选链内推进：401/403 先刷新凭据重试一次（防风暴）；hard_credit/soft_rate
 * 换下一候选；session_dead/not_found 直接抛给网关换 provider；prefetch 首帧把
 * error 事件在 open 阶段就分类抛出（网关未写响应头即可换路由）。
 */
@Component
@Order(30)
@Slf4j
public class TraeProvider implements UpstreamProvider {

    private static final String CHAT_PATH = "/api/agent/v3/llm_utils_chat";
    private static final String MODELS_PATH = "/api/ide/v1/batch_get_detail_param";
    private static final long MAX_COMPLETION_TOKENS = 64_000L;
    private static final long MAX_MODE_CONTEXT = 1_000_000L;
    private static final long MAX_MODE_PROMPT = 936_000L;
    private static final long MAX_MODE_OUTPUT = 64_000L;

    @Autowired
    private TraeClient client;

    /** 个人版槽位开关（默认开启；无个人凭据时自动跳过） */
    @Value("${wxyd.trae.personal.enabled:true}")
    private boolean personalEnabled;

    /** 最近一次目录构建来源（personal-live / enterprise-live / enterprise-fallback） */
    private volatile String catalogSourceLabel = "empty";

    private volatile TraeCatalog cachedCatalog;
    private volatile long catalogAt;

    boolean isPersonalEnabled() {
        return personalEnabled;
    }

    @Override
    public String id() {
        return "trae-cn";
    }

    @Override
    public String displayName() {
        return "TRAE";
    }

    @Override
    public String modelPrefix() {
        return TraeCatalog.PREFIX;
    }

    /** 目录：live 10min + 空结果也缓存 30s（否则每次列模型都打 HTTP）；失败退兜底表。
     *  双槽单选：先个人槽 live，凭据无效/拉空则企业槽 live，绝不合并两槽目录；仍空退兜底表。 */
    @Override
    public ModelCatalog catalog() {
        TraeCatalog cat = cachedCatalog;
        if (cat != null) {
            long ttl = cat.getModels().isEmpty() ? 30_000L : 10 * 60_000L;
            if (System.currentTimeMillis() - catalogAt < ttl) return cat;
        }
        TraeCatalog fresh = TraeCatalog.empty();
        catalogSourceLabel = "empty";
        // 个人槽优先：凭据存在且 token 非空才尝试，失败/拉空静默落到企业槽
        if (personalEnabled) {
            TraeCredentialStore.Credential pcred = slotCredentialOrNull(TraeClient.Slot.PERSONAL);
            if (pcred != null && !pcred.accessToken.isEmpty()) {
                fresh = pullCatalog(pcred);
                if (!fresh.getModels().isEmpty()) catalogSourceLabel = "personal-live";
            }
        }
        // 企业槽：个人槽没拿到目录才用
        if (fresh.getModels().isEmpty()) {
            TraeCredentialStore.Credential cred = slotCredentialOrNull(TraeClient.Slot.ENTERPRISE);
            if (cred != null && !cred.accessToken.isEmpty()) {
                fresh = pullCatalog(cred);
                if (!fresh.getModels().isEmpty()) catalogSourceLabel = "enterprise-live";
            }
        }
        if (fresh.getModels().isEmpty()) {
            fresh = TraeCatalog.enterpriseFallback();
            catalogSourceLabel = "enterprise-fallback";
        }
        cachedCatalog = fresh;
        catalogAt = System.currentTimeMillis();
        return fresh;
    }

    /** 用指定槽位凭据拉一次 live 目录（请求构造不变，抽出来复用） */
    private TraeCatalog pullCatalog(TraeCredentialStore.Credential cred) {
        try {
            JSONObject req = new JSONObject();
            JSONArray functions = new JSONArray();
            for (String ch : TraeCatalog.CHANNELS) functions.add(ch);
            // batch_get_detail_param 请求 functions 集合照 xdpool fetchModelsUncached
            req.put("functions", functions);
            req.put("agent_type", "");
            JSONObject cur = new JSONObject();
            cur.put("config_name", "");
            cur.put("is_custom_model", false);
            req.put("current_config_info", cur);
            req.put("mode_type", 0);
            req.put("access_type", 0);
            req.put("ab_force_vids", "");
            req.put("ab_autotest_advanced_mode", 0);
            req.put("show_custom_model", true);
            Request request = new Request.Builder()
                    .url(TraeClient.AGENT_HOST + MODELS_PATH)
                    .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"),
                            req.toJSONString()))
                    .build();
            for (Map.Entry<String, String> h : TraeClient.soloHeaders(cred, false).entrySet()) {
                request = request.newBuilder().header(h.getKey(), h.getValue()).build();
            }
            try (Response resp = client.http.newCall(request).execute()) {
                String text = resp.body() == null ? "" : resp.body().string();
                if (resp.code() >= 200 && resp.code() < 300 && !text.isEmpty()) {
                    return TraeCatalog.parse(JSON.parseObject(text));
                }
                log.warn("[TRAE] 模型目录拉取失败：HTTP {}", resp.code());
            }
        } catch (Exception e) {
            log.warn("[TRAE] 模型目录拉取异常：{}", e.getMessage());
        }
        return TraeCatalog.empty();
    }

    /** 手动刷新目录（管理端点用） */
    public void refreshCatalog() {
        cachedCatalog = null;
        catalog();
    }

    @Override
    public String defaultModel() {
        TraeCatalog cat = (TraeCatalog) catalog();
        for (String id : cat.ids()) {
            if (id.toLowerCase().contains("glm")) return id;
        }
        List<String> ids = cat.ids();
        return ids.isEmpty() ? "" : ids.get(0);
    }

    @Override
    public int usableAccountCount() {
        TraeCredentialStore.Credential c = null;
        try {
            c = client.credential();
        } catch (Exception ignore) {
        }
        int n = (c == null || client.refreshTokenDead()) ? 0 : 1;
        // 个人槽计入池（双槽热备可见性）；个人槽凭据异常不影响企业槽计数
        if (isPersonalActive()) n += 1;
        return n;
    }

    /** 个人槽凭据存在且未死标志（异常归 false） */
    private boolean isPersonalActive() {
        try {
            return client.personalEnabledFlag() && client.credential(TraeClient.Slot.PERSONAL) != null
                    && !client.refreshTokenDead(TraeClient.Slot.PERSONAL);
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public long remainingCredits() {
        long[] u = client.usage();
        return u[0];
    }

    @Override
    public long creditsExpireAtMs() {
        return Long.MAX_VALUE;  // 企业资源包到期时间未取，未知=最晚
    }

    @Override
    public List<Map<String, Object>> accountRows() {
        List<Map<String, Object>> rows = new ArrayList<>();
        TraeCredentialStore.Credential c = null;
        try {
            c = client.credential();
        } catch (Exception ignore) {
        }
        if (c != null) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", id());
            row.put("label", "TRAE 企业版 · " + (c.nickname.isEmpty() ? c.uid : c.nickname));
            row.put("source", "manual");
            row.put("domain", "");
            long[] u = client.usage();
            row.put("credits", u[0] >= 0 ? u[0] : null);
            row.put("creditsError", u[0] < 0 ? "不限/额度未知" : null);
            row.put("expiresAtMs", c.expiresAtMs);
            if (client.refreshTokenDead()) row.put("credentialDeadUntilMs", 1L);
            rows.add(row);
        }
        // 个人槽行（2026-12-25 起）：额度走个人版 ide_user_ent_usage
        if (isPersonalActive()) {
            try {
                TraeCredentialStore.Credential pc = client.credential(TraeClient.Slot.PERSONAL);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", id() + "-personal");
                row.put("label", "TRAE 个人版 · " + (pc.nickname.isEmpty() ? pc.uid : pc.nickname));
                row.put("source", "storage-extract");
                row.put("domain", "");
                row.put("credits", client.personalCredits());
                row.put("expiresAtMs", pc.expiresAtMs);
                rows.add(row);
            } catch (Exception ignore) {
            }
        }
        return rows;
    }

    @Override
    public Map<String, Object> status() {
        Map<String, Object> out = client.status();
        out.put("models", catalog().ids().size());
        out.put("catalogSource", catalogSourceLabel);
        return out;
    }

    @Override
    public ProviderStream open(List<String> chain, String openAiBodyJson, boolean allowModelFallback)
            throws WbUpstreamException {
        if (!client.isEnabled()) {
            throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 503, "TRAE 未启用");
        }
        TraeCatalog cat = (TraeCatalog) catalog();
        // 链里可能是合并目录的展示 id（无前缀，如 glm-5.3）也可能是带前缀的 trae:glm-5.3；
        // 用 byId（内部去前缀）匹配而不是 owns() 过滤——否则无前缀的展示 id 全被拒，
        // TRAE 只能接 trae: 开头的请求，进不了合并目录的候选链。
        List<String> owned = new ArrayList<>();
        for (String id : chain) {
            if (cat.byId(id) != null) owned.add(id);
        }
        if (owned.isEmpty()) {
            throw new WbUpstreamException(WbUpstreamException.KIND_CLIENT, 400, "没有可用的 TRAE 模型");
        }
        JSONObject body;
        try {
            body = JSON.parseObject(openAiBodyJson);
        } catch (Exception e) {
            throw new WbUpstreamException(WbUpstreamException.KIND_CLIENT, 400, "请求体不是合法 JSON");
        }
        List<TraeCatalog.ModelInfo> candidates = new ArrayList<>();
        for (String id : owned) {
            TraeCatalog.ModelInfo info = cat.byId(id);
            if (info != null) candidates.add(info);
        }
        if (candidates.isEmpty()) {
            throw new WbUpstreamException(WbUpstreamException.KIND_NOT_FOUND, 404,
                    "模型不在 TRAE 目录中：" + owned.get(0));
        }
        // 双槽热备：固定企业→个人顺序，个人槽失败绝不回试企业槽
        WbUpstreamException last = null;
        TraeClient.Slot[] slots = {TraeClient.Slot.ENTERPRISE, TraeClient.Slot.PERSONAL};
        for (int s = 0; s < slots.length; s++) {
            TraeClient.Slot slot = slots[s];
            if (slot == TraeClient.Slot.PERSONAL && !personalEnabled) continue;
            if (slotCredentialOrNull(slot) == null) continue;   // 该槽无凭据 → 跳过
            try {
                return openSlot(slot, candidates, body, allowModelFallback);
            } catch (WbUpstreamException e) {
                last = e;
                TraeClient.Slot nextSlot = s < slots.length - 1 ? slots[s + 1] : null;
                boolean hasNext = nextSlot != null
                        && !(nextSlot == TraeClient.Slot.PERSONAL && !personalEnabled)
                        && slotCredentialOrNull(nextSlot) != null;
                if (hasNext && shouldFailover(e)) {
                    log.warn("[TRAE] {} 槽打开失败（{}），降级到下一槽：{}", slot, e.getKind(), e.getMessage());
                    continue;
                }
                throw e;
            }
        }
        throw last == null
                ? new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 401,
                        "登录态失效，请先在管理页粘贴凭据")
                : last;
    }

    /** 读槽位凭据，任何异常归一为 null（槽位探测不抛） */
    private TraeCredentialStore.Credential slotCredentialOrNull(TraeClient.Slot slot) {
        try {
            return client.credential(slot);
        } catch (Exception ignore) {
            return null;
        }
    }

    /**
     * 单槽候选链：与旧 open() 主体一致，仅把凭据来源换成指定槽位。
     * <p>
     * 2026-12-25 起走 <b>agent v3 通道</b>（create_agent_task）：llm_utils_chat 被上游
     * 大面积 4011 拦（双槽均中招，xdpool plugins#2204/#2409），agent task 实测 200
     * （TraeAgentV3 类注释）。带图片的最后一轮 user 消息 task 承载不了（buildTask 返
     * null）→ 回退 llm_utils_chat 旧通道，让它按既有分类走槽间/网关降级。
     */
    private TraeStream openSlot(TraeClient.Slot slot, List<TraeCatalog.ModelInfo> candidates,
                                JSONObject body, boolean allowModelFallback) throws WbUpstreamException {
        WbUpstreamException last = null;
        for (int i = 0; i < candidates.size(); i++) {
            TraeCatalog.ModelInfo info = candidates.get(i);
            TraeStream stream = null;
            try {
                TraeCredentialStore.Credential cred = client.credential(slot);
                if (cred == null) {
                    throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 401,
                            slot == TraeClient.Slot.PERSONAL
                                    ? "个人版未登录，请先在管理页粘贴凭据"
                                    : "登录态失效，请先在管理页粘贴凭据");
                }
                String soloBody = buildBody(body, info);
                // agent v3 通道优先（4011 绕行）；图片请求 task 承载不了才回落旧通道
                JSONObject openAi = JSONObject.parseObject(soloBody);
                String baseModel = TraeAgentV3.stripMaxSuffix(info.id, catalogKnownModels());
                JSONObject task = TraeAgentV3.buildTask(cred, baseModel,
                        openAi.getJSONArray("messages"), openAi.getJSONArray("tools"), openAi.get("tool_choice"));
                if (task != null) {
                    return openAgentV3(slot, cred, task, TraeCatalog.PREFIX + info.id);
                }
                Response resp = postChat(cred, soloBody);
                // 非 2xx：401/403 刷新重试一次；其余按 HTTP 分类
                if (resp.code() == 401 || resp.code() == 403) {
                    String errText = resp.body() == null ? "" : resp.body().string();
                    resp.close();
                    if (!refreshedOnce(slot)) {
                        throw TraeSseReader.classify(401, errText);
                    }
                    cred = client.credential(slot);
                    resp = postChat(cred, soloBody);
                }
                if (resp.code() < 200 || resp.code() >= 300) {
                    String errText = resp.body() == null ? "" : resp.body().string();
                    resp.close();
                    throw TraeSseReader.classify(resp.code(), errText);
                }
                BufferedReader reader = resp.body() == null ? null
                        : new BufferedReader(new InputStreamReader(resp.body().byteStream(), StandardCharsets.UTF_8), 8192);
                stream = new TraeStream(resp, new TraeSseReader(reader), TraeCatalog.PREFIX + info.id);
                // prefetch 首帧：error 事件 / 解析异常在 open 阶段暴露，网关可立刻换路由
                stream.prefetch();
                return stream;
            } catch (WbUpstreamException e) {
                if (stream != null) stream.close();
                last = e;
                log.warn("[TRAE] 模型 {} 打开失败（{}）：{}", info.id, e.getKind(), e.getMessage());
                boolean canChain = i < candidates.size() - 1
                        && (WbUpstreamException.KIND_HARD_CREDIT.equals(e.getKind())
                        || WbUpstreamException.KIND_SOFT_RATE.equals(e.getKind())
                        || (allowModelFallback && WbUpstreamException.KIND_CLIENT.equals(e.getKind())));
                if (!canChain) throw e;
            } catch (IOException e) {
                if (stream != null) stream.close();
                last = new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0,
                        "读取上游响应失败：" + e.getMessage());
                log.warn("[TRAE] 模型 {} IO 异常：{}", info.id, e.getMessage());
                boolean canChain = i < candidates.size() - 1 && allowModelFallback;
                if (!canChain) throw last;
            }
        }
        throw last == null
                ? new WbUpstreamException(WbUpstreamException.KIND_SERVER, 503, "TRAE 上游不可用")
                : last;
    }

    /**
     * agent v3 通道：封包 → POST create_agent_task → SSE 转换。
     * 非 2xx / 非 event-stream：401/403 刷新重试一次，其余按 HTTP 分类抛出（槽间降级语义不变）。
     */
    private TraeStream openAgentV3(TraeClient.Slot slot, TraeCredentialStore.Credential cred,
                                   JSONObject task, String modelId) throws WbUpstreamException {
        TraeAgentV3.Sealed sealed = TraeAgentV3.seal(task.toJSONString());
        Response resp = null;
        try {
            okhttp3.RequestBody rb = okhttp3.RequestBody.create(
                    okhttp3.MediaType.parse("application/json; charset=utf-8"), sealed.body);
            okhttp3.Request.Builder rbld = new okhttp3.Request.Builder()
                    .url(TraeAgentV3.HOST + TraeAgentV3.PATH)
                    .post(rb);
            for (Map.Entry<String, String> h : TraeAgentV3.headers(cred, sealed).entrySet()) {
                rbld.header(h.getKey(), h.getValue());
            }
            resp = client.http.newCall(rbld.build()).execute();
            log.info("[TRAE] agent v3 通道（{}）：model={} HTTP={}", slot, modelId, resp.code());
            if (resp.code() == 401 || resp.code() == 403) {
                String errText = resp.body() == null ? "" : resp.body().string();
                resp.close();
                if (!refreshedOnce(slot)) {
                    throw TraeSseReader.classify(401, errText);
                }
                cred = client.credential(slot);
                if (cred == null) throw TraeSseReader.classify(401, errText);
                sealed = TraeAgentV3.seal(task.toJSONString());
                okhttp3.Request.Builder rb2 = new okhttp3.Request.Builder()
                        .url(TraeAgentV3.HOST + TraeAgentV3.PATH)
                        .post(okhttp3.RequestBody.create(
                                okhttp3.MediaType.parse("application/json; charset=utf-8"), sealed.body));
                for (Map.Entry<String, String> h : TraeAgentV3.headers(cred, sealed).entrySet()) {
                    rb2.header(h.getKey(), h.getValue());
                }
                resp = client.http.newCall(rb2.build()).execute();
            }
            String contentType = resp.header("Content-Type") == null ? "" : resp.header("Content-Type");
            if (resp.code() < 200 || resp.code() >= 300 || !contentType.toLowerCase().contains("event-stream")) {
                String errText = resp.body() == null ? "" : resp.body().string();
                resp.close();
                throw TraeSseReader.classify(resp.code(), errText);
            }
            BufferedReader reader = resp.body() == null ? null
                    : new BufferedReader(new InputStreamReader(resp.body().byteStream(), StandardCharsets.UTF_8), 8192);
            JSONArray taskTools = task.getJSONArray("mcp_tool_list");
            // declared 集合：OpenAI tools 原名（unwrapCall 用）
            java.util.Set<String> declared = new java.util.HashSet<>();
            if (taskTools != null) {
                for (int i = 0; i < taskTools.size(); i++) {
                    JSONObject server = taskTools.getJSONObject(i);
                    JSONArray tl = server == null ? null : server.getJSONArray("tools");
                    if (tl == null) continue;
                    for (int j = 0; j < tl.size(); j++) {
                        JSONObject t = tl.getJSONObject(j);
                        if (t != null && t.getString("name") != null) declared.add(t.getString("name"));
                    }
                }
            }
            TraeStream stream = new TraeStream(resp, new TraeAgentV3Stream(reader, new ArrayList<>(declared)), modelId);
            stream.prefetch();
            return stream;
        } catch (WbUpstreamException e) {
            if (resp != null) resp.close();
            throw e;
        } catch (IOException e) {
            if (resp != null) resp.close();
            throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0,
                    "读取上游响应失败：" + e.getMessage());
        }
    }

    /** 目录已知模型集合（agentV3Model 的 -max 剥离判定） */
    private java.util.Set<String> catalogKnownModels() {
        return new java.util.HashSet<>(catalog().ids());
    }

    /** 槽间降级判定：仅「换号能救」的失败降级到另一槽；SERVER/CLIENT 换 provider 由网关做 */
    static boolean shouldFailover(WbUpstreamException e) {
        String kind = e.getKind();
        if (WbUpstreamException.KIND_HARD_CREDIT.equals(kind)
                || WbUpstreamException.KIND_SOFT_RATE.equals(kind)
                || WbUpstreamException.KIND_SESSION_DEAD.equals(kind)
                || WbUpstreamException.KIND_NOT_FOUND.equals(kind)) {
            return true;
        }
        String msg = e.getMessage();
        return msg != null && msg.contains("请先在管理页粘贴凭据");
    }

    /** 401/403 后刷新指定槽凭据一次重试；刷新失败抛 SESSION_DEAD */
    private boolean refreshedOnce(TraeClient.Slot slot) throws WbUpstreamException {
        try {
            client.forceRefresh(slot);
            return true;
        } catch (IllegalStateException e) {
            throw new WbUpstreamException(WbUpstreamException.KIND_SESSION_DEAD, 401, e.getMessage());
        } catch (Exception e) {
            log.warn("[TRAE] 刷新重试失败：{}", e.getMessage());
            return false;
        }
    }

    private Response postChat(TraeCredentialStore.Credential cred, String soloBody)
            throws IOException, WbUpstreamException {
        Request.Builder rb = new Request.Builder()
                .url(TraeClient.AGENT_HOST + CHAT_PATH)
                .post(RequestBody.create(MediaType.parse("application/json; charset=utf-8"), soloBody));
        for (Map.Entry<String, String> h : TraeClient.soloHeaders(cred, true).entrySet()) {
            rb.header(h.getKey(), h.getValue());
        }
        try {
            return client.http.newCall(rb.build()).execute();
        } catch (IOException e) {
            throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0, "上游网络失败：" + e.getMessage());
        }
    }

    /* ==================== OpenAI → SOLO 请求体（xdpool transformToSOLOBody） ==================== */

    static String buildBody(JSONObject openAiBody, TraeCatalog.ModelInfo info) {
        JSONObject body = new JSONObject(openAiBody);
        body.put("stream", true);
        body.put("function", info.channel == null || info.channel.isEmpty() ? "solo_work_lite" : info.channel);
        String configName = info.id;
        body.put("config_name", configName);
        body.put("model", configName);

        // messages：content 字符串→[{type:text}]；assistant tool_calls.function→function_call
        JSONArray msgs = body.getJSONArray("messages");
        if (msgs != null) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < msgs.size(); i++) {
                JSONObject msg = msgs.getJSONObject(i);
                if (msg == null) continue;
                JSONObject copy = new JSONObject(msg);
                if ("assistant".equals(copy.getString("role"))) {
                    JSONArray tcs = copy.getJSONArray("tool_calls");
                    if (tcs != null) {
                        JSONArray kept = new JSONArray();
                        for (int j = 0; j < tcs.size(); j++) {
                            JSONObject tc = tcs.getJSONObject(j);
                            if (tc == null) continue;
                            JSONObject tcCopy = new JSONObject(tc);
                            JSONObject fn = tcCopy.getJSONObject("function");
                            if (fn != null) {
                                tcCopy.put("function_call", fn);
                                tcCopy.remove("function");
                            }
                            kept.add(tcCopy);
                        }
                        if (!kept.isEmpty()) copy.put("tool_calls", kept);
                        else copy.remove("tool_calls");
                    }
                }
                Object content = copy.get("content");
                if (content instanceof String) {
                    JSONArray parts = new JSONArray();
                    JSONObject text = new JSONObject();
                    text.put("type", "text");
                    text.put("text", content);
                    parts.add(text);
                    copy.put("content", parts);
                }
                out.add(copy);
            }
            body.put("messages", out);
        }

        // tools.parameters 对象→JSON 字符串
        JSONArray tools = body.getJSONArray("tools");
        if (tools != null && !tools.isEmpty()) {
            JSONArray out = new JSONArray();
            for (int i = 0; i < tools.size(); i++) {
                JSONObject t = tools.getJSONObject(i);
                if (t == null) continue;
                JSONObject copy = new JSONObject(t);
                JSONObject fn = copy.getJSONObject("function");
                if (fn != null && fn.get("parameters") instanceof JSONObject) {
                    fn.put("parameters", fn.getJSONObject("parameters").toJSONString());
                }
                out.add(copy);
            }
            body.put("tools", out);
        }

        // tool_choice：none→删（连带 tools）；auto/required→透传；{function}→名字字符串
        Object tc = body.get("tool_choice");
        if (tc instanceof String) {
            String s = ((String) tc).trim().toLowerCase();
            if ("none".equals(s)) {
                body.remove("tool_choice");
                body.remove("tools");
            }
        } else if (tc instanceof JSONObject) {
            JSONObject obj = (JSONObject) tc;
            String type = obj.getString("type") == null ? "" : obj.getString("type").trim().toLowerCase();
            switch (type) {
                case "none":
                    body.remove("tool_choice");
                    body.remove("tools");
                    break;
                case "auto":
                case "required":
                    body.put("tool_choice", type);
                    break;
                case "function": {
                    JSONObject fn = obj.getJSONObject("function");
                    String name = fn == null ? "" : fn.getString("name");
                    if (name == null || name.trim().isEmpty()) name = obj.getString("name");
                    body.put("tool_choice", name == null || name.trim().isEmpty() ? "auto" : name.trim());
                    break;
                }
                default:
                    body.remove("tool_choice");
            }
        } else if (tc != null) {
            body.remove("tool_choice");
        }

        // max_tokens clamp ≤64000
        Long maxTokens = body.getLong("max_tokens");
        if (maxTokens != null && maxTokens > 0) {
            body.put("max_tokens", Math.min(maxTokens, MAX_COMPLETION_TOKENS));
        }

        // Max 模式：仅目录标记 maxMode===true 的模型追加（未标记绝不硬套，上游拒绝）
        if (info.maxMode) {
            JSONObject auto = new JSONObject();
            auto.put("strategy", "max");
            auto.put("fallback_to_advance_model", null);
            auto.put("entitlement_id", null);
            body.put("model_auto_selection", auto);
            body.put("model_selection_strategy", "max");
            body.put("mode_type", 1);
            body.put("context_window_size", info.maxModeContextWindow > 0 ? info.maxModeContextWindow : MAX_MODE_CONTEXT);
            body.put("prompt_max_tokens", MAX_MODE_PROMPT);
            body.put("max_tokens", info.maxModeOutputTokens > 0 ? info.maxModeOutputTokens : MAX_MODE_OUTPUT);
        }
        return body.toJSONString();
    }

    /* ==================== 流 ==================== */

    /** SOLO/agent-v3 SSE → OpenAI chunk 流；已出字后的错误只能中断（包成 IOException） */
    private static final class TraeStream implements ProviderStream {

        private final Response resp;
        private final TraeSseReader reader;
        private final TraeAgentV3Stream agentV3Reader;
        private final String modelId;
        private final java.util.ArrayDeque<JSONObject> ahead = new java.util.ArrayDeque<>();
        private boolean prefetched;

        TraeStream(Response resp, TraeSseReader reader, String modelId) {
            this.resp = resp;
            this.reader = reader;
            this.agentV3Reader = null;
            this.modelId = modelId;
        }

        TraeStream(Response resp, TraeAgentV3Stream agentV3Reader, String modelId) {
            this.resp = resp;
            this.reader = null;
            this.agentV3Reader = agentV3Reader;
            this.modelId = modelId;
        }

        @Override
        public String usedModel() {
            return modelId;
        }

        @Override
        public String account() {
            return "manual";
        }

        void prefetch() throws WbUpstreamException {
            if (prefetched) return;
            prefetched = true;
            try {
                JSONObject first = reader != null ? reader.next() : agentV3Reader.next();
                if (first != null) ahead.add(first);
            } catch (IOException e) {
                throw new WbUpstreamException(WbUpstreamException.KIND_SERVER, 0,
                        "读取上游响应失败：" + e.getMessage());
            }
        }

        @Override
        public void read(Consumer<JSONObject> onChunk) throws IOException {
            try {
                JSONObject c;
                while ((c = ahead.poll()) != null) onChunk.accept(c);
                while (true) {
                    c = reader != null ? reader.next() : agentV3Reader.next();
                    if (c == null) break;
                    onChunk.accept(c);
                }
            } catch (WbUpstreamException e) {
                // 已进入流式阶段：只能中断，交网关记 usage / 发错误事件
                throw new IOException(e.getMessage(), e);
            } finally {
                close();
            }
        }

        @Override
        public void close() {
            try {
                resp.close();
            } catch (Exception ignore) {
            }
        }
    }
}
