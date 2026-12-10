# PC 桌面版聊天机器人（复用 H5 组件）— 短设计（2026-12-10）

## 意图与动机

PC 桌面版（`api.html` 工作台）也挂上和小泽 H5 一样的聊天机器人：悬浮球 + 对话面板 +
全屏 + 删除确认 + SMIL 动态形象。复用已验证的 H5 组件，逻辑单份两平台共用。

## 方案取舍

| 决策点 | 选择 | 舍弃的替代 | 理由 |
|--------|------|-----------|------|
| 代码组织 | 把 `h5-chatbot.js` 重构为**平台无关自包含组件**（沿用文件名），H5/PC 同引一份 | 复制一份 `pc-chatbot.js` 独立改 | 依赖本来就薄（4 个全局），剥离后加功能只改一处；复制版长期两份维护必漂移 |
| 依赖剥离 | 组件内部自带 `esc`（IIFE 私有）、`postJSON`（`$.ajax` 直发 + `X-Requested-With` 头）、userId 惰性调 `user/info` 缓存 | 继续要求宿主提供全局 | PC 的 `index.js` 只有 `escHtml` 无 `api/postJSON`/`H5State`；自带后宿主零要求 |
| userId 获取 | 首次发消息前 `$.get('user/info')` 取 `res.body.id` 缓存于组件闭包；请求失败按 userId=null 兜底（存储键退化共享） | 复制 h5.js 的状态机 | 组件只需一个 id 做 localStorage 隔离，不值得引整套状态 |
| localStorage key | 沿用 `wxyd-chatbot-{userId}` 不变 | PC 用独立 `wxyd-pc-chatbot-` 前缀 | 同设备双页面（api.html + h5.html 同浏览器）共享同一份历史 =「同一个机器人」的直觉；不同设备本就不互通 |
| 全屏 | PC 同样支持 ⛶/双击标题栏（既有逻辑原样继承） | PC 只保留按钮 | 逻辑已有，双击在 PC 桌面浏览器更自然 |
| 拖动/吸附 | 原样继承（touch+mouse 双轨已兼容 PC 鼠标） | PC 单独简化 | 代码已双轨 |
| api.html 引入 | `</div>` 主容器后、其它业务 js 之前加 `<script src="Assets/js/h5-chatbot.js?v=3">` | 动态加载 | 静态引用与其它 js 一致 |

## 关键实现点

1. **头部注释改写**：声明「平台无关：自带 esc/postJSON/userId，宿主只需 jQuery」。
2. **内部工具函数**（IIFE 私有，不污染全局，不与 h5.js 冲突）：
   - `esc(s)` —— 照 h5.js:40 实现
   - `postJSON(url, body)` —— `$.ajax({type:'POST', contentType:'application/json',
     headers:{'X-Requested-With':'XMLHttpRequest'}, data: JSON.stringify({body: body})})`
     （`X-Requested-With` 让 AuthInterceptor 回 401 JSON 而非登录页重定向，两端行为一致）
3. **`storeKey()` 改造**：`STORE_PREFIX + getUserId()`；`getUserId()` 惰性取缓存，
   无缓存时发起 `$.get('user/info')`（`.do` 后缀由 api-suffix.js 自动加），缓存 `res.body.id`；
   **返回值可能尚未就绪** → `loadConvs/saveConvs` 在 userId 未缓存前不读写，
   `openPanel` 时若 userId 未就绪先挂起渲染、`user/info` 返回后再加载（球仍可拖动，
   面板打开瞬间显示空态后填充）。
4. **发送时序**：`send()` 前 `ensureUserId()`（Promise/回调）——首条消息也不会因
   userId 未就绪而写错存储键。
5. **PC 视觉适配**：面板尺寸微调 `width:min(92vw,380px);height:min(70vh,560px)`
   （H5 是 360/520，PC 屏幕稍大一点更舒展；其余样式不动，主题变量两端同名）。
6. **h5.html 引用升 `?v=3`**（文件内容变了），api.html 新引 `?v=3`。

## 非目标

- 不改后端（`POST chatbot/chat` 两端通用）。
- 不做多端历史同步（localStorage 本就不跨设备）。
- 不动 index.js/其它业务 js。

## 验收

1. PC 登录 → `api.html` 右下角见小泽悬浮球（眼睛动/头摇），可拖动、贴边吸附、
   刷新位置保留。
2. 点球开面板（PC 尺寸），标题「小泽」；提问收到回答；面板空态/头像动画正常。
3. ⛶/双击标题栏全屏往返，退出后面板回到球旁（审查修复后的定位逻辑）。
4. 删除对话弹确认框，确认才删。
5. 同浏览器先在 H5 问一句 → 打开 PC api.html → 历史里能看到同一段对话
   （localStorage 按 userId 共享）；反之亦然。
6. H5 页全量回归无回归（v=3 强刷）：动画/全屏/删除确认/对话收发全部照旧。
7. PC 未登录态（session 过期）发消息：401 JSON 处理显示「请先登录」，不跳登录页覆盖工作台。
