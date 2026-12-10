# H5 聊天机器人打磨（小泽动态形象/全屏/删除确认）实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 给 H5 悬浮聊天机器人加 SMIL 动态形象（眼睛瞪大/摇头）、定名「小泽」、面板全屏（按钮+双击标题栏）、删除对话确认。

**Architecture:** 全部改动集中在自包含的 `h5-chatbot.js` IIFE 内：ICON_SVG 内嵌 SMIL 动画（悬浮球/面板头像/空态共用）；全屏是面板上的一个 `.cb-full` class，按钮与双击标题栏只 toggle 它；删除确认复用 h5.js 全局 `confirm(msg, onOk)`。

**Tech Stack:** 原生 SVG SMIL + jQuery 3.7.1（既有），无新依赖。

**Spec:** `docs/superpowers/specs/2026-12-10-h5-chatbot-polish-design.md`

## Global Constraints

- 纯前端改动：不碰 Java，不新增依赖，不写后端接口。
- 动画必须是 SMIL（`<animate>`/`<animateTransform>`）内联进 `ICON_SVG` 常量，不用 CSS keyframes 驱动 SVG 子元素。
- 命名一律「小泽」；不出现「小助手」残留。
- 拖动逻辑（bindDrag）、聊天流（send）、localStorage 结构不得改变行为。
- 全屏用 `100dvh` 且需兼容无 dvh 的 WebView（`100vh` 兜底，写两行 CSS）。
- 双击用 300ms 内两次 click 自实现，不用原生 dblclick。
- h5.html 的 script 版本参数 `?v=1` → `?v=2`。

## Review Focus

- 触屏双击标题栏：浏览器会把 touch 合成为兼容 mouse 事件 —— 双击会不会触发两次 toggle？（球拖动已有 lastTouchEnd 防御先例；标题栏双击只绑 click，click 在移动端单次触发，但需实测确认不重复 toggle）
- 双击标题栏与 ✕ 按钮冲突：点 ✕ 算不算双击的一部分？（✕ click 必须 stopPropagation，否则快速点两次 ✕ 会把面板切全屏）
- 全屏态下 openPanel 的球旁定位代码会覆盖 .cb-full 的 inset —— 切全屏时必须跳过定位或切回时恢复
- SMIL 属性动画的 `attributeName="r"` 在 `<circle>` 上 iOS Safari 兼容（iOS ≥12 支持 SMIL，但 `calcMode="spline"` 老版本个别异常 —— 用默认线性避免）
- 删除确认对话标题含引号/尖括号：confirm 内部 esc() 了 msg，但标题拼接进字符串前不能再手动 esc（双重转义显示成 &quot;）

## Task 1: ICON_SVG 动态化 + 小泽命名

**Files:**
- Modify: `app/src/main/resources/static/Assets/js/h5-chatbot.js:13-28`（ICON_SVG）、`:375`（tooltip）、`:378`（头部名）、`:182,190`（空态文案）

**Interfaces:**
- Produces: `ICON_SVG`（含 SMIL 动画版本），Task 2/3 直接沿用现有引用点（悬浮球 init、面板头部、renderMsgs 空态），无签名变化。

- [ ] **Step 1: 改 ICON_SVG —— 头部 `<g>` 分组 + 眼睛动画 + 摇头动画**

头部结构（天线 line、天线球 circle、身体 rect、面板 rect、左右眼 4 circle、腮 2 ellipse、嘴 path）全部包进 `<g class="cb-head-g">`；两个眼白 circle（现 r=4.2）加：

```xml
<animate attributeName="r" values="4.2;5.4;4.2;4.2" keyTimes="0;0.15;0.3;1" dur="4s" repeatCount="indefinite"/>
```

高光（r=1.5）同步 `values="1.5;1.9;1.5;1.5"` 同 keyTimes；头部 `<g>` 加：

```xml
<animateTransform attributeName="transform" type="rotate"
  values="0 32 36;-4 32 36;4 32 36;-3 32 36;0 32 36;0 32 36"
  keyTimes="0;0.06;0.12;0.18;0.24;1" dur="6s" repeatCount="indefinite"/>
```

rotate 写 `角度 cx cy` 形式绕 (32,36) 转，不依赖 transform-origin。嘴/腮不参与眨眼但随头摆（在 g 内）。

- [ ] **Step 2: 命名改「小泽」**

- `:375` `title="小助手"` → `title="小泽"`
- `:378` `<div class="cb-head-name">小助手</div>` → `小泽`；副标题改 `我是小泽 · 有问必答`
- `:182,190` 空态 `问我任何问题～` → `我是小泽，问我任何问题～`（两处渲染函数都有）

- [ ] **Step 3: 浏览器验证**

Run: 打开 H5 页面（本机 devtools 或手机），观察悬浮球
Expected: 眼睛 4s 周期瞪大回缩、头部 6s 周期轻摆一次；拖动球时动画继续；面板头像/空态同步在动

- [ ] **Step 4: Commit**

```bash
git add app/src/main/resources/static/Assets/js/h5-chatbot.js
git commit -m "feat(h5): 小泽动态形象 —— SMIL 眨眼瞪大 + 摇头，命名改小泽"
```

## Task 2: 面板全屏（按钮 + 双击标题栏）

**Files:**
- Modify: `app/src/main/resources/static/Assets/js/h5-chatbot.js`（CSS 常量、openPanel、closePanel、init 事件绑定、头部 DOM）

**Interfaces:**
- Consumes: Task 1 的头部 DOM（按钮插在其后）。
- Produces: `toggleFull()`（切换 `.cb-full` + 按钮/状态），CSS class `.cb-full`。

- [ ] **Step 1: CSS 加 .cb-full**

CSS 常量末尾（`@media` 前）追加：

```css
#cbPanel.cb-full{position:fixed;left:0!important;top:0!important;width:100vw;height:100vh;height:100dvh;border-radius:0;}
#cbPanel.cb-full .cb-msg{max-width:76%;}
.cb-fullbtn{flex:0 0 auto;width:28px;height:28px;border:none;border-radius:8px;background:transparent;color:var(--text-3);font-size:14px;cursor:pointer;}
.cb-head{cursor:default;}
```

（`!important` 压过 openPanel 内联 left/top；两条 height 是 dvh 兜底顺序。）

- [ ] **Step 2: 头部 DOM 加全屏按钮**

头部（`:377-380` 区域）在 `.cb-head-cur` 之后、✕ 之前插 `<button class="cb-fullbtn" id="cbFull" title="全屏">⛶</button>`。

- [ ] **Step 3: JS toggleFull + 双击检测**

init 里加：

```js
var lastHeadClick = 0;
function toggleFull() {
    var full = $('#cbPanel').toggleClass('cb-full').hasClass('cb-full');
    $('#cbFull').text(full ? '⤡' : '⛶').attr('title', full ? '退出全屏' : '全屏');
    if (full) $('#cbPanel').css({ left: '0', top: '0' }); else $('#cbPanel').css({ left: '', top: '' });
}
$('#cbFull').on('click', function (e) { e.stopPropagation(); toggleFull(); });
$('#cbClose').on('click', function (e) { e.stopPropagation(); closePanel(); });
$('.cb-head').on('click', function (e) {
    if ($(e.target).closest('button').length) return; // ✕/⛶ 不算双击
    var now = Date.now();
    if (now - lastHeadClick < 300) { lastHeadClick = 0; toggleFull(); return; }
    lastHeadClick = now;
});
```

- [ ] **Step 4: openPanel 全屏态跳过定位**

openPanel 里定位代码包一层：`if (!$('#cbPanel').hasClass('cb-full')) { ...原定位... }`（全屏时保留上次 exit 时清掉的 inline 样式即可，.cb-full 的 inset:0!important 已覆盖）。

- [ ] **Step 5: 浏览器验证**

Expected: ⛶ 点击铺满全屏（图标变 ⤡），再点或 ✕ 关闭退出；双击标题栏切全屏/切回；快速双击 ✕ 不触发全屏；桌面浏览器同样生效；暗/亮主题边框正常。

- [ ] **Step 6: Commit**

```bash
git add app/src/main/resources/static/Assets/js/h5-chatbot.js
git commit -m "feat(h5): 小泽面板全屏 —— ⛶ 按钮 + 双击标题栏切换"
```

## Task 3: 删除确认 + 版本参数

**Files:**
- Modify: `app/src/main/resources/static/Assets/js/h5-chatbot.js:418-422`（删除委托）
- Modify: `app/src/main/resources/static/h5.html:189`

**Interfaces:**
- Consumes: h5.js 全局 `confirm(msg, onOk)`（h5.js:76，内部已 esc）。

- [ ] **Step 1: 删除点击走 confirm**

`:418-422` 的 `.cb-conv-del` 委托回调改为：

```js
$('#cbConvList').on('click', '.cb-conv-del', function (e) {
    e.stopPropagation();
    var id = $(this).data('del');
    var c = null;
    for (var i = 0; i < convs.length; i++) if (convs[i].id === id) { c = convs[i]; break; }
    var title = (c && c.title) || '新对话';
    window.confirm('确定删除对话「' + title + '」？删除后不可恢复。', function () {
        deleteConv(id);
        renderHead(); renderList(); renderMsgs();
    });
});
```

（显式 `window.confirm` 防与原生 confirm 混淆——h5.js 里定义的同名全局，浏览器里 `confirm` 裸调用有被覆盖歧义。）

- [ ] **Step 2: h5.html 版本参数**

`:189` `?v=1` → `?v=2`。

- [ ] **Step 3: 浏览器验证**

Expected: 点 🗑 弹「确定删除对话「xx」？删除后不可恢复。」（h5 风格对话框）；取消无动作；确认后对话消失且 currentId 落到下一个；标题含特殊字符（如 `"` `<`）显示正常不双重转义。

- [ ] **Step 4: Commit**

```bash
git add app/src/main/resources/static/Assets/js/h5-chatbot.js app/src/main/resources/static/h5.html
git commit -m "feat(h5): 小泽删除对话确认框 + 脚本版本参数 v2"
```

## 收尾

- [ ] 全量手工回归：设计文档验收清单 1-5 逐条过（含拖动球/暗亮主题/刷新后动画）
- [ ] 纯静态改动无需编译；提交后提醒用户部署静态资源并强刷（v=2 已带缓存穿透）
