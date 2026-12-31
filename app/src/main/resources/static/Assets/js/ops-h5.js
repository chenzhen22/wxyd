/* ============================================================
   小泽助手 · H5 运维管理台 前端逻辑（移动端）
   - 复用桌面版运维台的 /api/ops/* 接口（相对路径，api-suffix.js 自动追加 .do）
   - 首页为卡片菜单：总览/服务/日志/备份/审计 + 模型/app版本/菜单/巡检（9 张卡片）
     后四个模块复用桌面版脚本（gateway.js 等）渲染，DOM 自 ops.html 搬迁
   - 不做关机/部署/终端：手机连不上桌面壳通道 18090；开机走「应急开机页」
     （应用挂掉时由 boot-watch 看门狗在 8090 拉起独立 python 页面，输入 admin 密码开机）
   - 进入页面先验身份 ops/whoami：role != 0 跳回 h5.html；401 跳登录页
   ============================================================ */
(function () {
    'use strict';

    // 卡片菜单为首页；model/appversion/menumanage/patrol 四个模块复用桌面版脚本渲染
    var PAGES = ['menu', 'overview', 'service', 'logs', 'backup', 'audit',
                 'model', 'appversion', 'menumanage', 'patrol'];
    var PAGE_ID = { menu: 'Menu', overview: 'Overview', service: 'Service', logs: 'Logs',
                    backup: 'Backup', audit: 'Audit', model: 'Model', appversion: 'Appversion',
                    menumanage: 'Menumanage', patrol: 'Patrol' };

    var currentTab = 'menu';
    var started = false;

    var timers = { overview: null, service: null, logs: null };

    var overviewLoading = false;
    var overviewLoadedOnce = false;

    var serviceLoading = false;
    var lastServiceList = [];
    var svcRestarting = {};
    // app 重启为异步：记录重启前 uptime / 是否观测到下线 / 等待截止时间，轮询恢复后解锁按钮
    var svcRestartWatch = { sawDown: false, baselineUptime: null, deadline: 0 };

    var logsState = {
        applied: { source: 'app', level: '', keyword: '', tail: '200' },
        loading: false
    };

    var backupBusy = false;
    var backupsLoading = false;

    var auditLoading = false;
    var auditLoadedOnce = false;

    // ===================== 基础工具 =====================

    function esc(s) {
        return String(s == null ? '' : s)
            .replace(/&/g, '&amp;')
            .replace(/</g, '&lt;')
            .replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;')
            .replace(/'/g, '&#39;');
    }

    function trimNum(v, d) {
        var s = Number(v).toFixed(d);
        return s.replace(/(\.\d*?)0+$/, '$1').replace(/\.$/, '');
    }

    function fmtNum(n, digits) {
        if (n == null || n === '' || isNaN(n)) return '-';
        return trimNum(n, digits == null ? 1 : digits);
    }

    function fmtMb(mb) {
        if (mb == null || mb === '' || isNaN(mb)) return '-';
        var v = Number(mb);
        if (v >= 1024) return trimNum(v / 1024, 2) + ' GB';
        return trimNum(v, 0) + ' MB';
    }

    function fmtGb(gb) {
        if (gb == null || gb === '' || isNaN(gb)) return '-';
        var v = Number(gb);
        if (v >= 1024) return trimNum(v / 1024, 2) + ' TB';
        return trimNum(v, 2) + ' GB';
    }

    function fmtBytes(b) {
        if (b == null || b === '' || isNaN(b)) return '-';
        var v = Number(b);
        if (v < 1024) return trimNum(v, 0) + ' B';
        if (v < 1024 * 1024) return trimNum(v / 1024, 1) + ' KB';
        if (v < 1024 * 1024 * 1024) return trimNum(v / 1048576, 2) + ' MB';
        return trimNum(v / 1073741824, 2) + ' GB';
    }

    function fmtDuration(ms) {
        if (ms == null || ms === '' || isNaN(ms)) return '-';
        var total = Math.floor(Number(ms) / 1000);
        if (total < 0) total = 0;
        var d = Math.floor(total / 86400);
        var h = Math.floor((total % 86400) / 3600);
        var m = Math.floor((total % 3600) / 60);
        var s = total % 60;
        if (d > 0) return d + ' 天 ' + h + ' 小时 ' + m + ' 分';
        if (h > 0) return h + ' 小时 ' + m + ' 分';
        if (m > 0) return m + ' 分 ' + s + ' 秒';
        return s + ' 秒';
    }

    function fmtCost(ms) {
        if (ms == null || ms === '' || isNaN(ms)) return '-';
        var v = Number(ms);
        if (v < 1000) return v + ' ms';
        return trimNum(v / 1000, 2) + ' s';
    }

    function pad2(n) {
        return n < 10 ? '0' + n : '' + n;
    }

    function fmtTime(v) {
        if (v == null || v === '') return '-';
        if (typeof v === 'number') {
            var d = new Date(v);
            if (isNaN(d.getTime())) return '-';
            return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate()) + ' '
                + pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
        }
        var s = String(v).replace('T', ' ').replace(/\.\d+.*$/, '');
        if (/[zZ]|[+-]\d{2}:?\d{2}$/.test(s)) {
            var d2 = new Date(v);
            if (!isNaN(d2.getTime())) {
                return d2.getFullYear() + '-' + pad2(d2.getMonth() + 1) + '-' + pad2(d2.getDate()) + ' '
                    + pad2(d2.getHours()) + ':' + pad2(d2.getMinutes()) + ':' + pad2(d2.getSeconds());
            }
        }
        return s.length > 19 ? s.slice(0, 19) : s;
    }

    function nowClock() {
        var d = new Date();
        return pad2(d.getHours()) + ':' + pad2(d.getMinutes()) + ':' + pad2(d.getSeconds());
    }

    function isNearBottom(el) {
        if (!el) return true;
        return el.scrollTop + el.clientHeight >= el.scrollHeight - 40;
    }

    /** 按钮防重复点击：置忙时禁用并换文案，结束后恢复原文案 */
    function setBtnBusy(id, busy, busyText) {
        var $b = $('#' + id);
        if (!$b.length) return;
        if (busy) {
            if (!$b.data('orig-text')) $b.data('orig-text', $b.text());
            $b.prop('disabled', true);
            if (busyText) $b.text(busyText);
        } else {
            $b.prop('disabled', false);
            if ($b.data('orig-text')) {
                $b.text($b.data('orig-text'));
                $b.removeData('orig-text');
            }
        }
    }

    // ===================== Toast =====================

    var toastTimer = null;
    function toast(msg, type) {
        var $t = $('#ohToast');
        $t.text(msg).attr('class', 'oh-toast show' + (type ? ' ' + type : ''));
        clearTimeout(toastTimer);
        toastTimer = setTimeout(function () { $t.attr('class', 'oh-toast'); }, 2600);
    }

    // 迁移模块兼容层：gateway.js 裸调 alterModal；appversion/patrol/menu-manage 依赖
    // window.toast / alterModal / confirmModal（桌面版由 ops.js 提供，此处对齐语义）
    window.toast = toast;
    window.alterModal = function (msg) { toast(String(msg == null ? '' : msg), ''); };
    window.confirmModal = function (msg, cb) {
        showConfirm({ title: '确认操作', message: String(msg == null ? '' : msg), danger: true })
            .then(function (ok) { if (ok && typeof cb === 'function') cb(); });
    };

    // ===================== 弹框（确认 / 确认词输入） =====================

    var dialogState = null;

    function openDialog(html) {
        $('#ohDialog').html(html);
        $('#ohMask').addClass('show');
    }

    function settleDialog(result) {
        var st = dialogState;
        dialogState = null;
        $('#ohMask').removeClass('show');
        $('#ohDialog').html('');
        if (st) st.resolve(result);
    }

    /** 被新弹框顶掉的旧弹框按其类型返回取消值：confirm=false、prompt=null */
    function cancelPendingDialog() {
        if (!dialogState) return;
        var old = dialogState;
        dialogState = null;
        old.resolve(old.type === 'prompt' ? null : false);
    }

    /** 确认弹框：resolve(true/false)。打开新弹框会取消旧弹框 */
    function showConfirm(opts) {
        return new Promise(function (resolve) {
            cancelPendingDialog();
            dialogState = { type: 'confirm', resolve: resolve };
            var html = '<h3>' + esc(opts.title || '提示') + '</h3>'
                + '<div class="oh-dialog-msg">' + esc(opts.message || '') + '</div>'
                + '<div class="oh-dialog-err" id="ohDialogErr"></div>'
                + '<div class="oh-dialog-actions">'
                + '<button class="oh-btn" id="ohDialogCancel" type="button">取消</button>'
                + '<button class="oh-btn ' + (opts.danger ? 'oh-btn-danger' : 'oh-btn-primary')
                + '" id="ohDialogOk" type="button">' + esc(opts.okText || '确认') + '</button>'
                + '</div>';
            openDialog(html);
            $('#ohDialogOk').on('click', function () { settleDialog(true); });
            $('#ohDialogCancel').on('click', function () { settleDialog(false); });
        });
    }

    /** 确认词输入弹框：resolve(输入值) / resolve(null)=取消。expectWord 不匹配留在弹框内提示 */
    function showPrompt(opts) {
        return new Promise(function (resolve) {
            cancelPendingDialog();
            dialogState = { type: 'prompt', resolve: resolve, opts: opts };
            var html = '<h3>' + esc(opts.title || '提示') + '</h3>'
                + '<div class="oh-dialog-msg">' + esc(opts.message || '') + '</div>'
                + '<input class="oh-dialog-input" id="ohDialogInput" type="text" autocomplete="off" spellcheck="false" placeholder="' + esc(opts.placeholder || '') + '">'
                + '<div class="oh-dialog-err" id="ohDialogErr"></div>'
                + '<div class="oh-dialog-actions">'
                + '<button class="oh-btn" id="ohDialogCancel" type="button">取消</button>'
                + '<button class="oh-btn ' + (opts.danger === false ? 'oh-btn-primary' : 'oh-btn-danger')
                + '" id="ohDialogOk" type="button">' + esc(opts.okText || '确认') + '</button>'
                + '</div>';
            openDialog(html);
            function onOk() {
                if (!dialogState || dialogState.checking) return;
                var val = String($('#ohDialogInput').val() || '').trim();
                if (opts.expectWord && val !== opts.expectWord) {
                    $('#ohDialogErr').text('确认词不正确，请输入 ' + opts.expectWord);
                    $('#ohDialogInput').trigger('focus').trigger('select');
                    return;
                }
                settleDialog(val);
            }
            $('#ohDialogOk').on('click', onOk);
            $('#ohDialogCancel').on('click', function () { settleDialog(null); });
            $('#ohDialogInput').on('keydown', function (e) { if (e.which === 13) onOk(); });
            setTimeout(function () { $('#ohDialogInput').trigger('focus'); }, 60);
        });
    }

    // ===================== 请求封装 =====================

    function handleResult(res, resolve, reject) {
        if (res && res.errorCode === '000000') {
            resolve(res.body);
            return;
        }
        var msg = (res && res.errorMsg) || '请求失败';
        reject(new Error(msg));
    }

    function apiRequest(method, url, data, isJsonBody) {
        return new Promise(function (resolve, reject) {
            var opts = {
                url: url, type: method, dataType: 'json',
                headers: { 'X-Requested-With': 'XMLHttpRequest' } // 拦截器对 ajax 返回 401 JSON 而非重定向
            };
            if (isJsonBody) {
                opts.contentType = 'application/json; charset=UTF-8';
                opts.data = JSON.stringify(data);
            } else if (data) {
                opts.data = data;
            }
            $.ajax(opts).done(function (res) {
                handleResult(res, resolve, reject);
            }).fail(function (xhr) {
                if (xhr && xhr.status === 401) {
                    // 会话过期 → 回登录页，登录后回跳 H5 运维台
                    setTimeout(function () {
                        location.href = 'login.html?next=' + encodeURIComponent('/api/ops-h5.html');
                    }, 800);
                    reject(new Error('未登录或会话过期'));
                    return;
                }
                var msg = '';
                if (xhr && xhr.responseJSON && xhr.responseJSON.errorMsg) {
                    msg = xhr.responseJSON.errorMsg;
                } else if (xhr && xhr.status) {
                    msg = '请求失败（HTTP ' + xhr.status + '）';
                } else {
                    msg = '网络异常，无法连接服务';
                }
                reject(new Error(msg));
            });
        });
    }

    function apiGet(url, data) {
        return apiRequest('GET', url, data, false);
    }

    function apiPost(url, payload) {
        var p = payload || {};
        var data = {};
        for (var k in p) {
            if (Object.prototype.hasOwnProperty.call(p, k)) data[k] = p[k];
        }
        // 同时提供顶层字段与 body 包装，兼容后端 @RequestBody Result 与直接 Map 两种取值方式
        data.body = p;
        return apiRequest('POST', url, data, true);
    }

    // ===================== 页签切换 =====================

    function stopTabTimers() {
        clearTimeout(timers.overview);
        clearTimeout(timers.service);
        clearTimeout(timers.logs);
        timers.overview = null;
        timers.service = null;
        timers.logs = null;
    }

    function enterTab(name) {
        if (name === 'overview') { loadOverview().then(scheduleOverview); }
        else if (name === 'service') { loadServices().then(scheduleService); }
        else if (name === 'logs') { fetchLogs(true).then(scheduleLogs); }
        else if (name === 'backup') { loadBackups(); }
        else if (name === 'audit') { loadAudit(); }
        // 迁移模块：与桌面版 ops.js switchTab 相同的懒加载方式（重复进入即刷新）
        else if (name === 'model' && window.Gateway) { Gateway.init(); }
        else if (name === 'appversion' && window.AppVersion) { AppVersion.init(); }
        else if (name === 'menumanage' && window.MenuManage) { MenuManage.mount($('#menuManageBody')[0]); }
        else if (name === 'patrol' && window.Patrol) { Patrol.init(); }
    }

    function switchTab(name) {
        if (PAGES.indexOf(name) === -1) name = 'overview';
        stopTabTimers();
        currentTab = name;
        $('.oh-tab').removeClass('active').filter('[data-tab="' + name + '"]').addClass('active');
        $('.oh-page').removeClass('active').filter('#ohPage' + PAGE_ID[name]).addClass('active');
        $('#ohMain').scrollTop(0);
        enterTab(name);
    }

    function anySvcRestarting() {
        for (var k in svcRestarting) {
            if (Object.prototype.hasOwnProperty.call(svcRestarting, k) && svcRestarting[k]) return true;
        }
        return false;
    }

    // ===================== 总览 =====================

    function setLight(key, cls, stateText) {
        $('#ohDot' + key).attr('class', 'oh-dot ' + cls);
        $('#ohSt' + key).attr('class', 'oh-light-state ' + cls).text(stateText);
    }

    function setBar(id, pct) {
        if (pct == null || isNaN(pct)) {
            $('#' + id).css('width', '0%').removeClass('warn err');
            return;
        }
        var v = Math.max(0, Math.min(100, Number(pct)));
        var $bar = $('#' + id).css('width', v + '%').removeClass('warn err');
        if (v >= 90) $bar.addClass('err');
        else if (v >= 75) $bar.addClass('warn');
    }

    function renderOverview(d) {
        d = d || {};
        var app = d.app || {};
        var mysql = d.mysql || {};
        var tunnel = d.tunnel || {};
        var sys = d.system || {};
        var jvm = d.jvm || {};
        var keeper = d.keeper || {};

        // 应用
        setLight('App', app.up === true ? 'ok' : (app.up === false ? 'err' : 'idle'),
            app.up === true ? '运行中' : (app.up === false ? '故障' : '未知'));
        // MySQL
        setLight('Mysql', mysql.up === true ? 'ok' : (mysql.up === false ? 'err' : 'idle'),
            mysql.up === true ? '正常' : (mysql.up === false ? '故障' : '未知'));
        // 隧道
        setLight('Tunnel', tunnel.up === true ? 'ok' : (tunnel.up === false ? 'err' : 'idle'),
            tunnel.up === true ? '在线' : (tunnel.up === false ? '离线' : '未知'));
        // 公网探测（隧道在线才有意义；在线但探测失败 = 降级）
        var pubCls, pubState;
        if (tunnel.up === true && tunnel.publicOk === true) { pubCls = 'ok'; pubState = '正常'; }
        else if (tunnel.up === true && tunnel.publicOk === false) { pubCls = 'warn'; pubState = '异常'; }
        else { pubCls = 'idle'; pubState = '未知'; }
        setLight('Public', pubCls, pubState);
        // WSL 保活
        setLight('Keeper', keeper.up === true ? 'ok' : (keeper.up === false ? 'err' : 'idle'),
            keeper.up === true ? '运行中' : (keeper.up === false ? '缺失' : '未知'));

        // 应用运行时长
        $('#ohAppMain').text(app.up === true ? fmtDuration(app.uptimeMs) : (app.up === false ? '不可用' : '—'));
        $('#ohAppSub').text('PID ' + (app.pid != null ? app.pid : '-')
            + ' · JVM 堆 ' + fmtMb(jvm.heapUsedMb) + ' / ' + fmtMb(jvm.heapMaxMb));

        // 系统资源
        var memPct = (sys.memUsedMb != null && sys.memTotalMb) ? Number(sys.memUsedMb) / Number(sys.memTotalMb) * 100 : null;
        $('#ohMemVal').text(sys.memUsedMb != null
            ? (fmtMb(sys.memUsedMb) + ' / ' + fmtMb(sys.memTotalMb) + (memPct != null ? ' (' + fmtNum(memPct, 0) + '%)' : ''))
            : '—');
        setBar('ohMemBar', memPct);

        $('#ohCpuVal').text(sys.cpuPercent != null ? fmtNum(sys.cpuPercent, 1) + '%' : '—');
        setBar('ohCpuBar', sys.cpuPercent);

        var diskPct = sys.diskPercent != null ? Number(sys.diskPercent)
            : (sys.diskTotalGb ? Number(sys.diskUsedGb) / Number(sys.diskTotalGb) * 100 : null);
        $('#ohDiskVal').text(sys.diskUsedGb != null
            ? (fmtGb(sys.diskUsedGb) + ' / ' + fmtGb(sys.diskTotalGb) + (diskPct != null ? ' (' + fmtNum(diskPct, 0) + '%)' : ''))
            : '—');
        setBar('ohDiskBar', diskPct);

        // JVM 堆
        var heapPct = (jvm.heapUsedMb != null && jvm.heapMaxMb) ? Number(jvm.heapUsedMb) / Number(jvm.heapMaxMb) * 100 : null;
        $('#ohHeapVal').text(jvm.heapUsedMb != null
            ? (fmtMb(jvm.heapUsedMb) + ' / ' + fmtMb(jvm.heapMaxMb) + (heapPct != null ? ' (' + fmtNum(heapPct, 0) + '%)' : ''))
            : '—');
        setBar('ohHeapBar', heapPct);
    }

    function loadOverview() {
        if (overviewLoading) return Promise.resolve();
        overviewLoading = true;
        return apiGet('ops/overview').then(function (d) {
            renderOverview(d || {});
            overviewLoadedOnce = true;
            $('#ohOvUpdated').text('更新于 ' + nowClock());
        }, function (err) {
            if (!overviewLoadedOnce) toast('总览加载失败：' + err.message, 'err');
            $('#ohOvUpdated').text('刷新失败（' + nowClock() + '）');
        }).then(function () {
            overviewLoading = false;
        });
    }

    function scheduleOverview() {
        clearTimeout(timers.overview);
        if (currentTab !== 'overview') return;
        timers.overview = setTimeout(function () {
            if (currentTab !== 'overview' || document.hidden) return;
            loadOverview().then(scheduleOverview);
        }, 5000);
    }

    // ===================== 服务 =====================

    var SVC_LABEL = { app: '应用', mysql: 'MySQL', cloudflared: '公网隧道', keeper: 'WSL 保活' };
    var SVC_RESTARTABLE = { app: true, mysql: true, cloudflared: true };
    var APP_RESTART_WAIT_MS = 120000; // app 重启按钮最长假等待，超时解锁

    function findService(name, list) {
        list = list || [];
        for (var i = 0; i < list.length; i++) {
            if ((list[i] || {}).name === name) return list[i];
        }
        return null;
    }

    function renderServices(list) {
        list = list || [];
        lastServiceList = list;
        var $wrap = $('#ohSvcList');
        if (!list.length) {
            $wrap.html('<div class="oh-empty">暂无服务信息</div>');
            return;
        }
        var html = '';
        for (var i = 0; i < list.length; i++) {
            var s = list[i] || {};
            var name = s.name || '';
            var up = s.up === true;
            var busy = !!svcRestarting[name];
            var label = s.label || SVC_LABEL[name] || name;
            var stateCls = up ? 'ok' : 'err';
            var stateText = busy ? '重启中' : (up ? '运行中' : '已停止');
            var btn = SVC_RESTARTABLE[name]
                ? '<button class="oh-btn oh-btn-sm oh-restart-btn' + (busy ? ' oh-btn-primary' : '') + '" type="button" data-name="' + esc(name) + '"'
                + (busy ? ' disabled' : '') + '>'
                + (busy ? '<span class="oh-spin"></span>重启中…' : '重启') + '</button>'
                : '<span class="oh-svc-nobtn">桌面端维护</span>';
            html += '<div class="oh-card">'
                + '<div class="oh-svc-head">'
                + '<span class="oh-dot ' + stateCls + '"></span>'
                + '<span class="oh-svc-name">' + esc(label) + ' <small>' + esc(name) + '</small></span>'
                + '<span class="oh-svc-state ' + stateCls + '">' + stateText + '</span>'
                + '</div>'
                + '<div class="oh-svc-meta">PID ' + (s.pid != null && s.pid !== '' ? esc(s.pid) : '-')
                + ' · ' + (up && s.uptimeMs != null ? esc(fmtDuration(s.uptimeMs)) : '时长 —')
                + (s.detail ? '<br>' + esc(s.detail) : '')
                + '</div>'
                + '<div class="oh-svc-actions">' + btn + '</div>'
                + '</div>';
        }
        $wrap.html(html);
    }

    /** app 异步重启恢复检测：轮询 service/list，恢复运行（或确认下线后重新上线）即解锁按钮 */
    function checkRestartRecovery(list) {
        if (!svcRestarting.app) return;
        var app = findService('app', list);
        if (Date.now() > svcRestartWatch.deadline) {
            delete svcRestarting.app;
            renderServices(list);
            toast('应用重启等待超时，可稍后手动刷新查看状态', 'err');
            return;
        }
        if (!app || app.up !== true) {
            svcRestartWatch.sawDown = true;
            return;
        }
        // 观测到下线后重新上线，或 uptime 已小于重启前（快速重启未被轮询捕捉到下线）
        var uptime = app.uptimeMs != null ? Number(app.uptimeMs) : null;
        var recovered = svcRestartWatch.sawDown
            || (uptime != null && svcRestartWatch.baselineUptime != null && uptime < svcRestartWatch.baselineUptime)
            || (uptime != null && uptime < 90000);
        if (recovered) {
            delete svcRestarting.app;
            renderServices(list);
            toast('应用已恢复运行', 'ok');
        }
    }

    function loadServices() {
        if (serviceLoading) return Promise.resolve();
        serviceLoading = true;
        return apiGet('ops/service/list').then(function (list) {
            renderServices(list || []);
            checkRestartRecovery(list || []);
            $('#ohSvcUpdated').text('更新于 ' + nowClock());
        }, function (err) {
            // app 重启期间应用自身会短暂失联，保留上次列表，仅更新时间戳提示
            if (!lastServiceList.length) {
                $('#ohSvcList').html('<div class="oh-empty">加载失败：' + esc(err.message) + '</div>');
            }
            $('#ohSvcUpdated').text('刷新失败（' + nowClock() + '）');
        }).then(function () {
            serviceLoading = false;
        });
    }

    function scheduleService() {
        clearTimeout(timers.service);
        if (currentTab !== 'service') return;
        // 有服务在重启中时加快轮询，便于及时恢复按钮
        var interval = anySvcRestarting() ? 2500 : 5000;
        timers.service = setTimeout(function () {
            if (currentTab !== 'service' || document.hidden) return;
            loadServices().then(scheduleService);
        }, interval);
    }

    function onRestartService(name) {
        if (!name || svcRestarting[name]) return;
        var label = SVC_LABEL[name] || name;
        var extra = name === 'app'
            ? '应用将中断约 15–30 秒，恢复后按钮自动解锁。'
            : '服务将短暂中断，页面会自动刷新状态。';
        showConfirm({
            title: '重启服务',
            message: '确认重启 ' + label + '（' + name + '）？' + extra,
            okText: '确认重启',
            danger: true
        }).then(function (ok) {
            if (!ok) return;
            svcRestarting[name] = true;
            if (name === 'app') {
                svcRestartWatch = { sawDown: false, baselineUptime: null, deadline: Date.now() + APP_RESTART_WAIT_MS };
                var cur = findService('app', lastServiceList);
                if (cur && cur.uptimeMs != null) svcRestartWatch.baselineUptime = Number(cur.uptimeMs);
            }
            renderServices(lastServiceList);
            apiPost('ops/service/restart', { name: name }).then(function (res) {
                res = res || {};
                toast(res.message || (label + ' 重启指令已下发'), 'ok');
                if (name !== 'app') {
                    // mysql / cloudflared 为同步重启，稍等后解锁并刷新
                    setTimeout(function () {
                        delete svcRestarting[name];
                        if (currentTab === 'service') loadServices();
                    }, 2500);
                }
                if (currentTab === 'service') loadServices();
            }, function (err) {
                delete svcRestarting[name];
                renderServices(lastServiceList);
                toast('重启失败：' + err.message, 'err');
            });
        });
    }

    // ===================== 日志 =====================

    function readLogFilters() {
        logsState.applied.source = $('#ohLogSource').val() || 'app';
        logsState.applied.level = $('#ohLogLevel').val() || '';
        logsState.applied.keyword = String($('#ohLogKeyword').val() || '').trim();
        logsState.applied.tail = $('#ohLogTail').val() || '200';
    }

    function renderLogs(res, scrollToBottom) {
        res = res || {};
        var lines = res.lines || [];
        var el = $('#ohLogView')[0];
        var atBottom = isNearBottom(el);
        var html = '';
        if (!lines.length) {
            html = '<span class="oh-log-empty">暂无日志</span>';
        } else {
            for (var i = 0; i < lines.length; i++) {
                var line = String(lines[i]);
                var cls = '';
                if (line.indexOf('ERROR') !== -1) cls = ' log-error';
                else if (line.indexOf('WARN') !== -1) cls = ' log-warn';
                html += '<div class="log-line' + cls + '">' + (esc(line) || ' ') + '</div>';
            }
        }
        $('#ohLogView').html(html);
        if (scrollToBottom || atBottom) el.scrollTop = el.scrollHeight;
        var total = (res.total != null ? res.total : lines.length);
        $('#ohLogMeta').text('来源 ' + logsState.applied.source
            + ' · 共 ' + total + ' 行'
            + ' · 文件大小 ' + fmtBytes(res.fileSize)
            + ' · 更新于 ' + nowClock());
    }

    function fetchLogs(scrollToBottom) {
        if (logsState.loading) return Promise.resolve();
        logsState.loading = true;
        setBtnBusy('ohLogQuery', true, '查询中…');
        var f = logsState.applied;
        var params = { source: f.source, tail: f.tail };
        if (f.level) params.level = f.level;
        if (f.keyword) params.keyword = f.keyword;
        return apiGet('ops/logs', params).then(function (res) {
            renderLogs(res || {}, scrollToBottom);
        }, function (err) {
            $('#ohLogMeta').html('<span class="oh-err-text">加载失败：' + esc(err.message) + '</span>');
        }).then(function () {
            logsState.loading = false;
            setBtnBusy('ohLogQuery', false);
        });
    }

    function scheduleLogs() {
        clearTimeout(timers.logs);
        if (currentTab !== 'logs') return;
        if (!$('#ohLogAuto').prop('checked')) return;
        timers.logs = setTimeout(function () {
            if (currentTab !== 'logs' || document.hidden || !$('#ohLogAuto').prop('checked')) return;
            fetchLogs(false).then(scheduleLogs);
        }, 1500);
    }

    // ===================== 备份 =====================

    function setBackupButtonsDisabled(disabled) {
        $('#ohBackupRun').prop('disabled', !!disabled);
        $('#ohBackupList .oh-restore-btn').prop('disabled', !!disabled);
    }

    function renderBackupFiles(files) {
        files = files || [];
        var $wrap = $('#ohBackupList');
        if (!files.length) {
            $wrap.html('<div class="oh-empty">暂无备份文件</div>');
            return;
        }
        var html = '';
        for (var i = 0; i < files.length; i++) {
            var f = files[i] || {};
            html += '<div class="oh-card">'
                + '<div class="oh-bk-name">' + esc(f.file || '-') + '</div>'
                + '<div class="oh-bk-meta">' + esc(fmtTime(f.time)) + ' · ' + esc(fmtBytes(f.size)) + '</div>'
                + '<div class="oh-bk-actions">'
                + '<button class="oh-btn oh-btn-sm oh-btn-danger oh-restore-btn" type="button" data-file="' + esc(f.file || '') + '"'
                + (backupBusy ? ' disabled' : '') + '>恢复此备份</button>'
                + '</div>'
                + '</div>';
        }
        $wrap.html(html);
    }

    function loadBackups() {
        if (backupsLoading) return Promise.resolve();
        backupsLoading = true;
        return apiGet('ops/backup/list').then(function (res) {
            res = res || {};
            $('#ohBackupMeta').text('目录 ' + (res.dir || '-')
                + ' · 保留 ' + (res.keep != null ? res.keep + ' 份' : '-'));
            renderBackupFiles(res.files || []);
        }, function (err) {
            $('#ohBackupMeta').text('读取失败：' + err.message);
            if (!$('#ohBackupList .oh-card').length) {
                $('#ohBackupList').html('<div class="oh-empty">加载失败：' + esc(err.message) + '</div>');
            }
        }).then(function () {
            backupsLoading = false;
        });
    }

    function onBackupRun() {
        if (backupBusy) return;
        backupBusy = true;
        setBtnBusy('ohBackupRun', true, '备份中…');
        setBackupButtonsDisabled(true);
        apiPost('ops/backup/run', {}).then(function (res) {
            res = res || {};
            var msg = '备份完成';
            if (res.file) msg += '：' + res.file;
            if (res.size != null) msg += '（' + fmtBytes(res.size) + '）';
            toast(msg, 'ok');
            return loadBackups();
        }, function (err) {
            toast('备份失败：' + err.message, 'err');
        }).then(function () {
            backupBusy = false;
            setBtnBusy('ohBackupRun', false);
            setBackupButtonsDisabled(false);
        });
    }

    /** 恢复：先输入确认词 RESTORE，再二次确认弹框，最后调用接口 */
    function onRestoreBackup(file) {
        if (!file || backupBusy) return;
        showPrompt({
            title: '恢复数据库',
            message: '将用备份文件 ' + file + ' 覆盖当前数据库。\n恢复前会自动备份当前库。\n请输入确认词 RESTORE：',
            expectWord: 'RESTORE',
            placeholder: 'RESTORE',
            okText: '下一步'
        }).then(function (val) {
            if (val === null) return;
            return showConfirm({
                title: '二次确认',
                message: '恢复会覆盖当前数据库并短暂中断服务，确认继续吗？\n备份文件：' + file,
                okText: '确认恢复',
                danger: true
            }).then(function (ok) {
                if (!ok) return;
                backupBusy = true;
                setBackupButtonsDisabled(true);
                apiPost('ops/backup/restore', { file: file, confirm: 'RESTORE' }).then(function (res) {
                    res = res || {};
                    var msg = '恢复成功';
                    if (res.preBackup) msg += '，恢复前已自动备份：' + res.preBackup;
                    toast(msg, 'ok');
                    return loadBackups();
                }, function (err) {
                    toast('恢复失败：' + err.message, 'err');
                }).then(function () {
                    backupBusy = false;
                    setBackupButtonsDisabled(false);
                });
            });
        });
    }

    // ===================== 审计 =====================

    function resultBadge(r) {
        var raw = r == null ? '' : String(r);
        var s = raw.toLowerCase();
        if (s === 'ok' || s === 'success' || s === 'true') return '<span class="oh-badge ok">' + esc(raw) + '</span>';
        if (s === 'fail' || s === 'failed' || s === 'false' || s === 'error') return '<span class="oh-badge err">' + esc(raw) + '</span>';
        return '<span class="oh-badge plain">' + esc(raw || '-') + '</span>';
    }

    function renderAudit(list) {
        list = list || [];
        var $wrap = $('#ohAuditList');
        if (!list.length) {
            $wrap.html('<div class="oh-empty">暂无审计记录</div>');
            return;
        }
        var html = '';
        for (var i = 0; i < list.length; i++) {
            var it = list[i] || {};
            html += '<div class="oh-card">'
                + '<div class="oh-audit-top">'
                + '<span class="oh-audit-action">' + esc(it.action || '-') + '</span>'
                + resultBadge(it.result)
                + '</div>'
                + '<div class="oh-audit-meta">' + esc(fmtTime(it.createdAt))
                + ' · ' + esc(it.username || '-')
                + ' · 耗时 ' + esc(fmtCost(it.costMs))
                + '</div>'
                + '</div>';
        }
        $wrap.html(html);
    }

    function loadAudit() {
        if (auditLoading) return Promise.resolve();
        auditLoading = true;
        return apiGet('ops/audit/list', { limit: 50 }).then(function (list) {
            renderAudit(list || []);
            auditLoadedOnce = true;
            $('#ohAuditUpdated').text('更新于 ' + nowClock());
        }, function (err) {
            if (!auditLoadedOnce) {
                $('#ohAuditList').html('<div class="oh-empty">加载失败：' + esc(err.message) + '</div>');
            }
            $('#ohAuditUpdated').text('刷新失败（' + nowClock() + '）');
        }).then(function () {
            auditLoading = false;
        });
    }

    // ===================== 页面可见性（自动轮询暂停/恢复） =====================

    function onVisibilityChange() {
        if (!started) return;
        if (document.hidden) {
            stopTabTimers();
        } else {
            // 回到前台立即刷新一次并恢复轮询
            enterTab(currentTab);
        }
    }

    // ===================== 事件绑定 / 初始化 =====================

    function goBack() {
        // 卡片式导航：子页返回菜单页；已在菜单页则回 H5 工作台
        if (currentTab !== 'menu') {
            switchTab('menu');
        } else {
            location.href = 'h5.html';
        }
    }

    function bindEvents() {
        $('#ohBack').on('click', goBack);

        // 卡片菜单导航
        $('#ohMenuGrid').on('click', '.oh-menu-card', function () {
            switchTab($(this).data('tab'));
        });

        // 总览
        $('#ohOvRefresh').on('click', function () {
            setBtnBusy('ohOvRefresh', true, '刷新中…');
            loadOverview().then(function () { setBtnBusy('ohOvRefresh', false); });
        });

        // 服务（列表重渲染，用事件委托）
        $('#ohSvcRefresh').on('click', function () {
            setBtnBusy('ohSvcRefresh', true, '刷新中…');
            loadServices().then(function () { setBtnBusy('ohSvcRefresh', false); });
        });
        $('#ohSvcList').on('click', '.oh-restart-btn', function () {
            onRestartService($(this).data('name'));
        });

        // 日志
        $('#ohLogQuery').on('click', function () {
            readLogFilters();
            fetchLogs(true).then(scheduleLogs);
        });
        $('#ohLogKeyword').on('keydown', function (e) {
            if (e.which === 13) {
                readLogFilters();
                fetchLogs(true).then(scheduleLogs);
            }
        });
        $('#ohLogAuto').on('change', function () {
            if ($(this).prop('checked')) {
                fetchLogs(true).then(scheduleLogs);
            } else {
                clearTimeout(timers.logs);
                timers.logs = null;
            }
        });

        // 备份
        $('#ohBkRefresh').on('click', function () {
            setBtnBusy('ohBkRefresh', true, '刷新中…');
            loadBackups().then(function () { setBtnBusy('ohBkRefresh', false); });
        });
        $('#ohBackupRun').on('click', onBackupRun);
        $('#ohBackupList').on('click', '.oh-restore-btn', function () {
            onRestoreBackup($(this).data('file'));
        });

        // 审计
        $('#ohAuditRefresh').on('click', function () {
            setBtnBusy('ohAuditRefresh', true, '刷新中…');
            loadAudit().then(function () { setBtnBusy('ohAuditRefresh', false); });
        });

        document.addEventListener('visibilitychange', onVisibilityChange);
    }

    function startConsole() {
        started = true;
        bindEvents();
        switchTab('menu');
    }

    $(function () {
        // 非管理员拦截：运维台仅管理员可用。先验身份（ops/whoami，唯一不要求 admin 的 ops 端点），
        // role != 0 提示后跳回 H5 工作台，页面其余逻辑不再初始化
        apiGet('ops/whoami').then(function (me) {
            if (!me || Number(me.role) !== 0) {
                toast('运维管理台仅管理员可用，正在返回工作台…', 'err');
                setTimeout(function () { location.href = 'h5.html'; }, 900);
                return;
            }
            $('#ohUser').text(me.username || '');
            $('#ohUser2').text(me.username || '');
            startConsole();
        }, function (err) {
            // 401（未登录/会话过期）已由 apiRequest 统一跳登录页，这里不再处理；
            // 其它异常（网络/服务异常）同样回 H5 工作台兜底
            if (err && err.message && err.message.indexOf('未登录') >= 0) return;
            toast('身份校验失败，正在返回工作台…', 'err');
            setTimeout(function () { location.href = 'h5.html'; }, 900);
        });
    });

})();
