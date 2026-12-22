/* ============================================================
   小泽聊天机器人（平台无关组件：H5 h5.html 与 PC api.html 共用）
   宿主只需 jQuery（$）：esc/postJSON/userId 均由组件自带（IIFE 私有，
   与 h5.js 的同名全局互不干扰）；userId 惰性调 user/info 缓存。
   自包含注入：样式/图标/DOM 全部动态生成，不污染宿主样式表。
   对话历史存 localStorage（按 userId 键隔离，同浏览器双页面共享），
   多轮上下文随请求携带（服务端不持久化）；后端 POST chatbot/chat（Session 鉴权）。
   ============================================================ */
(function () {
    'use strict';

    /* ---------- 常量 ---------- */

    /** 机器人图标（变体 A：白球托底 + 蓝色圆头，原创 SVG）。
     *  SMIL 动态形象：眼睛 4s 周期瞪大回缩、头部 6s 周期轻摇一次（rotate 绕 32,36，
     *  不依赖 transform-origin，兼容老 WebView）；悬浮球/面板头像/空态三处共用。 */
    var ICON_SVG = '<svg viewBox="0 0 64 64" xmlns="http://www.w3.org/2000/svg" aria-hidden="true">' +
        '<defs><linearGradient id="cbBody" x1="0" y1="0" x2="0" y2="1">' +
        '<stop offset="0" stop-color="#62ADFF"/><stop offset="1" stop-color="#3D7FFF"/></linearGradient></defs>' +
        '<rect x="5.5" y="29" width="4.5" height="11" rx="2.2" fill="#3D7FFF"/>' +
        '<rect x="54" y="29" width="4.5" height="11" rx="2.2" fill="#3D7FFF"/>' +
        '<g>' +
        '<animateTransform attributeName="transform" type="rotate" ' +
        'values="0 32 36;-4 32 36;4 32 36;-3 32 36;0 32 36;0 32 36" ' +
        'keyTimes="0;0.06;0.12;0.18;0.24;1" dur="6s" repeatCount="indefinite"/>' +
        '<line x1="32" y1="9" x2="32" y2="17" stroke="#3D7FFF" stroke-width="2.6" stroke-linecap="round"/>' +
        '<circle cx="32" cy="7" r="3.6" fill="#FFB13D"/><circle cx="30.9" cy="5.9" r="1.1" fill="#FFE0AC"/>' +
        '<rect x="9.5" y="16.5" width="45" height="39" rx="15" fill="url(#cbBody)"/>' +
        '<rect x="15.5" y="22.5" width="33" height="27" rx="11" fill="#FFFFFF" opacity="0.95"/>' +
        '<circle cx="25.2" cy="33.4" r="4.2" fill="#2B5A9E">' +
        '<animate attributeName="r" values="4.2;5.4;4.2;4.2" keyTimes="0;0.15;0.3;1" dur="4s" repeatCount="indefinite"/></circle>' +
        '<circle cx="38.8" cy="33.4" r="4.2" fill="#2B5A9E">' +
        '<animate attributeName="r" values="4.2;5.4;4.2;4.2" keyTimes="0;0.15;0.3;1" dur="4s" repeatCount="indefinite"/></circle>' +
        '<circle cx="26.7" cy="31.8" r="1.5" fill="#FFFFFF">' +
        '<animate attributeName="r" values="1.5;1.9;1.5;1.5" keyTimes="0;0.15;0.3;1" dur="4s" repeatCount="indefinite"/></circle>' +
        '<circle cx="40.3" cy="31.8" r="1.5" fill="#FFFFFF">' +
        '<animate attributeName="r" values="1.5;1.9;1.5;1.5" keyTimes="0;0.15;0.3;1" dur="4s" repeatCount="indefinite"/></circle>' +
        '<ellipse cx="20.6" cy="39.6" rx="2.7" ry="1.7" fill="#FFB3C1" opacity="0.85"/>' +
        '<ellipse cx="43.4" cy="39.6" rx="2.7" ry="1.7" fill="#FFB3C1" opacity="0.85"/>' +
        '<path d="M27.5 39.8 Q32 44.2 36.5 39.8" stroke="#2B5A9E" stroke-width="2.3" fill="none" stroke-linecap="round"/>' +
        '</g>' +
        '</svg>';

    /* 薄荷账分类（8 类，与 h5-bohe.js / Android 对齐；组件自包含，PC 无 h5-bohe.js 也能用） */
    var BOHE_CATS = {
        food: { label: '餐饮', icon: '🍜' },
        transport: { label: '交通', icon: '🚌' },
        shop: { label: '购物', icon: '🛍️' },
        house: { label: '居住', icon: '🏠' },
        fun: { label: '娱乐', icon: '🎮' },
        medical: { label: '医疗', icon: '💊' },
        study: { label: '教育', icon: '📚' },
        other: { label: '其他', icon: '📦' }
    };
    function boheCat(key) { return BOHE_CATS[key] || BOHE_CATS.other; }
    function boheYuan(fen) { return (Math.round(Number(fen || 0)) / 100).toFixed(2); }
    function todayStr() {
        var d = new Date();
        function p(i) { return String(i).padStart(2, '0'); }
        return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate());
    }

    var STORE_PREFIX = 'wxyd-chatbot-';       // + userId（null 也作字面量 'null'）
    var POS_KEY = 'wxyd-chatbot-pos';
    var PANEL_POS_KEY = 'wxyd-chatbot-panel-pos'; // 聊天面板手动拖动后的位置
    var TITLE_MAX = 12;                        // 首轮提问取前 N 字做标题
    var SEND_CONTEXT = 30;                     // 每次请求携带的最近消息条数
    var STORE_LIMIT = 4 * 1024 * 1024;         // localStorage 容量防御（>4MB 丢最旧对话）
    var BALL_MARGIN = 12;                      // 吸附后距边缘 px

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

    /** 当前用户 id（探测完成前返回 null，存储键暂时退化共享） */
    function getUserId() { return _userId === undefined ? null : _userId; }

    /** 首次探测 userId（user/info 的 res.body.id）：成功缓存数字，失败缓存 null。
     *  done/fail 都回调 notify，调用方据此决定何时加载历史。
     *  在途去重：探测中再次调用不发重复请求，回调排入等待队列一起触发 */
    var _uidWaiters = [];
    function ensureUserId(notify) {
        if (_userId !== undefined) { if (notify) notify(); return; }
        if (notify) _uidWaiters.push(notify);
        if (_uidPending) return;
        _uidPending = true;
        $.get('user/info').done(function (res) {
            _userId = (res && res.body && typeof res.body.id === 'number') ? res.body.id : null;
        }).fail(function () { _userId = null; }).always(function () {
            _uidPending = false;
            var ws = _uidWaiters; _uidWaiters = [];
            for (var i = 0; i < ws.length; i++) ws[i]();
        });
    }
    var _uidPending = false;

    /** 平台无关确认框：H5 用 h5.js 的双参 confirm(msg, onOk)；PC 无 h5.js，落到
     *  原生 confirm（忽略第二参、返回 boolean）——按参数个数探测，两参签名走回调，
     *  否则按原生返回值执行 onOk（照 group-chat.js gcConfirm 三段式）。 */
    function cbConfirm(msg, onOk) {
        if (typeof window.confirm === 'function' && window.confirm.length === 2) {
            window.confirm(msg, onOk);
        } else if (window.confirm(msg)) {
            onOk();
        }
    }

    /* ---------- 状态 ---------- */

    var convs = [];        // [{id,title,messages:[{role,content}],createdAt,updatedAt}] 新的在前
    var currentId = null;  // 当前打开的对话
    var panelOpen = false;
    var sending = false;

    /* ---------- 样式注入（主题变量随 [data-theme] 自动切换，不手写暗色分支） ---------- */

    var CSS = '#cbBall{position:fixed;width:56px;height:56px;border-radius:50%;background:#fff;' +
        'box-shadow:0 4px 14px rgba(30,80,180,.28);display:flex;align-items:center;justify-content:center;' +
        'cursor:pointer;z-index:40;touch-action:none;user-select:none;-webkit-user-select:none;transition:box-shadow .2s;}' +
        '#cbBall:active{box-shadow:0 6px 18px rgba(30,80,180,.4);}' +
        '#cbBall svg{width:42px;height:42px;pointer-events:none;}' +
        '#cbPanel{position:fixed;width:min(92vw,380px);height:min(70vh,560px);border-radius:16px;' +
        'background:var(--glass-3);backdrop-filter:blur(18px);-webkit-backdrop-filter:blur(18px);' +
        'border:1px solid var(--border-2);display:none;flex-direction:column;overflow:hidden;' +
        'box-shadow:0 12px 40px rgba(0,0,0,.35);z-index:45;}' +
        '#cbPanel.open{display:flex;}' +
        '.cb-head{flex:0 0 auto;display:flex;align-items:center;gap:8px;padding:10px 12px;' +
        'border-bottom:1px solid var(--border-2);}' +
        '.cb-head svg{width:30px;height:30px;flex:0 0 auto;}' +
        '.cb-head-title{flex:1 1 auto;min-width:0;}' +
        '.cb-head-name{font-size:14px;font-weight:600;color:var(--text-1);}' +
        '.cb-head-sub{font-size:11px;color:var(--text-5);}' +
        '.cb-head-cur{font-size:12px;color:var(--text-4);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;max-width:110px;}' +
        '.cb-close{flex:0 0 auto;width:28px;height:28px;border:none;border-radius:8px;background:transparent;' +
        'color:var(--text-3);font-size:16px;cursor:pointer;}' +
        '.cb-body{flex:1 1 auto;display:flex;min-height:0;}' +
        '.cb-drawer{flex:0 0 auto;width:104px;border-right:1px solid var(--border-2);display:flex;flex-direction:column;min-height:0;}' +
        '.cb-drawer-head{flex:0 0 auto;display:flex;align-items:center;justify-content:space-between;' +
        'padding:8px 8px 6px;font-size:12px;color:var(--text-4);}' +
        '.cb-drawer-head span{color:var(--text-5);}' +
        '.cb-new{flex:0 0 auto;width:24px;height:24px;line-height:22px;text-align:center;border:none;border-radius:8px;' +
        'background:var(--accent-soft);color:var(--accent);font-size:15px;cursor:pointer;padding:0;}' +
        '.cb-convlist{flex:1 1 auto;overflow-y:auto;padding:0 6px 8px;}' +
        '.cb-conv{position:relative;padding:7px 6px;border-radius:8px;cursor:pointer;margin-bottom:4px;}' +
        '.cb-conv.active{background:var(--accent-soft);}' +
        '.cb-conv-title{font-size:12px;color:var(--text-1);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;padding-right:16px;}' +
        '.cb-conv-sub{font-size:10px;color:var(--text-5);white-space:nowrap;overflow:hidden;text-overflow:ellipsis;margin-top:2px;}' +
        '.cb-conv-del{position:absolute;top:4px;right:2px;width:20px;height:20px;line-height:18px;text-align:center;' +
        'border:none;border-radius:6px;background:transparent;color:var(--text-5);font-size:12px;cursor:pointer;padding:0;}' +
        '.cb-chat{flex:1 1 auto;display:flex;flex-direction:column;min-width:0;min-height:0;}' +
        '.cb-msgs{flex:1 1 auto;overflow-y:auto;padding:12px 10px;display:flex;flex-direction:column;gap:8px;}' +
        '.cb-msg{max-width:82%;padding:8px 10px;border-radius:12px;font-size:13px;line-height:1.55;word-break:break-word;white-space:pre-wrap;}' +
        '.cb-msg.user{align-self:flex-end;background:#3D7FFF;color:#fff;border-bottom-right-radius:4px;}' +
        '.cb-msg.assistant{align-self:flex-start;background:var(--glass-2);color:var(--text-1);border-bottom-left-radius:4px;}' +
        '.cb-msg.error{align-self:flex-start;background:rgba(245,87,108,.12);color:#f5576c;border-bottom-left-radius:4px;}' +
        '.cb-msg .cb-cursor{display:inline-block;width:7px;height:14px;background:var(--text-4);vertical-align:-2px;' +
        'margin-left:2px;animation:cbBlink 1s steps(2) infinite;}' +
        '@keyframes cbBlink{50%{opacity:0;}}' +
        '.cb-empty{margin:auto;text-align:center;color:var(--text-5);font-size:12px;}' +
        '.cb-empty .cb-empty-ico{width:56px;height:56px;margin:0 auto 8px;opacity:.85;}' +
        '.cb-inputbar{flex:0 0 auto;display:flex;gap:8px;align-items:flex-end;padding:8px;border-top:1px solid var(--border-2);}' +
        '.cb-input{flex:1 1 auto;resize:none;border:1px solid var(--border-2);background:var(--glass-1);' +
        'color:var(--text-1);border-radius:10px;padding:8px 10px;font-size:13px;line-height:1.4;max-height:96px;outline:none;}' +
        '.cb-send{flex:0 0 auto;border:none;border-radius:10px;background:#3D7FFF;color:#fff;font-size:13px;' +
        'padding:8px 14px;cursor:pointer;}' +
        '.cb-send:disabled{opacity:.5;cursor:default;}' +
        '#cbPanel.cb-full{position:fixed;left:0!important;top:0!important;width:100vw;height:100vh;height:100dvh;border-radius:0;' +
        'z-index:200;}' + /* PC(api.html) fixed 顶栏 z-index:99、高 60px 会盖住全屏面板标题栏——还原/关闭按钮点不到，必须压过顶栏 */
        '#cbPanel.cb-full .cb-msg{max-width:76%;}' +
        '.cb-fullbtn{flex:0 0 auto;width:28px;height:28px;border:none;border-radius:8px;background:transparent;' +
        'color:var(--text-3);font-size:14px;cursor:pointer;}' +
        '.cb-head{cursor:move;touch-action:none;-webkit-tap-highlight-color:transparent;}' +
        '@media (hover:none) and (pointer:coarse){#cbPanel{width:min(92vw,360px);height:min(70vh,520px);}}' +
        '@media (max-width:360px){.cb-drawer{width:88px;}}' +
        '.cb-bill{display:flex;flex-direction:column;gap:6px;}' +
        '.cb-bill-title{font-size:12px;font-weight:600;color:var(--text-4);}' +
        '.cb-bill-row{display:flex;align-items:center;justify-content:space-between;gap:8px;}' +
        '.cb-bill-cat{font-size:14px;color:var(--text-1);}' +
        '.cb-bill-amt{font-size:16px;font-weight:700;color:var(--accent,#3D7FFF);}' +
        '.cb-bill-note{font-size:12px;color:var(--text-5);}' +
        '.cb-bill-actions{display:flex;gap:8px;margin-top:2px;}' +
        '.cb-bill-btn{flex:1 1 auto;border:none;border-radius:8px;padding:6px 10px;font-size:13px;cursor:pointer;}' +
        '.cb-bill-cancel{background:var(--glass-1);color:var(--text-3);}' +
        '.cb-bill-ok{background:#3D7FFF;color:#fff;}' +
        '.cb-bill-del{background:#f5576c;color:#fff;}' +
        '.cb-bill-done{font-size:13px;color:var(--accent,#3eb575);padding:2px 0;}' +
        '.cb-bill-done.cb-bill-canceled{color:var(--text-5);}';

    /* ---------- localStorage ---------- */

    function storeKey() { return STORE_PREFIX + getUserId(); }

    function loadConvs() {
        try {
            var raw = localStorage.getItem(storeKey());
            var arr = raw ? JSON.parse(raw) : [];
            convs = Array.isArray(arr) ? arr : [];
        } catch (e) { convs = []; }
        if (!convs.length) currentId = null;
        else if (!convs.some(function (c) { return c.id === currentId; })) currentId = convs[0].id;
    }

    function saveConvs() {
        var json = JSON.stringify(convs);
        // 容量防御：超限丢最旧对话重试，仍超限丢到能放下为止
        while (json.length > STORE_LIMIT && convs.length > 1) {
            convs.pop(); // 倒序存储，末尾即最旧
            json = JSON.stringify(convs);
        }
        try { localStorage.setItem(storeKey(), json); } catch (e) { /* 满：静默，本次不持久化 */ }
    }

    function createConv() {
        var now = Date.now();
        var c = { id: 'c' + now + Math.floor(Math.random() * 1000), title: '新对话', messages: [], createdAt: now, updatedAt: now };
        convs.unshift(c);
        currentId = c.id;
        saveConvs();
        return c;
    }

    function conv() {
        for (var i = 0; i < convs.length; i++) if (convs[i].id === currentId) return convs[i];
        return null;
    }

    function deleteConv(id) {
        convs = convs.filter(function (c) { return c.id !== id; });
        if (currentId === id) currentId = convs.length ? convs[0].id : null;
        saveConvs();
    }

    /** 响应后置顶（updatedAt + 重排倒序） */
    function touchConv(id) {
        var c = null;
        for (var i = 0; i < convs.length; i++) if (convs[i].id === id) { c = convs[i]; break; }
        if (!c) return;
        c.updatedAt = Date.now();
        convs.sort(function (a, b) { return b.updatedAt - a.updatedAt; });
        saveConvs();
    }

    /* ---------- 渲染 ---------- */

    function relTime(ts) {
        var d = new Date(ts), now = new Date();
        function p(i) { return String(i).padStart(2, '0'); }
        if (d.toDateString() === now.toDateString()) return p(d.getHours()) + ':' + p(d.getMinutes());
        var yest = new Date(now.getTime() - 86400000);
        if (d.toDateString() === yest.toDateString()) return '昨天';
        return p(d.getMonth() + 1) + '-' + p(d.getDate());
    }

    function renderList() {
        var html = '';
        convs.forEach(function (c) {
            // 内层结构损坏防御（loadConvs 只守卫顶层）：messages 非数组/元素缺 content 都按空态显示
            var msgs = (c && Array.isArray(c.messages)) ? c.messages : [];
            var lastMsg = msgs.length ? msgs[msgs.length - 1] : null;
            var last = (lastMsg && typeof lastMsg.content === 'string') ? lastMsg.content : '（空）';
            html += '<div class="cb-conv' + (c && c.id === currentId ? ' active' : '') + '" data-id="' + esc(c && c.id) + '">' +
                '<div class="cb-conv-title">' + esc(c && c.title) + '</div>' +
                '<div class="cb-conv-sub">' + esc(String(last).slice(0, 18)) + ' · ' + relTime(c && c.updatedAt) + '</div>' +
                '<button class="cb-conv-del" data-del="' + esc(c && c.id) + '" title="删除对话">🗑</button></div>';
        });
        $('#cbConvList').html(html || '<div style="padding:8px 6px;font-size:11px;color:var(--text-5)">暂无对话</div>');
    }

    function renderMsgs() {
        var c = conv();
        var msgs = (c && Array.isArray(c.messages)) ? c.messages : [];
        if (!msgs.length) {
            $('#cbMsgs').html('<div class="cb-empty"><div class="cb-empty-ico">' + ICON_SVG + '</div>我是小泽，问我任何问题～</div>');
            return;
        }
        var html = '';
        msgs.forEach(function (m, idx) {
            if (!m || (m.role !== 'user' && m.role !== 'assistant')) return; // 损坏元素跳过
            if (m.role === 'assistant' && m.bill) {
                html += billBubbleHtml(m, idx);
            } else {
                html += '<div class="cb-msg ' + esc(m.role) + '">' + esc(m.content == null ? '' : m.content) + '</div>';
            }
        });
        $('#cbMsgs').html(html || '<div class="cb-empty"><div class="cb-empty-ico">' + ICON_SVG + '</div>我是小泽，问我任何问题～</div>');
        scrollBottom();
    }

    /** 记账确认/取消记账卡片（assistant 气泡内）：pending/saving 显示操作按钮，
     *  saved/deleted/cancelled 显示终态。
     *  data-bill-* 存消息在 conv.messages 中的下标，点击时按当前下标定位（重渲不改变结构顺序）。 */
    function billBubbleHtml(m, idx) {
        var b = m.bill || {};
        var cat = boheCat(b.category);
        var amt = boheYuan(b.amount);
        var status = m.billStatus;
        if (b.action === 'cancel') {
            return cancelBillBubbleHtml(b, cat, amt, status, idx);
        }
        var body;
        if (status === 'saved') {
            body = '<div class="cb-bill-done">✓ 已记账 · ' + cat.icon + ' ' + esc(cat.label) + ' ¥' + amt + '</div>';
        } else if (status === 'cancelled') {
            body = '<div class="cb-bill-done cb-bill-canceled">已取消，未记账</div>';
        } else if (status === 'saving') {
            body = '<div class="cb-bill-done">记账中…</div>';
        } else {
            var note = b.note ? '<div class="cb-bill-note">' + esc(b.note) + '</div>' : '';
            body = '<div class="cb-bill-row"><span class="cb-bill-cat">' + cat.icon + ' ' + esc(cat.label) + '</span>' +
                '<span class="cb-bill-amt">¥' + amt + '</span></div>' + note +
                '<div class="cb-bill-actions">' +
                '<button class="cb-bill-btn cb-bill-cancel" data-bill-cancel="' + idx + '">取消</button>' +
                '<button class="cb-bill-btn cb-bill-ok" data-bill-ok="' + idx + '">确认记账</button></div>';
        }
        return '<div class="cb-msg assistant"><div class="cb-bill"><div class="cb-bill-title">📝 记入薄荷账？</div>' + body + '</div></div>';
    }

    /** 取消记账卡片：pending 显示账单信息 + 确认删除按钮，deleted/cancelled 显示终态。 */
    function cancelBillBubbleHtml(b, cat, amt, status, idx) {
        var body;
        if (status === 'deleted') {
            body = '<div class="cb-bill-done">✓ 已删除 · ' + cat.icon + ' ' + esc(cat.label) + ' ¥' + amt + '</div>';
        } else if (status === 'cancelled') {
            body = '<div class="cb-bill-done cb-bill-canceled">已取消，未删除</div>';
        } else if (status === 'saving') {
            body = '<div class="cb-bill-done">删除中…</div>';
        } else {
            var note = b.note ? '<div class="cb-bill-note">' + esc(b.note) + '</div>' : '';
            body = '<div class="cb-bill-row"><span class="cb-bill-cat">' + cat.icon + ' ' + esc(cat.label) + '</span>' +
                '<span class="cb-bill-amt">¥' + amt + '</span></div>' + note +
                '<div class="cb-bill-actions">' +
                '<button class="cb-bill-btn cb-bill-cancel" data-bill-cancel="' + idx + '">取消</button>' +
                '<button class="cb-bill-btn cb-bill-del" data-bill-del="' + idx + '">确认删除</button></div>';
        }
        return '<div class="cb-msg assistant"><div class="cb-bill"><div class="cb-bill-title">🗑 取消这笔记账？</div>' + body + '</div></div>';
    }

    /** 记账接口是 @RequestBody Map 平铺（不能套 {body:{...}}），直接发 flat JSON。
     *  成功置 saved，失败回退 pending（卡片可重试）；记的账与 H5 薄荷账同一后端数据。 */
    function confirmBill(idx) {
        var c = conv();
        var m = c && c.messages[idx];
        if (!m || !m.bill || m.billStatus === 'saved' || m.billStatus === 'saving') return;
        var b = m.bill;
        m.billStatus = 'saving';
        saveConvs(); renderMsgs();
        $.ajax({
            url: 'bohe/bill/save', type: 'POST', contentType: 'application/json', dataType: 'json',
            headers: { 'X-Requested-With': 'XMLHttpRequest' },
            data: JSON.stringify({
                amount: b.amount, category: b.category,
                note: b.note || null, date: todayStr()
            })
        }).done(function (res) {
            var c2 = conv();
            var m2 = c2 && c2.messages[idx];
            if (!m2 || !m2.bill) return;
            if (res && res.errorCode === '000000') {
                m2.billStatus = 'saved';
            } else {
                m2.billStatus = 'pending';
                alert(res && res.errorMsg ? res.errorMsg : '记账失败');
            }
            saveConvs(); renderMsgs();
        }).fail(function () {
            var c2 = conv();
            var m2 = c2 && c2.messages[idx];
            if (m2 && m2.bill) m2.billStatus = 'pending';
            saveConvs(); renderMsgs();
            alert('网络异常，记账失败');
        });
    }

    function cancelBill(idx) {
        var c = conv();
        var m = c && c.messages[idx];
        if (!m || !m.bill) return;
        m.billStatus = 'cancelled';
        saveConvs(); renderMsgs();
    }

    /** 取消记账接口：@RequestBody Map 平铺（不套 {body:{...}}），直接发 flat JSON {id}。
     *  成功置 deleted，失败回退 pending（卡片可重试）。 */
    function deleteBill(idx) {
        var c = conv();
        var m = c && c.messages[idx];
        if (!m || !m.bill || m.billStatus === 'deleted' || m.billStatus === 'saving') return;
        var b = m.bill;
        if (!b.id) { alert('账单信息缺失，无法删除'); return; }
        m.billStatus = 'saving';
        saveConvs(); renderMsgs();
        $.ajax({
            url: 'bohe/bill/delete', type: 'POST', contentType: 'application/json', dataType: 'json',
            headers: { 'X-Requested-With': 'XMLHttpRequest' },
            data: JSON.stringify({ id: b.id })
        }).done(function (res) {
            var c2 = conv();
            var m2 = c2 && c2.messages[idx];
            if (!m2 || !m2.bill) return;
            if (res && res.errorCode === '000000') {
                m2.billStatus = 'deleted';
            } else {
                m2.billStatus = 'pending';
                alert(res && res.errorMsg ? res.errorMsg : '删除失败');
            }
            saveConvs(); renderMsgs();
        }).fail(function () {
            var c2 = conv();
            var m2 = c2 && c2.messages[idx];
            if (m2 && m2.bill) m2.billStatus = 'pending';
            saveConvs(); renderMsgs();
            alert('网络异常，删除失败');
        });
    }

    function scrollBottom() {
        var el = document.getElementById('cbMsgs');
        if (el) el.scrollTop = el.scrollHeight;
    }

    function renderHead() {
        var c = conv();
        $('#cbHeadTitle').text(c ? c.title : '新对话');
    }

    /* ---------- 聊天流 ---------- */

    function appendBubble(role, content) {
        $('#cbMsgs .cb-empty').remove();
        var $b = $('<div class="cb-msg ' + role + '">').text(content);
        $('#cbMsgs').append($b);
        scrollBottom();
        return $b;
    }

    function send() {
        if (sending) return;
        var $input = $('#cbInput');
        var text = $input.val().trim();
        if (!text) return;
        // userId 未探测完（PC 首次）：先等 user/info，避免对话写进 'null' 键
        // 后被 ensureUserId 回调的 loadConvs() 从真实键重读覆盖（首条消息丢失）
        if (_userId === undefined) {
            ensureUserId(function () { send(); });
            return;
        }
        if (!currentId || !conv()) createConv();
        var c = conv();
        if (c.title === '新对话') {
            c.title = text.slice(0, TITLE_MAX);
            renderHead(); renderList();
        }
        $input.val('').trigger('input');
        c.messages.push({ role: 'user', content: text });
        saveConvs(); // 用户消息先落盘：响应前刷新/断网不丢历史
        appendBubble('user', text);

        var $typing = appendBubble('assistant', '正在输入…');
        $typing.append('<span class="cb-cursor"></span>');
        sending = true;
        $('#cbSend').prop('disabled', true);

        var convId = c.id;
        var convRef = c; // 闭包引用；.done 里按 id 重查，对话被删则丢弃不入库
        postJSON('chatbot/chat', { conversationId: convId, messages: c.messages.slice(-SEND_CONTEXT) })
            .done(function (res) {
                if (res && res.errorCode === '000000' && res.body && typeof res.body.reply === 'string'
                    && res.body.reply.length > 0) {
                    var cc = null;
                    for (var i = 0; i < convs.length; i++) if (convs[i].id === convId) { cc = convs[i]; break; }
                    if (!cc) { $typing.removeClass('assistant').addClass('error').text('对话已删除'); return; } // Fix7: 竞态
                    var msgObj = { role: 'assistant', content: res.body.reply };
                    // 后端识别出待确认账单（记账或取消记账）→ 附带结构化 bill，渲染确认卡片
                    if (res.body.bill && res.body.bill.action) {
                        msgObj.bill = {
                            action: res.body.bill.action,
                            amount: res.body.bill.amount,
                            category: res.body.bill.category,
                            note: res.body.bill.note,
                            id: res.body.bill.id
                        };
                        msgObj.billStatus = 'pending';
                    }
                    cc.messages.push(msgObj);
                    saveConvs(); // 含 bill 卡片状态一并落盘
                    renderMsgs();
                    touchConv(convId);
                    renderList();
                } else {
                    var msg = (res && res.errorMsg) ? res.errorMsg : '服务异常，请稍后重试';
                    $typing.removeClass('assistant').addClass('error').text(msg);
                }
            })
            .fail(function (jqXHR) {
                // AuthInterceptor 对 XHR 回 HTTP 401 + JSON body，jQuery 走 fail 不走 done
                var msg = '网络异常，请稍后重试';
                if (jqXHR && jqXHR.status === 401) msg = '请先登录';
                else if (jqXHR && jqXHR.responseJSON && jqXHR.responseJSON.errorMsg) msg = jqXHR.responseJSON.errorMsg;
                $typing.removeClass('assistant').addClass('error').text(msg);
            })
            .always(function () {
                sending = false;
                $('#cbSend').prop('disabled', false);
                scrollBottom();
            });
    }

    /* ---------- 拖动（touch + mouse，位移 <6px 视为点击） ---------- */

    function ballPos() {
        var $b = $('#cbBall');
        return { x: parseFloat($b.css('left')) || 0, y: parseFloat($b.css('top')) || 0 };
    }

    function clampPos(x, y) {
        var w = $('#cbBall').outerWidth() || 56, h = $('#cbBall').outerHeight() || 56;
        var maxX = window.innerWidth - w - 2, maxY = window.innerHeight - h - 2;
        return {
            x: Math.max(2, Math.min(x, maxX)),
            y: Math.max(2, Math.min(y, maxY))
        };
    }

    function settlePos(x, y) {
        // 距左右边缘 <40px 贴边吸附
        if (x < 40) x = BALL_MARGIN;
        if (x > window.innerWidth - 40 - 56) x = window.innerWidth - 56 - BALL_MARGIN;
        var p = clampPos(x, y);
        $('#cbBall').css({ left: p.x + 'px', top: p.y + 'px' });
        try { localStorage.setItem(POS_KEY, JSON.stringify(p)); } catch (e) { }
    }

    function bindDrag() {
        var startX, startY, moved, dragging;
        // 触屏点按后浏览器会补发兼容 mouse 事件（mousedown/mouseup），不拦会再 toggle 一次
        // 导致面板开了又关。touchend 记时间戳，500ms 内的 mouse 事件一律忽略。
        var lastTouchEnd = 0;
        function down(x, y, isMouse) {
            if (isMouse && Date.now() - lastTouchEnd < 500) return;
            startX = x; startY = y; moved = false; dragging = false;
        }
        function move(x, y, e) {
            if (startX == null) return;
            var dx = x - startX, dy = y - startY;
            if (!dragging && (Math.abs(dx) > 4 || Math.abs(dy) > 4)) dragging = true;
            if (dragging) {
                moved = true;
                if (e && e.cancelable) e.preventDefault();
                // 按指针位置定位球左上角（球 56px，指针近似球心 → 减 28）
                var p = clampPos(x - 28, y - 28);
                $('#cbBall').css({ left: p.x + 'px', top: p.y + 'px' });
            }
        }
        function up(x, y, isMouse) {
            if (isMouse && Date.now() - lastTouchEnd < 500) return;
            if (startX == null) return;
            var total = Math.hypot(x - startX, y - startY);
            startX = null;
            if (total < 6 && !moved) { togglePanel(); return; }
            if (moved) {
                var p = ballPos();
                settlePos(p.x, p.y);
            }
        }
        var el = document.getElementById('cbBall');
        el.addEventListener('touchstart', function (e) {
            var t = e.touches[0]; down(t.clientX, t.clientY, false);
        }, { passive: true });
        el.addEventListener('touchmove', function (e) {
            var t = e.touches[0]; move(t.clientX, t.clientY, e);
        }, { passive: false });
        el.addEventListener('touchend', function (e) {
            lastTouchEnd = Date.now();
            var t = e.changedTouches[0]; up(t.clientX, t.clientY, false);
        });
        el.addEventListener('mousedown', function (e) { down(e.clientX, e.clientY, true); e.preventDefault(); });
        $(document).on('mousemove.chatbot', function (e) { move(e.clientX, e.clientY, null); });
        $(document).on('mouseup.chatbot', function (e) { up(e.clientX, e.clientY, true); });
    }

    /** 聊天面板拖动：按住 .cb-head（按钮除外）整体移动面板，松手后记住位置。
     *  全屏态（.cb-full 由 CSS inset 定位）不参与拖动。 */
    function bindPanelDrag() {
        var $head = $('.cb-head');
        if (!$head.length) return;
        var startX, startY, startLeft, startTop, moved, dragging;
        var lastTouchEnd = 0;
        function begin(x, y) {
            var $p = $('#cbPanel');
            if ($p.hasClass('cb-full')) return; // 全屏态不可拖
            startX = x; startY = y;
            startLeft = parseFloat($p.css('left')) || 0;
            startTop = parseFloat($p.css('top')) || 0;
            moved = false; dragging = false;
        }
        function move(x, y, e) {
            if (startX == null) return;
            var dx = x - startX, dy = y - startY;
            if (!dragging && (Math.abs(dx) > 4 || Math.abs(dy) > 4)) dragging = true;
            if (dragging) {
                moved = true;
                if (e && e.cancelable) e.preventDefault();
                var $p = $('#cbPanel');
                var pw = $p.outerWidth(), ph = $p.outerHeight();
                var left = Math.max(0, Math.min(startLeft + dx, window.innerWidth - pw));
                var top = Math.max(0, Math.min(startTop + dy, window.innerHeight - ph));
                $p.css({ left: left + 'px', top: top + 'px' });
            }
        }
        function end(x, y, isMouse) {
            if (isMouse && Date.now() - lastTouchEnd < 500) return;
            if (startX == null) return;
            startX = null;
            if (moved) {
                try {
                    var $p = $('#cbPanel');
                    localStorage.setItem(PANEL_POS_KEY, JSON.stringify({
                        left: parseFloat($p.css('left')) || 0,
                        top: parseFloat($p.css('top')) || 0
                    }));
                } catch (e) { }
            }
        }
        $head[0].addEventListener('touchstart', function (e) {
            var t = e.touches[0]; begin(t.clientX, t.clientY);
        }, { passive: true });
        $head[0].addEventListener('touchmove', function (e) {
            var t = e.touches[0]; move(t.clientX, t.clientY, e);
        }, { passive: false });
        $head[0].addEventListener('touchend', function (e) {
            lastTouchEnd = Date.now();
            var t = e.changedTouches[0]; end(t.clientX, t.clientY, false);
        });
        $head.on('mousedown', function (e) {
            if ($(e.target).closest('button').length) return; // ✕/⛶ 按钮不触发拖动
            begin(e.clientX, e.clientY);
            e.preventDefault();
        });
        $(document).on('mousemove.chatbot-panel', function (e) { move(e.clientX, e.clientY, null); });
        $(document).on('mouseup.chatbot-panel', function (e) { end(e.clientX, e.clientY, true); });
    }

    /* ---------- 面板开合 ---------- */

    /** 面板定位在悬浮球上方且不出屏（球是 fixed，读 left/top 而非 offset()）。
     *  openPanel 与退出全屏共用——#cbPanel 基础样式无 left/top 兜底，内联值一旦
     *  清空，fixed 元素会落回 body 流位置（视口外不可见）。 */
    function positionPanelNearBall() {
        var $p = $('#cbPanel');
        var ball = ballPos();
        var pw = $p.outerWidth(), ph = $p.outerHeight();
        var left = Math.max(8, Math.min(ball.x + 28 - pw / 2, window.innerWidth - pw - 8));
        var top = ball.y - ph - 10;
        if (top < 8) top = Math.min(ball.y + 66, window.innerHeight - ph - 8);
        $p.css({ left: left + 'px', top: top + 'px' });
    }

    /** 应用上次手动拖动保存的面板位置（越界夹回可视区）；无有效保存返回 false。 */
    function applySavedPanelPos() {
        var saved = null;
        try { saved = JSON.parse(localStorage.getItem(PANEL_POS_KEY) || 'null'); } catch (e) { }
        if (!saved || typeof saved.left !== 'number' || typeof saved.top !== 'number') return false;
        var $p = $('#cbPanel');
        var pw = $p.outerWidth() || 360, ph = $p.outerHeight() || 520;
        var left = Math.max(0, Math.min(saved.left, window.innerWidth - pw));
        var top = Math.max(0, Math.min(saved.top, window.innerHeight - ph));
        $p.css({ left: left + 'px', top: top + 'px' });
        return true;
    }

    /** 定位面板：优先恢复到上次手动拖动的位置，否则贴球旁。 */
    function placePanel() {
        if (!applySavedPanelPos()) positionPanelNearBall();
    }

    function openPanel() {
        panelOpen = true;
        var $p = $('#cbPanel');
        $p.addClass('open');
        // 全屏态：inset 由 .cb-full!important 覆盖，跳过球旁定位
        if (!$p.hasClass('cb-full')) placePanel();
        $('#cbInput').focus();
        if (_userId !== undefined) {
            // userId 已就绪：原同步加载路径
            loadConvs();
            if (!currentId) createConv();
            renderHead(); renderList(); renderMsgs();
        } else {
            // userId 未探测完（PC 首次进入）：先渲染空态占位，
            // user/info 返回后（ensureUserId 回调）再真正加载历史
            renderHead(); renderList(); renderMsgs();
            $('#cbConvList').html('<div style="padding:8px 6px;font-size:11px;color:var(--text-5)">加载中…</div>');
            ensureUserId(function () {
                if (!panelOpen) return; // 期间面板已关，无需填充
                loadConvs();
                if (!currentId) createConv();
                renderHead(); renderList(); renderMsgs();
            });
        }
    }

    function closePanel() {
        panelOpen = false;
        $('#cbPanel').removeClass('open');
    }

    function togglePanel() { panelOpen ? closePanel() : openPanel(); }

    /* ---------- 初始化 ---------- */

    function init() {
        // 样式 + DOM 一次性注入
        if (!document.getElementById('h5ChatbotStyle')) {
            var $style = $('<style id="h5ChatbotStyle">').text(CSS);
            $('head').append($style);
        }
        if (!document.getElementById('cbBall')) {
            var ball = '<div id="cbBall" title="小泽">' + ICON_SVG + '</div>';
            var panel = '<div id="cbPanel">' +
                '<div class="cb-head">' + ICON_SVG +
                '<div class="cb-head-title"><div class="cb-head-name">小泽</div><div class="cb-head-sub">我是小泽 · 有问必答</div></div>' +
                '<div class="cb-head-cur" id="cbHeadTitle"></div>' +
                '<button class="cb-fullbtn" id="cbFull" title="全屏">⛶</button>' +
                '<button class="cb-close" id="cbClose" title="关闭">✕</button></div>' +
                '<div class="cb-body">' +
                '<div class="cb-drawer"><div class="cb-drawer-head"><span>对话</span>' +
                '<button class="cb-new" id="cbNew" title="新建对话">＋</button></div>' +
                '<div class="cb-convlist" id="cbConvList"></div></div>' +
                '<div class="cb-chat"><div class="cb-msgs" id="cbMsgs"></div>' +
                '<div class="cb-inputbar"><textarea class="cb-input" id="cbInput" rows="1" placeholder="输入消息…"></textarea>' +
                '<button class="cb-send" id="cbSend">发送</button></div></div>' +
                '</div></div>';
            $('body').append(ball).append(panel);
        }

        // 球位置：localStorage 恢复，默认右下角
        var saved = null;
        try { saved = JSON.parse(localStorage.getItem(POS_KEY) || 'null'); } catch (e) { }
        var p = saved && typeof saved.x === 'number' ? clampPos(saved.x, saved.y)
            : { x: window.innerWidth - 56 - 16, y: window.innerHeight - 56 - 24 };
        $('#cbBall').css({ left: p.x + 'px', top: p.y + 'px' });

        bindDrag();
        bindPanelDrag();

        // 全屏切换：⛶ 按钮或 300ms 内双击标题栏（自实现，移动端 dblclick 不可靠）；
        // ✕/⛶ stopPropagation，点按钮不参与双击判定
        var lastHeadClick = 0;
        function toggleFull() {
            var full = $('#cbPanel').toggleClass('cb-full').hasClass('cb-full');
            $('#cbFull').text(full ? '⤡' : '⛶').attr('title', full ? '退出全屏' : '全屏');
            if (!full) {
                // 退出全屏：.cb-full 已移除、面板回到 fixed 流，必须重跑定位
                // （不能清空内联 left/top——基础样式无兜底，面板会落到视口外）
                placePanel();
                lastHeadClick = 0; // 防跨状态残留：退出全屏后立即的双击重新起算
            }
            // 进入全屏不清内联：.cb-full 的 !important 已覆盖，保留原值便于退出恢复
        }
        $('#cbFull').on('click', function (e) { e.stopPropagation(); toggleFull(); });
        $('#cbClose').on('click', function (e) { e.stopPropagation(); closePanel(); });
        $('.cb-head').on('click', function (e) {
            if ($(e.target).closest('button').length) return; // ✕/⛶ 不算双击
            var now = Date.now();
            if (now - lastHeadClick < 300) { lastHeadClick = 0; toggleFull(); return; }
            lastHeadClick = now;
        });
        $('#cbNew').on('click', function () {
            // 同 send()：userId 未就绪先等探测，防新对话写进 'null' 键
            if (_userId === undefined) { ensureUserId(function () { if (panelOpen) loadConvs(); }); return; }
            createConv(); renderHead(); renderList(); renderMsgs(); $('#cbInput').focus();
        });
        $('#cbSend').on('click', send);
        $('#cbInput').on('keydown', function (e) {
            if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); send(); }
        });
        // textarea 自适应高度
        $('#cbInput').on('input', function () {
            this.style.height = 'auto';
            this.style.height = Math.min(this.scrollHeight, 96) + 'px';
        });
        // 对话切换/删除（委托，列表会重渲）
        $('#cbConvList').on('click', '.cb-conv', function (e) {
            if ($(e.target).closest('.cb-conv-del').length) return;
            currentId = $(this).data('id');
            renderHead(); renderList(); renderMsgs();
        });
        $('#cbConvList').on('click', '.cb-conv-del', function (e) {
            e.stopPropagation();
            var id = $(this).data('del');
            var c = null;
            for (var i = 0; i < convs.length; i++) if (convs[i].id === id) { c = convs[i]; break; }
            var title = (c && c.title) || '新对话';
            // 平台无关确认框（见 cbConfirm）：H5 双参回调版 / PC 原生 boolean 版
            cbConfirm('确定删除对话「' + title + '」？删除后不可恢复。', function () {
                deleteConv(id);
                renderHead(); renderList(); renderMsgs();
            });
        });

        // 记账确认卡片操作（委托：renderMsgs 会整体重渲，按钮按 data-bill-* 下标定位消息）
        $('#cbMsgs').on('click', '[data-bill-ok]', function () {
            confirmBill(Number($(this).data('bill-ok')));
        });
        $('#cbMsgs').on('click', '[data-bill-cancel]', function () {
            cancelBill(Number($(this).data('bill-cancel')));
        });
        $('#cbMsgs').on('click', '[data-bill-del]', function () {
            deleteBill(Number($(this).data('bill-del')));
        });

        // 登录态变化后重载对话（userId 键切换）
        $(window).on('hashchange load', function () { /* h5.js 路由，无需干预 */ });
    }

    $(function () { init(); });
})();
