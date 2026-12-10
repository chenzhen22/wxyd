# H5 悬浮聊天机器人 — 短设计（2026-12-08）

## 意图与动机

H5 工作台右下角常驻一个可爱风格的机器人悬浮球，点击即可与 AI 对话；
支持多轮记忆、对话历史管理（新建/删除/切换），后台经内置模型网关回答。

## 目标 / 非目标 / 反目标

- **目标**：悬浮球（拖动换位、位置记忆）；聊天面板（对话列表 + 消息区 + 输入框）；
  多轮上下文；对话历史文件夹（localStorage，按用户隔离）；后端新接口调网关。
- **非目标**：流式输出、服务端持久化（多端同步）、机器人主动推送、桌面版（index.html）复用。
- **反目标**：把网关 Key 暴露到前端；上游厂商名（workbuddy/qoder/trae）透传给用户。

## 方案取舍（已定）

| 决策点 | 选择 | 舍弃的替代 | 理由 |
|--------|------|-----------|------|
| 历史存储 | localStorage（按 userId 键隔离） | 服务端建表持久化 | 与群聊消息策略一致；省一张表+迁移；多端同步以后再说 |
| 多轮记忆 | 前端每次带该对话全部 messages（截最近 30 条） | 服务端按 conversationId 存 | 历史既然在前端，上下文随请求走最简单 |
| 模型调用 | 后端 OkHttp + Bearer `wxyd.chatbot.gateway-key` → `/openai/v1/chat/completions` 非流式（仿 DayInfoAgentService.chat()） | 前端直连网关（Key 暴露）；复用 WbGatewayChatService.execute()（需 SSE 输出+Key 对象，过重） | Key 留在服务端；非流式实现最简，先跑通 |
| system/工具 | 服务端注入 system（身份+当前日期+搜索纪律）；暴露 `search_web`（多源聚合搜索）+ `fetch_page`（打开网页读正文，SSRF 防护）双工具，构成 search+browse 两步；tool_calls 循环 ≤4 轮、总预算 150s | 首版「不传 model/tools/system」（2026-12-09 实测实时类问题答不了）；中间版只给 search_web（2026-12-09 实测：天气查询三轮搜索 ok=true 仍读不到温度——实况在网页正文里，只有标题列表不够） | 日期注入零风险；search+browse 是通用 agent 形态，后续任何领域实时问题（股价/比分/汇率）都不用再加专用源 |
| 图标 | 变体 A：白色圆球托底 + 蓝色机器人 SVG（圆头白面板大眼微笑橙色天线球，参照用户提供的百度图片风格手绘原创） | emoji 🤖；变体 B（头部即球） | 用户选定；emoji 无法表达该风格 |
| Markdown 渲染 | esc 后保留换行的纯文本渲染（代码块/加粗等不解析） | 引入 marked 等库 | 免依赖免 XSS 面；回答以短句为主 |

## 界面行为

- **悬浮球**：默认右下角（bottom 24px / right 16px），touch/mouse 拖动，松手靠边吸附；
  位置存 `wxyd-chatbot-pos`；点击（与拖动区分：位移 <6px 视为点击）开面板。
- **面板**：宽 min(92vw, 360px) 高 min(70vh, 520px)，右上关闭。
  左抽屉对话列表（新建 ➕、长按/按钮删除、点选切换、显示各对话最后一条摘要+时间）；
  右侧消息气泡（user 右蓝 / assistant 左灰），底部输入框 + 发送按钮。
  发送中显示「正在输入…」占位气泡。
- **标题**：新对话默认「新对话」，首轮提问后取前 12 字。

## 后端接口

`POST api/chatbot/chat`（`ChatBotController implements CommController`，统一切面/鉴权）：

- 入参：`{conversationId: string, messages: [{role: "user"|"assistant", content: string}, ...]}`
- 校验：登录（AuthInterceptor）；messages ≤ 40 条；单条 content ≤ 8000 字符；
  role 白名单；conversationId 仅作日志/追踪。
- 调用：OkHttp 超时 60s（工具循环时按剩余预算动态收缩，保底 15s）；`Authorization: Bearer ${wxyd.chatbot.gateway-key}`；
  body `{messages: [system(服务端注入), ...前端历史], stream:false, tools?:[search_web, fetch_page], tool_choice:"auto"}`
  （model 不传 → 跟随网关 Key 绑定模型）。
  工具循环：模型回 `tool_calls` → 服务端执行 `DayInfoAgentTools.webSearch`（搜索）/ `fetchPage`（打开页面，
  仅 http/https、拦内网地址、正文 ≤6000 字符）→ `role:"tool"` 回灌 → 最多 4 轮，
  超轮次/超 150s 总预算后去掉 tools 强制基于已有素材作答。
  GLM 系上游会把 function.name 折叠成字面量 "tool"：按参数键推断兜底（query→search_web，url→fetch_page）。
- 出参：`Result` 包 `{reply: string}`；网关错误 sanitize 后返回（不透传厂商/域名）；
  Key 未配置返回明确错误码。
- 日志：切面已记入参出参；messages 里的内容会被 truncate（沿用切面既有行为）。

## 配置（env.properties，gitignore）

```
wxyd.chatbot.gateway-key=<内部网关 Key，须管理员属主；留空=接口报「未配置」>
wxyd.chatbot.web-search=true
```
`application.yml` 只留注释索引、不定义键（yml 优先级高于 env.properties，空串/false 会永久遮蔽外部配置——2026-12-09 教训）。

## 前端文件

- `Assets/js/h5-chatbot.js`（新）：悬浮球 + 面板 + localStorage 管理 + API 调用；
  `h5.html` 加一行 `<script>` 引用（版本参数 `?v=1`）。
- CSS 就近写在 h5-chatbot.js 注入的 `<style>` 里（组件自包含，不污染 h5 主题样式表）。
- localStorage 键：`wxyd-chatbot-{userId}`（对话文件夹）、`wxyd-chatbot-pos`（球位置）。

## 验收

1. 登录 H5 → 右下角见机器人球；拖动到左边刷新后位置保留。
2. 点球开面板 → 新建对话 → 提问 → 收到回答；追问「上面说的第一个是啥」能理解上下文。
3. 新建第二个对话互不串；删除对话即时消失。
4. 退出登录后历史仍在但不串到别的账号（按 userId 键隔离）。
5. `wxyd.chatbot.gateway-key` 留空时提问返回明确错误提示，不抛 500 栈。
6. 问「今天几号/星期几」直接答对（system 注入服务端时钟），不反问日期。
7. 问「广州今天天气」：服务端日志出现 `tool=search_web` 与 `tool=fetch_page`（打开天气页读实况），
   回复含温度/天气状况与来源描述；搜索全挂时如实说明而非编造。
8. `wxyd.chatbot.web-search=false` 时日志 tools=0，日期类问题仍答对，天气类问题如实说无法查询。

## 留给实现者

- SVG 图标直接内联进 h5-chatbot.js（可复用为面板头部图标）。
- 拖动兼容 touch + mouse（H5 手机为主，桌面浏览器调试也要能用）。
- 免费模型：Key 建议绑免费模型（配置说明里写明），避免用户聊天烧积分。
