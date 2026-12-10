package com.cyz.dayinfo.agent;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 金融日报智能体的数据获取工具：招投标站点直抓 + 通用网页检索。
 * <p>
 * 移植自 aiAgent/tools.py 的 {@code tender_search} / {@code search_web}，改用项目既有依赖
 * okhttp + jsoup 实现（不引入新包）。仅走 HTTP，不再启用 Python 版的无头 Chrome 兜底
 * （容器/服务器无浏览器时本就跳过，Java 侧统一按 HTTP 结果如实上报 ok=false）。
 */
@Slf4j
@Component
public class DayInfoAgentTools {

    /** 招标网站内搜索端点（一次查询覆盖招标/采购/中标各频道） */
    private static final String ZHAOBIAO_SEARCH = "https://s.zhaobiao.cn/s";

    private static final String UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36";

    /**
     * 相关性闸门：标题命中关键词，或标题本身即金融/银行类机构。
     * 不含「证券/保险」——那是券商与险企的采购，对银行渠道类日报属噪声。
     */
    private static final Pattern FINANCE_RELEVANCE = Pattern.compile("银行|农商|农信|信用社|信用联社|金融|易诚互动");

    /** 响应体上限，防止把服务打爆 */
    private static final long MAX_BODY = 8L * 1024 * 1024;

    private final OkHttpClient client = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .callTimeout(35, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build();

    /** 多源检索并发池：单次 search_web 内并发跑各检索源，任一源慢/失败不拖累其它源（守护线程） */
    private final ExecutorService searchPool = Executors.newFixedThreadPool(6, r -> {
        Thread t = new Thread(r, "dayinfo-search");
        t.setDaemon(true);
        return t;
    });

    /* ==================== tender_search ==================== */

    /**
     * 直抓招投标站点列表/搜索页，返回带发布日期的公告条目。
     * 关键词做精确短语匹配；match=title 为标题命中，match=mentions 为正文提及（需上层复核）。
     *
     * @param keywordsArg 关键词（JSONArray 或字符串或表达式）
     * @param daysArg     回溯天数，默认 7，上限 31
     */
    public JSONObject tenderSearch(Object keywordsArg, Integer daysArg) {
        JSONObject out = new JSONObject();
        List<String> keywords = normalizeKeywords(keywordsArg);
        if (keywords.isEmpty()) {
            out.put("ok", false);
            out.put("error", "keywords 不能为空");
            return out;
        }
        int days = daysArg == null ? 7 : Math.max(1, Math.min(daysArg, 31));
        String since = LocalDate.now().minusDays(days - 1L).toString();

        List<JSONObject> results = new ArrayList<>();
        JSONArray errors = new JSONArray();
        Set<String> seen = new HashSet<>();
        Set<String> vias = new LinkedHashSet<>();

        for (String kw : keywords.subList(0, Math.min(keywords.size(), 8))) {
            JSONObject fetched = fetchZhaobiao(kw);
            if (!Boolean.TRUE.equals(fetched.getBoolean("ok"))) {
                errors.add(errorItem(kw, fetched.getString("error")));
                continue;
            }
            vias.add(fetched.getString("via"));
            List<JSONObject> rows = parseZhaobiaoRows(fetched.getString("dom"));
            if (rows.isEmpty()) {
                errors.add(errorItem(kw, "页面已取到但未解析到结果行（选择器可能失效）"));
                continue;
            }
            List<String> tokens = tokensOf(kw);
            for (JSONObject it : rows) {
                String url = it.getString("url");
                if (url == null || url.isEmpty() || seen.contains(url)) {
                    continue;
                }
                String date = it.getString("date");
                if (date != null && !date.isEmpty() && date.compareTo(since) < 0) {
                    continue;
                }
                String title = str(it.getString("title"));
                boolean titleHit = !tokens.isEmpty() && allIn(title, tokens);
                // 相关性闸门：标题命中关键词，或标题本身是金融/银行类机构（正文提及场景）
                if (!(titleHit || FINANCE_RELEVANCE.matcher(title).find())) {
                    continue;
                }
                it.put("keyword", kw);
                it.put("match", titleHit ? "title" : "mentions");
                seen.add(url);
                results.add(it);
            }
            sleep(600); // 避免触发站点频控
        }

        // 先按日期倒序，再让标题命中置顶（稳定排序）
        results.sort((a, b) -> str(b.getString("date")).compareTo(str(a.getString("date"))));
        results.sort((a, b) -> ("title".equals(a.getString("match")) ? 0 : 1)
                - ("title".equals(b.getString("match")) ? 0 : 1));

        if (results.isEmpty() && !errors.isEmpty()) {
            // 全部关键词都失败：明确报错，避免上层把「抓不到」误写成「无新增」
            out.put("ok", false);
            out.put("error", "所有关键词抓取均失败");
            out.put("details", errors);
            out.put("hint", "抓取失败不等于本期无新增公告，请在日报中注明检索不可用");
            return out;
        }
        JSONArray items = new JSONArray();
        items.addAll(results.subList(0, Math.min(results.size(), 60)));
        out.put("ok", true);
        out.put("window", since + "~" + LocalDate.now());
        out.put("count", items.size());
        out.put("items", items);
        out.put("empty", items.isEmpty());
        JSONArray viaArr = new JSONArray();
        viaArr.addAll(vias);
        out.put("via", viaArr);
        out.put("note", items.isEmpty()
                ? "窗口内未检索到相关公告（抓取本身正常）"
                : "match=title 为标题命中，match=mentions 为正文提及，后者需结合标题复核相关性");
        out.put("errors", errors);
        return out;
    }

    /** 抓单个关键词的搜索结果页（HTTP）；成功时返回 {ok, dom, via} */
    private JSONObject fetchZhaobiao(String keyword) {
        JSONObject out = new JSONObject();
        String url = ZHAOBIAO_SEARCH + "?searchtype=zb&queryword=" + enc(zhaobiaoQuery(keyword));
        String err = "未知错误";
        try {
            Request req = new Request.Builder()
                    .url(url)
                    .header("User-Agent", UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .get()
                    .build();
            try (Response resp = client.newCall(req).execute()) {
                byte[] raw = resp.body() == null ? new byte[0] : resp.body().bytes();
                if (raw.length > MAX_BODY) {
                    err = "响应体 " + raw.length + "B 超过上限";
                } else {
                    String dom = decode(raw);
                    if (resp.isSuccessful() && raw.length > 5000 && dom.contains("class=\"datatr\"")) {
                        out.put("ok", true);
                        out.put("dom", dom);
                        out.put("via", "http");
                        return out;
                    }
                    err = "HTTP " + resp.code() + ", " + raw.length + "B（疑似反爬挑战页）";
                }
            }
        } catch (Exception e) {
            err = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
        out.put("ok", false);
        out.put("error", "http: " + err);
        return out;
    }

    /** 解析招标网搜索结果表：每条 tr.datatr 含 channelname/title/prov/pubdate */
    private static List<JSONObject> parseZhaobiaoRows(String dom) {
        List<JSONObject> items = new ArrayList<>();
        if (dom == null || dom.isEmpty()) {
            return items;
        }
        Document doc = Jsoup.parse(dom);
        for (Element row : doc.select("tr.datatr")) {
            Element titleCell = row.selectFirst("td[id^=title]");
            if (titleCell == null) {
                continue;
            }
            String title = cleanTitle(titleCell.text());
            Element a = titleCell.selectFirst("a");
            String href = a == null ? "" : a.attr("href").trim();
            if (href.startsWith("//")) {
                href = "https:" + href;
            }
            if (title.isEmpty() || href.isEmpty()) {
                continue;
            }
            JSONObject it = new JSONObject();
            it.put("date", textOf(row.selectFirst("[id^=pubdate]")));
            it.put("title", title);
            it.put("url", href);
            it.put("channel", textOf(row.selectFirst("[id^=channelname]")));
            it.put("region", textOf(row.selectFirst("[id^=prov]")));
            items.add(it);
        }
        return items;
    }

    /**
     * 清洗搜索结果标题尾部的内容标记，如 {@code (真实标题)("(易诚+... 相关在信息中)}。
     * 若不清洗，相关性判断会被尾标里的「银行」蒙骗（实测「银行 信创」查询下连
     * “关于宣传品制作服务的服务工程合同公告”都被判为标题命中）。
     */
    private static String cleanTitle(String title) {
        if (title == null) {
            return "";
        }
        int i = title.indexOf("相关在信息中");
        if (i != -1) {
            title = title.substring(0, i);
            for (String mark : new String[]{"(\"", "（\""}) {
                int j = title.lastIndexOf(mark);
                if (j != -1) {
                    title = title.substring(0, j);
                    break;
                }
            }
        }
        title = title.replaceAll("[·]?\\s*下载\\s*$", "");
        return title.replaceAll("[（(\\s]+$", "").trim();
    }

    /**
     * 把关键词转成站点可用的精确短语查询：单词直接整体加引号，多词拆开各自加引号
     * （{@code 手机银行 招标} → {@code "手机银行" "招标"}）；整串加引号会变成必须连续
     * 出现的短语，实测命中 0 条。
     */
    private static String zhaobiaoQuery(String keyword) {
        List<String> tokens = tokensOf(keyword);
        if (tokens.isEmpty()) {
            return "\"" + keyword + "\"";
        }
        StringBuilder sb = new StringBuilder();
        for (String t : tokens) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append('"').append(t).append('"');
        }
        return sb.toString();
    }

    /* ==================== search_web ==================== */

    /**
     * 通用网页检索：并发聚合多个无需 Key 的检索源，按 URL 去重后返回标题+链接列表。
     * <p>
     * 检索源（均走 HTTP，任一源失败不影响其它源，结果汇总上报）：
     * <ul>
     *   <li>{@code bing_html} — cn.bing.com 搜索结果页（{@code li.b_algo h2 a}）；</li>
     *   <li>{@code bing_rss}  — cn.bing.com RSS（{@code format=rss}，返回直链）；</li>
     *   <li>{@code sogou}     — 搜狗网页搜索（{@code h3.vr-title a}，返回直链）；</li>
     *   <li>{@code mojeek}    — Mojeek（部分网络被 403，尽力而为）；</li>
     *   <li>{@code duckduckgo}— DuckDuckGo Lite（部分网络不可达，尽力而为）。</li>
     * </ul>
     * 返回 {@code {ok, query, results[], sources[], errors[]}}：{@code ok} 表示是否有任一源可用；
     * {@code results} 每条含 {@code title/url/source/hit}，{@code hit} 为标题是否命中查询词（用于排序，不做硬过滤）。
     */
    public JSONObject webSearch(String query, Integer maxArg) {
        JSONObject out = new JSONObject();
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            out.put("ok", false);
            out.put("error", "query 不能为空");
            return out;
        }
        int n = maxArg == null ? 8 : Math.max(1, Math.min(maxArg, 15));
        List<String> tokens = relevanceTokens(q);

        // 并发跑各源，收集状态与条目
        List<Future<JSONObject>> futures = new ArrayList<>();
        futures.add(submitSource("bing_html", () -> searchBingHtml(q, n)));
        futures.add(submitSource("bing_rss", () -> searchBingRss(q, n)));
        futures.add(submitSource("sogou", () -> searchSogou(q, n)));
        futures.add(submitSource("mojeek", () -> searchMojeek(q, n)));
        futures.add(submitSource("duckduckgo", () -> searchDuckDuckGo(q, n)));

        List<JSONObject> sourceStatus = new ArrayList<>();
        List<JSONObject> merged = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        JSONArray errors = new JSONArray();
        for (Future<JSONObject> f : futures) {
            JSONObject r;
            try {
                r = f.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                r = new JSONObject();
                r.put("name", "?");
                r.put("ok", false);
                r.put("count", 0);
                r.put("error", "获取结果失败: " + e.getClass().getSimpleName());
            }
            JSONObject s = new JSONObject();
            s.put("name", r.getString("name"));
            s.put("ok", r.getBoolean("ok"));
            s.put("count", r.getInteger("count") == null ? 0 : r.getInteger("count"));
            sourceStatus.add(s);
            if (Boolean.TRUE.equals(r.getBoolean("ok"))) {
                JSONArray items = r.getJSONArray("items");
                for (int i = 0; items != null && i < items.size(); i++) {
                    JSONObject it = items.getJSONObject(i);
                    String url = it.getString("url");
                    if (url == null || url.isEmpty() || !seen.add(url)) {
                        continue;
                    }
                    it.put("source", r.getString("name"));
                    it.put("hit", anyIn(it.getString("title"), tokens));
                    merged.add(it);
                }
            } else {
                String err = r.getString("error");
                if (err != null && !err.isEmpty()) {
                    JSONObject e2 = new JSONObject();
                    e2.put("source", r.getString("name"));
                    e2.put("error", err);
                    errors.add(e2);
                }
            }
        }

        // 命中查询词的条目置顶（稳定排序）
        merged.sort((a, b) -> (Boolean.TRUE.equals(a.getBoolean("hit")) ? 0 : 1)
                - (Boolean.TRUE.equals(b.getBoolean("hit")) ? 0 : 1));

        // 两阶段按源轮询选取：先取命中词条目（跨源轮询，避免单一退化的源占满），再补其余条目
        List<JSONObject> picked = new ArrayList<>();
        for (boolean wantHit : new boolean[]{true, false}) {
            Map<String, List<JSONObject>> group = new LinkedHashMap<>();
            for (JSONObject it : merged) {
                if (Boolean.TRUE.equals(it.getBoolean("hit")) == wantHit) {
                    group.computeIfAbsent(str(it.getString("source")), k -> new ArrayList<>()).add(it);
                }
            }
            for (int round = 0; picked.size() < n; round++) {
                boolean added = false;
                for (List<JSONObject> g : group.values()) {
                    if (round < g.size()) {
                        picked.add(g.get(round));
                        added = true;
                        if (picked.size() >= n) {
                            break;
                        }
                    }
                }
                if (!added) {
                    break;
                }
            }
        }

        boolean anyOk = false;
        for (JSONObject s : sourceStatus) {
            if (Boolean.TRUE.equals(s.getBoolean("ok"))) {
                anyOk = true;
                break;
            }
        }
        long hitCount = 0;
        JSONArray results = new JSONArray();
        for (JSONObject it : picked) {
            results.add(it);
            if (Boolean.TRUE.equals(it.getBoolean("hit"))) {
                hitCount++;
            }
        }

        out.put("query", q);
        out.put("ok", anyOk);
        out.put("results", results);
        out.put("count", results.size());
        JSONArray srcArr = new JSONArray();
        srcArr.addAll(sourceStatus);
        out.put("sources", srcArr);
        out.put("errors", errors);
        if (anyOk) {
            out.put("relevant", hitCount > 0);
            out.put("note", results.isEmpty()
                    ? "各检索源均返回 0 条结果（可能是该查询确无公开网页结果）"
                    : "聚合自 " + okSourceNames(sourceStatus) + "；已按 URL 去重并按相关度置顶，hit=true 为标题命中查询词");
            return out;
        }
        out.put("error", "所有网页检索源均不可用");
        out.put("hint", "检索失败不等于「没有新增」，请勿据此断言无新增；可改用 tender_search 直抓招投标站点。");
        return out;
    }

    /* ==================== fetch_page ==================== */

    /** fetch_page 正文回灌上限（字符）：足够模型读到天气/价格等实况数据，又不撑爆上下文 */
    private static final int FETCH_TEXT_MAX = 6000;
    /** fetch_page 响应体上限（与检索源同策略，防异常大响应拖垮内存） */
    private static final long FETCH_MAX_BODY = 4L * 1024 * 1024;
    /** fetch_page 抓取超时（秒）：单页一次网络往返，不必给到检索源那样宽 */
    private static final int FETCH_TIMEOUT_SEC = 20;

    /** 内网/保留地址段（SSRF 防护）：逐段匹配 hostname，命中即拒 */
    private static final Pattern PRIVATE_HOST = Pattern.compile(
            "^(127\\.|10\\.|192\\.168\\.|169\\.254\\.|0\\.|\\[::1\\]|localhost$|"
                    + "172\\.(1[6-9]|2\\d|3[01])\\.|100\\.(6[4-9]|[7-9]\\d|1[01]\\d|12[0-7])\\.)");

    /**
     * 抓取指定 URL 的网页正文（纯文本提取），供模型「点开搜索结果里的链接」读实时内容
     * （天气/价格/比分等实况不在搜索结果标题里，必须打开页面才有）。
     * <p>
     * 安全：仅 http/https；拦截内网/保留地址（SSRF）；响应体 ≤4MB；正文 ≤6000 字符截断；
     * 上限 20s 超时。非 HTML（JSON/纯文本等）按字面返回截断。失败如实回报错误，不抛异常。
     * <p>
     * 返回 {@code {ok, url, title, text, length}} 或 {@code {ok:false, url, error, hint}}。
     */
    public JSONObject fetchPage(String urlArg) {
        JSONObject out = new JSONObject();
        String url = urlArg == null ? "" : urlArg.trim();
        out.put("url", url);
        if (url.isEmpty()) {
            out.put("ok", false);
            out.put("error", "url 不能为空");
            return out;
        }
        java.net.URI uri;
        try {
            uri = new java.net.URI(url);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", "url 格式非法");
            return out;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            out.put("ok", false);
            out.put("error", "仅支持 http/https 链接");
            return out;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase();
        if (host.isEmpty() || PRIVATE_HOST.matcher(host).find()) {
            out.put("ok", false);
            out.put("error", "该地址不允许抓取");
            out.put("hint", "只能抓取公网网页；搜索结果里的链接一般都可抓");
            return out;
        }

        Request req = new Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .get()
                .build();
        OkHttpClient fc = client.newBuilder()
                .connectTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
                .readTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
                .callTimeout(FETCH_TIMEOUT_SEC, TimeUnit.SECONDS)
                .build();
        try (Response resp = fc.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                out.put("ok", false);
                out.put("error", "HTTP " + resp.code());
                out.put("hint", "该页打不开（可能反爬/已失效），换搜索结果里的其它链接试");
                return out;
            }
            byte[] raw = bodyBytes(resp);
            if (raw.length > FETCH_MAX_BODY) {
                out.put("ok", false);
                out.put("error", "页面过大（" + (raw.length / 1024) + "KB）");
                return out;
            }
            String body = decode(raw);
            Document doc = Jsoup.parse(body, url);
            String title = doc.title() == null ? "" : doc.title().trim();
            // 去掉脚本/样式后取正文文本；空白行压缩成单换行，模型读起来省 token
            doc.select("script,style,noscript,iframe,header,footer,nav").remove();
            String text = doc.body() == null ? "" : doc.body().wholeText()
                    .replaceAll("[ \\t\\x0B\\f\\r]+", " ")
                    .replaceAll("\\n{3,}", "\n\n")
                    .trim();
            if (text.isEmpty()) {
                out.put("ok", false);
                out.put("error", "页面没有可提取的正文（可能是纯脚本渲染）");
                out.put("title", title);
                out.put("hint", "换其它链接或直接基于标题归纳");
                return out;
            }
            boolean truncated = text.length() > FETCH_TEXT_MAX;
            if (truncated) {
                text = text.substring(0, FETCH_TEXT_MAX);
            }
            out.put("ok", true);
            out.put("title", title);
            out.put("text", text);
            out.put("length", text.length());
            out.put("truncated", truncated);
            return out;
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", shortErr(e));
            out.put("hint", "该页抓取失败，换搜索结果里的其它链接试");
            return out;
        }
    }

    /** 单个检索源的执行体（失败须抛异常，由 {@link #runSource} 统一转成状态） */
    private interface SourceSearch {
        List<JSONObject> search() throws Exception;
    }

    private Future<JSONObject> submitSource(String name, SourceSearch s) {
        return searchPool.submit(() -> runSource(name, s));
    }

    /** 执行一个源并归一化为 {name, ok, count, items|error} */
    private JSONObject runSource(String name, SourceSearch s) {
        JSONObject o = new JSONObject();
        o.put("name", name);
        try {
            List<JSONObject> items = s.search();
            o.put("ok", true);
            o.put("count", items.size());
            JSONArray arr = new JSONArray();
            arr.addAll(items);
            o.put("items", arr);
        } catch (Exception e) {
            o.put("ok", false);
            o.put("count", 0);
            o.put("error", shortErr(e));
        }
        return o;
    }

    /** Bing 搜索结果页（cn.bing.com，无需 cookie 会话） */
    private List<JSONObject> searchBingHtml(String q, int n) throws Exception {
        Request req = new Request.Builder()
                .url("https://cn.bing.com/search?q=" + enc(q) + "&count=" + Math.max(n, 10) + "&mkt=zh-CN")
                .header("User-Agent", UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code());
            }
            String html = decode(bodyBytes(resp));
            List<JSONObject> items = new ArrayList<>();
            for (Element a : Jsoup.parse(html).select("li.b_algo h2 a")) {
                addResult(items, a.text(), a.attr("href"), null, n);
            }
            return items;
        }
    }

    /** Bing RSS（cn.bing.com/search?format=rss，返回直链，稳定且体积小） */
    private List<JSONObject> searchBingRss(String q, int n) throws Exception {
        Request req = new Request.Builder()
                .url("https://cn.bing.com/search?q=" + enc(q) + "&format=rss&count=" + Math.max(n, 10))
                .header("User-Agent", UA)
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code());
            }
            Document doc = Jsoup.parse(decode(bodyBytes(resp)), "", Parser.xmlParser());
            List<JSONObject> items = new ArrayList<>();
            for (Element item : doc.select("item")) {
                addResult(items, textOf(item.selectFirst("title")), textOf(item.selectFirst("link")), null, n);
            }
            return items;
        }
    }

    /** 搜狗网页搜索（h3.vr-title 的标题锚点即真实 url，无需解析跳转） */
    private List<JSONObject> searchSogou(String q, int n) throws Exception {
        Request req = new Request.Builder()
                .url("https://www.sogou.com/web?query=" + enc(q))
                .header("User-Agent", UA)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code());
            }
            String html = decode(bodyBytes(resp));
            String finalUrl = resp.request().url().toString();
            if (finalUrl.contains("/captcha") || finalUrl.contains("antip=")
                    || html.contains("/captcha/") || html.contains("antip=")) {
                throw new IOException("反爬验证页面(captcha)");
            }
            List<JSONObject> items = new ArrayList<>();
            for (Element a : Jsoup.parse(html).select("h3.vr-title a")) {
                addResult(items, a.text(), a.attr("href"), "sogou.com", n);
            }
            return items;
        }
    }

    /** Mojeek（keyless；部分出口 IP 会被 403，作为尽力而为的补充源） */
    private List<JSONObject> searchMojeek(String q, int n) throws Exception {
        Request req = new Request.Builder()
                .url("https://www.mojeek.com/search?q=" + enc(q))
                .header("User-Agent", UA)
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code());
            }
            String html = decode(bodyBytes(resp));
            List<JSONObject> items = new ArrayList<>();
            for (Element a : Jsoup.parse(html).select("ul.results-standard h2 a, a.title")) {
                addResult(items, a.text(), a.attr("href"), "mojeek.com", n);
            }
            return items;
        }
    }

    /** DuckDuckGo Lite（keyless；部分网络不可达，作为尽力而为的补充源） */
    private List<JSONObject> searchDuckDuckGo(String q, int n) throws Exception {
        Request req = new Request.Builder()
                .url("https://lite.duckduckgo.com/lite/?q=" + enc(q))
                .header("User-Agent", UA)
                .get()
                .build();
        try (Response resp = client.newCall(req).execute()) {
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code());
            }
            String html = decode(bodyBytes(resp));
            List<JSONObject> items = new ArrayList<>();
            Document doc = Jsoup.parse(html);
            for (Element a : doc.select("a.result-link")) {
                addResult(items, a.text(), a.attr("href"), "duckduckgo.com", n);
            }
            if (items.isEmpty()) {
                for (Element a : doc.select("a.result__a")) {
                    addResult(items, a.text(), decodeDdg(a.attr("href")), null, n);
                }
            }
            return items;
        }
    }

    /* ==================== 辅助 ==================== */

    private static List<String> normalizeKeywords(Object arg) {
        List<String> out = new ArrayList<>();
        if (arg instanceof JSONArray) {
            for (Object o : (JSONArray) arg) {
                addKeyword(out, o);
            }
        } else if (arg != null) {
            addKeyword(out, arg);
        }
        return out;
    }

    private static void addKeyword(List<String> out, Object o) {
        if (o == null) {
            return;
        }
        String s = String.valueOf(o).trim();
        if (!s.isEmpty()) {
            out.add(s);
        }
    }

    /** 关键词 token：去掉引号后按空白拆分 */
    private static List<String> tokensOf(String keyword) {
        List<String> out = new ArrayList<>();
        for (String t : keyword.replace("\"", " ").trim().split("\\s+")) {
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static boolean allIn(String title, List<String> tokens) {
        for (String t : tokens) {
            if (!title.contains(t)) {
                return false;
            }
        }
        return true;
    }

    private static boolean anyIn(String title, List<String> tokens) {
        for (String t : tokens) {
            if (title.contains(t)) {
                return true;
            }
        }
        return false;
    }

    private static JSONObject errorItem(String keyword, String error) {
        JSONObject e = new JSONObject();
        e.put("keyword", keyword);
        e.put("error", str(error));
        return e;
    }

    private static JSONObject pair(String title, String url) {
        JSONObject o = new JSONObject();
        o.put("title", title);
        o.put("url", url);
        return o;
    }

    /**
     * 把一条检索结果并入列表：标题非空且为绝对 http(s) 链接才收录；
     * {@code urlHostToSkip} 用于丢弃仍指向检索站自身的跳转链接（如搜狗 /link 未解析出的地址）。
     */
    private static void addResult(List<JSONObject> items, String title, String url, String urlHostToSkip, int n) {
        if (items.size() >= n) {
            return;
        }
        String t = title == null ? "" : title.trim();
        String u = url == null ? "" : url.trim();
        if (u.startsWith("//")) {
            u = "https:" + u;
        }
        if (t.isEmpty() || !u.startsWith("http")) {
            return;
        }
        if (urlHostToSkip != null && u.contains(urlHostToSkip)) {
            return;
        }
        items.add(pair(t, u));
    }

    /** 查询词拆成相关性 token：按空白/逗号/顿号分隔，长度 ≥2 的才保留（用于 hit 排序信号） */
    private static List<String> relevanceTokens(String q) {
        List<String> tokens = new ArrayList<>();
        for (String t : q.split("[\\s，,、]+")) {
            if (t.length() >= 2) {
                tokens.add(t);
            }
        }
        return tokens;
    }

    private static byte[] bodyBytes(Response resp) throws IOException {
        return resp.body() == null ? new byte[0] : resp.body().bytes();
    }

    /** 检索源失败的简要描述（超时单独归一化，避免长消息污染结果） */
    private static String shortErr(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) {
            return "超时";
        }
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m == null || m.isEmpty() ? "" : ": " + m);
    }

    /** 汇总所有可用检索源名称（a/b/c），供 note 展示 */
    private static String okSourceNames(List<JSONObject> statuses) {
        StringBuilder sb = new StringBuilder();
        for (JSONObject s : statuses) {
            if (Boolean.TRUE.equals(s.getBoolean("ok"))) {
                if (sb.length() > 0) {
                    sb.append("/");
                }
                sb.append(s.getString("name"));
            }
        }
        return sb.length() == 0 ? "0" : sb.toString();
    }

    private static String textOf(Element el) {
        return el == null ? "" : el.text().trim();
    }

    /** DuckDuckGo 跳转链接解出真实 url（uddg 参数） */
    private static String decodeDdg(String raw) {
        String href = raw == null ? "" : raw.trim();
        if (href.startsWith("//")) {
            href = "https:" + href;
        }
        if (href.contains("uddg=")) {
            Matcher m = Pattern.compile("uddg=([^&]+)").matcher(href);
            if (m.find()) {
                try {
                    return URLDecoder.decode(m.group(1), "UTF-8");
                } catch (Exception ignored) {
                    return m.group(1);
                }
            }
        }
        return href;
    }

    /** 站点编码不统一（搜索页多为 UTF-8，部分频道页 GB18030），按顺序尝试解码 */
    private static String decode(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw)).toString();
        } catch (Exception e) {
            try {
                return new String(raw, Charset.forName("GB18030"));
            } catch (Exception e2) {
                return new String(raw, StandardCharsets.UTF_8);
            }
        }
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }

    private static String str(String s) {
        return s == null ? "" : s;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
