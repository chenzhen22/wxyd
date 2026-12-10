# PC 桌面版聊天机器人（组件平台无关化）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 把 `h5-chatbot.js` 重构为平台无关自包含组件，PC 工作台 `api.html` 引入同一个小泽机器人。

**Architecture:** 组件 IIFE 内部自带 `esc`/`postJSON`/`getUserId`（惰性 `user/info`），`storeKey()` 从 `window.H5State.userId` 改为内部 `getUserId()`；`api.html` 静态引入同文件（`?v=3`），`h5.html` 版本号同步升。全部聊天逻辑/样式/动画零改动。

**Tech Stack:** jQuery 3.7.1（两页均已加载），无新依赖。

**Spec:** `docs/superpowers/specs/2026-12-10-pc-chatbot-design.md`

## Global Constraints

- 纯前端改动：不碰 Java、不新增依赖、不动 index.js/其它业务 js。
- 聊天逻辑（收发/渲染/拖动/全屏/删除确认/SMIL 动画）行为零变化。
- localStorage key 沿用 `wxyd-chatbot-{userId}`（H5/PC 同浏览器共享历史）。
- PC 面板尺寸：`width:min(92vw,380px);height:min(70vh,560px)`（H5 尺寸 360/520 改为按平台：PC 加宽，实现用 CSS 媒体查询 `@media (hover:hover) and (pointer:fine)` 区分——hover 设备=PC）。
- `user/info` 请求失败（未登录/401）不阻塞球渲染，userId 记 null。
- 两处 script 版本参数均升 `?v=3`。

## Review Focus

- `user/info` 未返回时用户已点球开面板 → 面板显示空态而非报错，返回后自动填充列表
- 401（session 过期）后发消息 → 显示「请先登录」，页面不被重定向覆盖（`X-Requested-With` 头必须带）
- PC 面板在窄窗口（<400px）：`92vw` 上限保证不出屏
- H5 回归：`h5.js` 的 `esc/postJSON` 全局与组件内部私有同名函数无冲突（IIFE 隔离）
- `user/info` 响应体结构：`res.body.id`（对照 home.js:34 的用法），不存在时兜底 'null' 字面量键

---

### Task 1: 组件平台无关化（h5-chatbot.js）

**Files:**
- Modify: `app/src/main/resources/static/Assets/js/h5-chatbot.js`（头部注释 :1-7、storeKey :118、面板尺寸 CSS :51、send 内 postJSON 调用 :257）

**Interfaces:**
- Produces: 组件内部 `getUserId()`（Number|null，惰性缓存）、`esc(s)`/`postJSON(url, body)`（IIFE 私有）；对外行为不变（仍是无导出 IIFE）。

- [ ] **Step 1: 改头部注释 + 注入私有工具函数**

头部注释（:1-7）改为声明平台无关（自带 esc/postJSON/userId，宿主只需 jQuery）。IIFE 内常量区后加：

```js
/* ---------- 平台无关工具（不依赖宿主全局；与 h5.js 的同名全局互不干扰） ---------- */

/** HTML 转义（照 h5.js esc 实现，IIFE 私有） */
function esc(s) {
    return s == null ? '' : String(s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

/** POST {body:{...}} 包裹的 Result 类接口；X-Requested-With 使拦截器回 401 JSON 而非重定向 */
function postJSON(url, body) {
    return $.ajax({
        url: url, type: 'POST', contentType: 'application/json', dataType: 'json',
        headers: { 'X-Requested-With': 'XMLHttpRequest' },
        data: JSON.stringify(body == null ? {} : { body: body })
    });
}

var _userId = undefined; // undefined=未探测，null=已探测但拿不到（未登录/接口失败）

/** 惰性获取当前用户 id（user/info 的 res.body.id），缓存于闭包 */
function getUserId() { return _userId === undefined ? null : _userId; }

/** 首次探测 userId：成功缓存数字；失败缓存 null（存储键退化为共享 'null'）。
 *  done/fail 都调 notify，调用方据此决定何时加载历史 */
function ensureUserId(notify) {
    if (_userId !== undefined) { if (notify) notify(); return; }
    $.get('user/info').done(function (res) {
        _userId = (res && res.body && typeof res.body.id === 'number') ? res.body.id : null;
    }).fail(function () { _userId = null; }).always(function () { if (notify) notify(); });
}
```

- [ ] **Step 2: storeKey 改 getUserId**

`:118` `function storeKey() { return STORE_PREFIX + window.H5State.userId; }` →
`function storeKey() { return STORE_PREFIX + getUserId(); }`

- [ ] **Step 3: openPanel 挂起加载（userId 未就绪时）**

openPanel 现直接 `loadConvs(); if (!currentId) createConv();`。改为：先 `ensureUserId(function () { if (panelOpen) { loadConvs(); if (!currentId) createConv(); renderHead(); renderList(); renderMsgs(); } })`，随后若无缓存 userId（`getUserId() === null && _userId === undefined`）仅渲染空态占位（`renderMsgs()` 渲染 ICON 空态、列表显示「加载中…」）；userId 已就绪（`_userId !== undefined`）走原同步路径不变。

- [ ] **Step 4: PC 面板尺寸（CSS 媒体查询区分平台）**

`:51` 尺寸行改为：

```css
width:min(92vw,380px);height:min(70vh,560px);
```

并在 CSS 常量里补一条（媒体查询放 `@media (max-width:360px)` 同级）：
`@media (hover:hover) and (pointer:coarse){#cbPanel{width:min(92vw,360px);height:min(70vh,520px);}}`
（触摸设备回落 H5 原尺寸；桌面 hover 设备用新尺寸。）

- [ ] **Step 5: send() 内 postJSON 调用确认**

组件内 `postJSON('chatbot/chat', ...)`（:257）现在解析到 IIFE 私有版——检查无 `window.postJSON` 残留引用即可，行为不变。

- [ ] **Step 6: 静态验证**

Run: `node --check h5-chatbot.js` + grep 断言
Expected: 语法 OK；`window.H5State` 零残留；`esc(` 调用全部解析到私有版（IIFE 内无 window.esc）。

- [ ] **Step 7: 浏览器验证（H5 无回归）**

强刷 h5.html（devtools disable cache），完整走一遍：拖球/开面板/收发/全屏往返/删除确认/动画。
Expected: 全部照旧；devtools console 无 `esc is not defined` 等错误。

- [ ] **Step 8: Commit**

```bash
git add app/src/main/resources/static/Assets/js/h5-chatbot.js
git commit -m "refactor(h5): 小泽组件平台无关化 —— 自带 esc/postJSON/userId，脱离 h5.js 依赖"
```

### Task 2: PC 接入（api.html）+ 版本参数

**Files:**
- Modify: `app/src/main/resources/static/api.html:1284`（batchtask.js 行后加一行）
- Modify: `app/src/main/resources/static/h5.html:189`（?v=2 → ?v=3）

**Interfaces:**
- Consumes: Task 1 的平台无关组件（宿主只需 jQuery）。

- [ ] **Step 1: api.html 引入组件**

`:1284`（batchtask.js 行）后加：

```html
<script src="Assets/js/h5-chatbot.js?v=3" type="text/javascript"></script>
```

- [ ] **Step 2: h5.html 版本参数升 v=3**

`:189` `?v=2` → `?v=3`。

- [ ] **Step 3: 浏览器验证（PC）**

登录 PC → api.html：悬浮球出现（右下角）、动画正常；点开面板提问收到回答；全屏往返；删除确认；窄窗口（拖窄 <400px）面板不出屏。**同浏览器 H5 历史互通**：先在 H5 问一句 → 刷新 api.html 面板 → 看到同一段对话。
Expected: 全部成立；session 过期场景（手动删 cookie）发消息显示「请先登录」且工作台不被重定向。

- [ ] **Step 4: Commit**

```bash
git add app/src/main/resources/static/api.html app/src/main/resources/static/h5.html
git commit -m "feat(pc): 桌面工作台接入小泽机器人（与 H5 共用组件与历史）"
```

## 收尾

- [ ] README 功能表聊天机器人行补「PC 桌面版同款」；两份设计文档（H5 打磨 + PC 接入）核对无过时描述
- [ ] 纯静态改动无需编译；提醒部署静态资源 + 强刷
