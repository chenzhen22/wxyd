/* ============================================================
   小泽助手 · 运维管理台 前端逻辑
   - app 接口：ops/...（相对路径，api-suffix.js 自动追加 .do）
   - 桌面壳通道：http://127.0.0.1:18090/shell/...（仅桌面端可用）
   - 三色语义：绿=正常、黄=降级、红=故障、灰=未知/检测中
   ============================================================ */
(function () {
    'use strict';

    var SHELL_BASE = 'http://127.0.0.1:18090';
    var TABS = ['overview', 'service', 'deploy', 'modelManage', 'appVersion', 'menuManage', 'patrol', 'shell', 'logs', 'backup', 'audit'];

    var currentTab = 'overview';
    var shellAvailable = false;
    var powerBusy = false;
    // 开关机状态：true=已开机（隐藏开机按钮） false=已关机（隐藏关机按钮）。
    // 页面由应用自身服务，能打开即应用在运行，初始为 true；由总览轮询与开关机任务结果刷新。
    var appUp = true;
    var powerJob = null;
    var deployJob = null;

    var overviewLoading = false;
    var serviceLoading = false;
    var auditLoading = false;
    var overviewLoadedOnce = false;
    var auditLoadedOnce = false;
    var lastServiceList = [];

    var svcRestarting = {};
    var backupBusy = false;

    var logsState = {
        applied: { source: 'app', level: '', keyword: '', tail: '200' },
        loading: false,
        loaded: false
    };

    var timers = { overview: null, service: null, audit: null, logs: null };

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

    function fmtCost(ms) {
        if (ms == null || ms === '' || isNaN(ms)) return '-';
        var v = Number(ms);
        if (v < 1000) return v + ' ms';
        return trimNum(v / 1000, 2) + ' s';
    }

    function lastLine(text) {
        if (!text) return '';
        var arr = String(text).replace(/\r/g, '').split('\n');
        for (var i = arr.length - 1; i >= 0; i--) {
            var s = arr[i].trim();
            if (s) return s.length > 160 ? s.slice(0, 160) + '…' : s;
        }
        return '';
    }

    function isNearBottom(el) {
        if (!el) return true;
        return el.scrollTop + el.clientHeight >= el.scrollHeight - 40;
    }

    // ===================== Toast =====================

    function toast(msg, type) {
        var $box = $('#opsToasts');
        if (!$box.length) {
            $box = $('<div id="opsToasts" class="ops-toasts"></div>').appendTo('body');
        }
        var $t = $('<div class="ops-toast"></div>').addClass(type || 'info').text(msg);
        $box.append($t);
        setTimeout(function () {
            $t.addClass('out');
            setTimeout(function () { $t.remove(); }, 320);
        }, 3600);
    }

    // ===================== 页面内弹框 =====================

    var modalState = null;

    function openModal(opts) {
        return new Promise(function (resolve) {
            if (modalState) {
                var old = modalState;
                modalState = null;
                old.resolve({ ok: false });
            }
            modalState = { resolve: resolve, opts: opts };
            $('#opsModalTitle').text(opts.title || '提示');
            $('#opsModalMsg').text(opts.message || '');
            var $input = $('#opsModalInput');
            if (opts.input) {
                $('#opsModalInputWrap').show();
                $input.val('').attr('placeholder', opts.placeholder || '')
                    .attr('type', opts.password ? 'password' : 'text');
            } else {
                $('#opsModalInputWrap').hide();
            }
            $('#opsModalError').text('');
            $('#opsModalOk')
                .text(opts.okText || '确认')
                .attr('class', opts.danger ? 'btn-primary ops-btn-danger-solid' : 'btn-primary');
            $('#opsModal').show();
            setTimeout(function () {
                if (opts.input) $input.trigger('focus');
                else $('#opsModalOk').trigger('focus');
            }, 30);
        });
    }

    function closeModal(result) {
        var st = modalState;
        modalState = null;
        $('#opsModal').hide();
        if (st) st.resolve(result || { ok: false });
    }

    function onModalOk() {
        if (!modalState || modalState.checking) return;
        var opts = modalState.opts;
        if (opts.input) {
            var val = String($('#opsModalInput').val() || '');
            if (opts.expectWord && val.trim() !== opts.expectWord) {
                $('#opsModalError').text('确认词不正确，请输入 ' + opts.expectWord);
                $('#opsModalInput').trigger('focus');
                return;
            }
            // 异步校验（如关机前核对管理员密码）：失败留在弹框内提示，不关闭
            if (opts.validate) {
                modalState.checking = true;
                var $ok = $('#opsModalOk').prop('disabled', true).text(opts.validatingText || '校验中…');
                $('#opsModalError').text('');
                opts.validate(val).then(function () {
                    modalState.checking = false;
                    $ok.prop('disabled', false).text(opts.okText || '确认');
                    closeModal({ ok: true, value: val });
                }, function (err) {
                    modalState.checking = false;
                    $ok.prop('disabled', false).text(opts.okText || '确认');
                    $('#opsModalError').text((err && err.message) || '校验失败');
                    $('#opsModalInput').trigger('focus').trigger('select');
                });
                return;
            }
            closeModal({ ok: true, value: opts.expectWord ? val.trim() : val });
        } else {
            closeModal({ ok: true });
        }
    }

    function showConfirm(opts) {
        return openModal({
            title: opts.title,
            message: opts.message,
            okText: opts.okText,
            danger: opts.danger
        }).then(function (r) {
            return !!(r && r.ok);
        });
    }

    function showPrompt(opts) {
        return openModal({
            title: opts.title,
            message: opts.message,
            okText: opts.okText,
            danger: opts.danger,
            input: true,
            placeholder: opts.placeholder,
            expectWord: opts.expectWord
        }).then(function (r) {
            return (r && r.ok) ? r.value : null;
        });
    }

    // ===================== 迁入模块兼容层 =====================
    // patrol.js / appversion.js / gateway.js / menu-manage.js 原依赖工作台 index.js
    // 提供的全局弹框工具（alterModal / confirmModal / toast）；模块迁入运维台后，
    // 在此以本页 toast / 弹框等价实现，模块文件本身不做改动。
    window.toast = function (msg) { toast(String(msg)); };
    window.alterModal = function (msg) { toast(String(msg)); };
    window.confirmModal = function (msg, onOk) {
        showConfirm({ title: '提示', message: String(msg) }).then(function (ok) {
            if (ok && typeof onOk === 'function') onOk();
        });
    };

    // ===================== app 接口封装 =====================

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
            var opts = { url: url, type: method, dataType: 'json' };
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
                    // 会话过期 → 回登录页（登录后回跳运维台，已记住密码则自动登录）
                    setTimeout(function () {
                        location.href = 'login.html?next=' + encodeURIComponent('ops.html');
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

    // ===================== 壳通道（127.0.0.1:18090） =====================

    function shellRequest(method, path, body, timeoutMs) {
        var ctrl = (typeof AbortController !== 'undefined') ? new AbortController() : null;
        var timer = setTimeout(function () {
            if (ctrl) {
                try { ctrl.abort(); } catch (e) {}
            }
        }, timeoutMs || 8000);
        var opts = { method: method, mode: 'cors' };
        if (ctrl) opts.signal = ctrl.signal;
        if (body !== undefined && body !== null) {
            opts.headers = { 'Content-Type': 'application/json' };
            opts.body = JSON.stringify(body);
        }
        return fetch(SHELL_BASE + path, opts).then(function (resp) {
            return resp.text().then(function (text) {
                clearTimeout(timer);
                var data = null;
                if (text) {
                    try { data = JSON.parse(text); } catch (e) { data = null; }
                }
                if (!resp.ok) {
                    var msg = (data && (data.message || data.error || data.errorMsg || data.msg))
                        || ('HTTP ' + resp.status);
                    throw new Error(msg);
                }
                if (data === null && text) throw new Error('壳通道响应格式异常');
                return data || {};
            });
        }, function (err) {
            clearTimeout(timer);
            if (err && err.name === 'AbortError') throw new Error('请求超时');
            throw new Error('壳通道不可用');
        });
    }

    function probeShell() {
        // 用轻量 ping 判断通道存活（/shell/status 需查询 WSL，耗时 2~4 秒会误判超时）
        return shellRequest('GET', '/shell/ping', null, 1500).then(function () {
            shellAvailable = true;
        }, function () {
            shellAvailable = false;
        });
    }

    function applyShellState() {
        var $start = $('#btnPowerStart');
        var $stop = $('#btnPowerStop');
        var $badge = $('#shellBadge');
        // 按开关机状态显隐：已开机不显示开机按钮，已关机不显示关机按钮
        $start.toggle(appUp !== true);
        $stop.toggle(appUp !== false);
        if (shellAvailable) {
            $badge.text('桌面端已连接').removeClass('off').addClass('on');
            $start.prop('disabled', powerBusy).attr('title', '启动 WSL / MySQL / 应用');
            $stop.prop('disabled', powerBusy).attr('title', '停止应用并关闭 WSL（需输入管理员密码）');
            $('#deployGate').hide();
        } else {
            $badge.text('非桌面端').removeClass('on').addClass('off');
            $start.prop('disabled', true).attr('title', '请通过桌面端小泽助手操作');
            $stop.prop('disabled', true).attr('title', '请通过桌面端小泽助手操作');
            $('#deployGate').show();
        }
        updateDeployButtons();
    }

    // ===================== 顶部：全局健康灯 / 电源 =====================

    function setHealth(cls, text) {
        $('#healthDot').attr('class', 'ops-dot ' + cls);
        $('#healthText').text(text);
    }

    function onPowerStart() {
        if (!shellAvailable || powerBusy) return;
        powerBusy = true;
        applyShellState();
        $('#powerStatus').text('开机中…');
        shellRequest('POST', '/shell/power/start', {}, 8000).then(function (res) {
            res = res || {};
            if (res.jobId) {
                pollPowerJob(res.jobId, '开机');
            } else {
                powerBusy = false;
                $('#powerStatus').text('');
                applyShellState();
                toast('开机指令已下发', 'ok');
            }
        }, function (err) {
            powerBusy = false;
            $('#powerStatus').text('');
            applyShellState();
            toast('开机失败：' + err.message, 'err');
        });
    }

    /** 开关机任务轮询：label 为「开机」/「关机」，完成后据此刷新电源按钮显隐 */
    function pollPowerJob(jobId, label) {
        label = label || '开机';
        powerJob = { jobId: jobId, timer: null };
        function tick() {
            shellRequest('GET', '/shell/job/status?jobId=' + encodeURIComponent(jobId), null, 5000).then(function (st) {
                st = st || {};
                if (st.state === 'running' || !st.state) {
                    var stage = st.stage ? (' · ' + st.stage) : '';
                    var pct = (st.progress != null && st.progress !== '') ? (' ' + st.progress + '%') : '';
                    $('#powerStatus').text(label + '中' + pct + stage);
                    if (powerJob) powerJob.timer = setTimeout(tick, 1000);
                    return;
                }
                powerBusy = false;
                powerJob = null;
                $('#powerStatus').text('');
                if (st.state === 'success') {
                    // 开/关机完成：立即刷新电源按钮显隐
                    appUp = (label !== '关机');
                    toast(label === '关机' ? '已关机' : '开机完成', 'ok');
                } else if (st.state === 'rolled_back') {
                    toast(label + '失败（已回滚）', 'err');
                } else {
                    toast(label + '失败：' + (lastLine(st.log) || '请查看桌面端日志'), 'err');
                }
                applyShellState();
                probeShell().then(applyShellState);
                if (currentTab === 'overview') loadOverview();
                if (currentTab === 'service') loadServices();
            }, function (err) {
                powerBusy = false;
                powerJob = null;
                $('#powerStatus').text('');
                applyShellState();
                toast('无法获取' + label + '进度：' + err.message, 'err');
            });
        }
        tick();
    }

    /** 关机二次确认：后端比对当前登录管理员的密码（SM4 解密比对，不落日志） */
    function verifyAdminPassword(pwd) {
        return apiPost('ops/verify-password', { password: pwd == null ? '' : pwd }).then(function (body) {
            if (!body || body.verified !== true) throw new Error('密码校验未通过');
        });
    }

    function onPowerStop() {
        if (!shellAvailable || powerBusy) return;
        openModal({
            title: '关机确认',
            message: '将停止应用、MySQL、公网隧道并关闭 WSL，公网访问将中断。请输入管理员密码确认关机。',
            okText: '确认关机',
            danger: true,
            input: true,
            password: true,
            placeholder: '请输入管理员密码',
            validate: verifyAdminPassword,
            validatingText: '密码校验中…'
        }).then(function (r) {
            if (!r || !r.ok) return;
            powerBusy = true;
            applyShellState();
            $('#powerStatus').text('关机中…');
            shellRequest('POST', '/shell/power/stop', {}, 8000).then(function (res) {
                res = res || {};
                if (res.jobId) {
                    pollPowerJob(res.jobId, '关机');
                } else {
                    powerBusy = false;
                    $('#powerStatus').text('');
                    applyShellState();
                    toast('关机指令已下发', 'ok');
                }
            }, function (err) {
                powerBusy = false;
                $('#powerStatus').text('');
                applyShellState();
                toast('关机失败：' + err.message, 'err');
            });
        });
    }

    // ===================== 总览 =====================

    function setCard(selector, cls, stateText, mainText, subText) {
        var $card = $(selector);
        $card.find('[data-role="dot"]').attr('class', 'ops-dot ' + cls);
        $card.find('[data-role="state"]').attr('class', 'ops-card-state ' + cls).text(stateText);
        $card.find('[data-role="main"]').text(mainText);
        $card.find('[data-role="sub"]').text(subText);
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

        // WSL / 保活
        var wslCls, wslState;
        if (keeper.up === true) { wslCls = 'ok'; wslState = '运行中'; }
        else if (keeper.up === false) { wslCls = 'err'; wslState = '故障'; }
        else { wslCls = 'idle'; wslState = '未知'; }
        setCard('#cardWsl', wslCls, wslState,
            fmtMb(sys.memUsedMb) + ' / ' + fmtMb(sys.memTotalMb),
            'CPU ' + fmtNum(sys.cpuPercent, 1) + '% · 保活进程 ' + (keeper.up === true ? '正常' : (keeper.up === false ? '缺失' : '未知')));

        // MySQL
        var mysqlCls = mysql.up === true ? 'ok' : (mysql.up === false ? 'err' : 'idle');
        setCard('#cardMysql', mysqlCls,
            mysql.up === true ? '正常' : (mysql.up === false ? '故障' : '未知'),
            '端口 3306',
            mysql.up === true ? '数据库连接正常' : (mysql.up === false ? '数据库不可用' : '尚未检测'));

        // 公网隧道
        var tunCls, tunState;
        if (tunnel.up === true && tunnel.publicOk === true) { tunCls = 'ok'; tunState = '正常'; }
        else if (tunnel.up === true && tunnel.publicOk === false) { tunCls = 'warn'; tunState = '降级'; }
        else if (tunnel.up === false) { tunCls = 'err'; tunState = '故障'; }
        else if (tunnel.up === true) { tunCls = 'idle'; tunState = '未知'; }
        else { tunCls = 'idle'; tunState = '未知'; }
        var pubText = tunnel.publicOk === true ? '正常' : (tunnel.publicOk === false ? '异常' : '未知');
        setCard('#cardTunnel', tunCls, tunState,
            tunnel.service || 'cloudflared',
            '公网探测 ' + pubText + ' · 服务 ' + (tunnel.up === true ? 'active' : (tunnel.up === false ? 'inactive' : '未知')));

        // 应用
        var appCls = app.up === true ? 'ok' : (app.up === false ? 'err' : 'idle');
        setCard('#cardApp', appCls,
            app.up === true ? '运行中' : (app.up === false ? '故障' : '未知'),
            app.up === true ? fmtDuration(app.uptimeMs) : '不可用',
            'PID ' + (app.pid != null ? app.pid : '-') + ' · 堆 ' + fmtMb(jvm.heapUsedMb) + ' / ' + fmtMb(jvm.heapMaxMb));

        // 资源
        var memPct = null;
        if (sys.memUsedMb != null && sys.memTotalMb) {
            memPct = Number(sys.memUsedMb) / Number(sys.memTotalMb) * 100;
        }
        var diskPct = sys.diskPercent != null ? Number(sys.diskPercent)
            : (sys.diskTotalGb ? Number(sys.diskUsedGb) / Number(sys.diskTotalGb) * 100 : null);
        var heapPct = null;
        if (jvm.heapUsedMb != null && jvm.heapMaxMb) {
            heapPct = Number(jvm.heapUsedMb) / Number(jvm.heapMaxMb) * 100;
        }

        $('#resCpu').text(sys.cpuPercent != null ? fmtNum(sys.cpuPercent, 1) + '%' : '—');
        setBar('resCpuBar', sys.cpuPercent);

        $('#resMem').text(sys.memUsedMb != null
            ? (fmtMb(sys.memUsedMb) + ' / ' + fmtMb(sys.memTotalMb) + (memPct != null ? ' (' + fmtNum(memPct, 0) + '%)' : ''))
            : '—');
        setBar('resMemBar', memPct);

        $('#resDisk').text(sys.diskUsedGb != null
            ? (fmtGb(sys.diskUsedGb) + ' / ' + fmtGb(sys.diskTotalGb) + (diskPct != null ? ' (' + fmtNum(diskPct, 0) + '%)' : ''))
            : '—');
        setBar('resDiskBar', diskPct);

        $('#resHeap').text(jvm.heapUsedMb != null
            ? (fmtMb(jvm.heapUsedMb) + ' / ' + fmtMb(jvm.heapMaxMb) + (heapPct != null ? ' (' + fmtNum(heapPct, 0) + '%)' : ''))
            : '—');
        setBar('resHeapBar', heapPct);

        // 全局健康灯
        var healthy = app.up === true && mysql.up === true && tunnel.up === true
            && tunnel.publicOk === true && keeper.up === true;
        setHealth(healthy ? 'ok' : 'err', healthy ? '全部正常' : '存在异常');

        // 开关机状态（决定顶部电源按钮显隐）
        appUp = (app.up === true);
        applyShellState();

        $('#ovUpdatedAt').text('更新于 ' + nowClock());
        overviewLoadedOnce = true;
    }

    function renderOverviewError(err) {
        // 总览拉取失败：应用可能已关机/重启中，显示开机按钮（恢复后轮询会自动纠正）
        appUp = false;
        applyShellState();
        setHealth('idle', '检测异常');
        $('#ovUpdatedAt').text('刷新失败（' + nowClock() + '）：' + err.message);
        if (!overviewLoadedOnce) {
            toast('总览加载失败：' + err.message, 'err');
        }
    }

    function resultBadge(r) {
        var raw = r == null ? '' : String(r);
        var s = raw.toLowerCase();
        if (s === 'ok' || s === 'success' || s === 'true') return '<span class="ops-tag ok">' + esc(raw) + '</span>';
        if (s === 'fail' || s === 'failed' || s === 'false' || s === 'error') return '<span class="ops-tag err">' + esc(raw) + '</span>';
        return '<span class="ops-tag">' + esc(raw || '-') + '</span>';
    }

    function renderEvents(list) {
        list = list || [];
        if (!list.length) {
            $('#ovEvents').html('<tr><td colspan="4" class="ops-empty">暂无事件</td></tr>');
            return;
        }
        var html = '';
        for (var i = 0; i < list.length; i++) {
            var it = list[i] || {};
            html += '<tr>'
                + '<td class="ops-nowrap">' + esc(fmtTime(it.createdAt)) + '</td>'
                + '<td>' + esc(it.username || '-') + '</td>'
                + '<td>' + esc(it.action || '-') + '</td>'
                + '<td>' + resultBadge(it.result) + '</td>'
                + '</tr>';
        }
        $('#ovEvents').html(html);
    }

    function loadOverview() {
        if (overviewLoading) return Promise.resolve();
        overviewLoading = true;
        return Promise.all([
            apiGet('ops/overview').then(renderOverview, function (err) {
                renderOverviewError(err);
            }),
            apiGet('ops/audit/list', { limit: 10 }).then(function (list) {
                renderEvents(list);
            }, function (err) {
                if (!overviewLoadedOnce) {
                    $('#ovEvents').html('<tr><td colspan="4" class="ops-empty">加载失败：' + esc(err.message) + '</td></tr>');
                }
            })
        ]).then(function () {
            overviewLoading = false;
        }, function () {
            overviewLoading = false;
        });
    }

    function scheduleOverview() {
        clearTimeout(timers.overview);
        if (currentTab !== 'overview') return;
        timers.overview = setTimeout(function () {
            if (currentTab !== 'overview') return;
            loadOverview().then(scheduleOverview);
        }, 4000);
    }

    function enterOverview() {
        loadOverview();
        scheduleOverview();
    }

    // ===================== 服务 =====================

    var SVC_LABEL = { app: '应用', mysql: 'MySQL', cloudflared: '公网隧道', keeper: 'WSL 保活' };
    var SVC_RESTARTABLE = { app: true, mysql: true, cloudflared: true };

    function svcLabel(name, label) {
        return label || SVC_LABEL[name] || name;
    }

    function renderServices(list) {
        list = list || [];
        lastServiceList = list;
        if (!list.length) {
            $('#svcBody').html('<tr><td colspan="6" class="ops-empty">暂无服务信息</td></tr>');
            return;
        }
        var html = '';
        for (var i = 0; i < list.length; i++) {
            var s = list[i] || {};
            var name = s.name || '';
            var up = s.up === true;
            var label = svcLabel(name, s.label);
            var busy = !!svcRestarting[name];
            var btn;
            if (SVC_RESTARTABLE[name]) {
                btn = '<button class="btn-main ops-btn-sm btn-svc-restart" type="button" data-name="' + esc(name) + '"'
                    + (busy ? ' disabled' : '') + '>' + (busy ? '重启中…' : '重启') + '</button>';
            } else {
                btn = '<span class="ops-muted">—</span>';
            }
            html += '<tr>'
                + '<td>' + esc(label) + ' <span class="ops-muted">' + esc(name) + '</span></td>'
                + '<td><span class="ops-dot ' + (up ? 'ok' : 'err') + '"></span> ' + (up ? '运行中' : '已停止') + '</td>'
                + '<td>' + (s.pid != null && s.pid !== '' ? esc(s.pid) : '-') + '</td>'
                + '<td>' + (up && s.uptimeMs != null ? esc(fmtDuration(s.uptimeMs)) : '-') + '</td>'
                + '<td class="ops-detail-cell">' + esc(s.detail || '-') + '</td>'
                + '<td>' + btn + '</td>'
                + '</tr>';
        }
        $('#svcBody').html(html);
    }

    function loadServices() {
        if (serviceLoading) return Promise.resolve();
        serviceLoading = true;
        return apiGet('ops/service/list').then(function (list) {
            renderServices(list);
            $('#svcUpdatedAt').text('更新于 ' + nowClock());
        }, function (err) {
            if (!lastServiceList.length) {
                $('#svcBody').html('<tr><td colspan="6" class="ops-empty">加载失败：' + esc(err.message) + '</td></tr>');
            }
            $('#svcUpdatedAt').text('刷新失败（' + nowClock() + '）');
        }).then(function () {
            serviceLoading = false;
        });
    }

    function scheduleService() {
        clearTimeout(timers.service);
        if (currentTab !== 'service') return;
        timers.service = setTimeout(function () {
            if (currentTab !== 'service') return;
            loadServices().then(scheduleService);
        }, 5000);
    }

    function enterService() {
        loadServices();
        scheduleService();
    }

    function onRestartService(name) {
        if (!name || svcRestarting[name]) return;
        var label = svcLabel(name, '');
        var extra = name === 'app' ? '应用将中断约 15–30 秒，页面会自动刷新状态。' : '服务将短暂中断，页面会自动刷新状态。';
        showConfirm({
            title: '重启服务',
            message: '确认重启 ' + label + '（' + name + '）？' + extra,
            okText: '确认重启',
            danger: true
        }).then(function (ok) {
            if (!ok) return;
            svcRestarting[name] = true;
            $('.btn-svc-restart[data-name="' + name + '"]').prop('disabled', true).text('重启中…');
            apiPost('ops/service/restart', { name: name }).then(function (res) {
                res = res || {};
                toast(res.message || (label + ' 重启指令已下发'), 'ok');
                setTimeout(function () {
                    delete svcRestarting[name];
                    loadServices();
                }, 2500);
            }, function (err) {
                delete svcRestarting[name];
                toast('重启失败：' + err.message, 'err');
                loadServices();
            });
        });
    }

    // ===================== 部署 =====================

    function updateDeployButtons(forceBusy) {
        var busy = forceBusy === true || (deployJob && !deployJob.finished);
        var disabled = !shellAvailable || !!busy;
        var $btns = $('#btnDeploy, #btnRollbackPrev, #deployHistory .btn-rb');
        $btns.prop('disabled', disabled);
        if (!shellAvailable) {
            $btns.attr('title', '请通过桌面端小泽助手操作');
        } else {
            $btns.removeAttr('title');
        }
    }

    function renderDeployCurrent(cur) {
        if (!cur || !cur.file) {
            $('#deployCurrent').html('<span class="ops-muted">暂无当前版本信息</span>');
            return;
        }
        $('#deployCurrent').html('<div class="ops-current-grid">'
            + '<div><span>文件</span><b>' + esc(cur.file) + '</b></div>'
            + '<div><span>大小</span><b>' + esc(fmtBytes(cur.size)) + '</b></div>'
            + '<div><span>时间</span><b>' + esc(fmtTime(cur.time)) + '</b></div>'
            + '<div><span>提交</span><b>' + esc(cur.gitRev || '-') + '</b></div>'
            + '</div>');
    }

    function renderDeployHistory(releases) {
        releases = releases || [];
        if (!releases.length) {
            $('#deployHistory').html('<tr><td colspan="4" class="ops-empty">暂无版本记录</td></tr>');
            return;
        }
        var html = '';
        for (var i = 0; i < releases.length; i++) {
            var r = releases[i] || {};
            html += '<tr>'
                + '<td class="ops-nowrap">' + esc(fmtTime(r.time)) + '</td>'
                + '<td>' + esc(r.file || '-') + '</td>'
                + '<td>' + esc(fmtBytes(r.size)) + '</td>'
                + '<td><button class="btn-main ops-btn-sm btn-rb" type="button" data-file="' + esc(r.file || '') + '">回滚</button></td>'
                + '</tr>';
        }
        $('#deployHistory').html(html);
        updateDeployButtons();
    }

    function loadDeploy() {
        if (!shellAvailable) {
            $('#deployCurrent').html('<span class="ops-muted">桌面端通道不可用，无法读取当前版本</span>');
            $('#deployHistory').html('<tr><td colspan="4" class="ops-empty">请通过桌面端小泽助手操作</td></tr>');
            updateDeployButtons();
            return Promise.resolve();
        }
        return shellRequest('GET', '/shell/deploy/history', null, 6000).then(function (res) {
            res = res || {};
            renderDeployCurrent(res.current);
            renderDeployHistory(res.releases || []);
        }, function (err) {
            $('#deployCurrent').html('<span class="ops-err-text">读取失败：' + esc(err.message) + '</span>');
            $('#deployHistory').html('<tr><td colspan="4" class="ops-empty">读取失败：' + esc(err.message) + '</td></tr>');
        }).then(function () {
            updateDeployButtons();
        });
    }

    function enterDeploy() {
        if (!shellAvailable) {
            loadDeploy();
            // 进入部署页时重新探测一次壳通道（壳可能后启动）
            probeShell().then(function () {
                applyShellState();
                if (shellAvailable) loadDeploy();
            });
        } else {
            loadDeploy();
        }
        if (deployJob && !deployJob.finished) {
            if (deployJob.timer) clearTimeout(deployJob.timer);
            deployJob.timer = null;
            pollDeployJob();
        }
    }

    function showDeployBanner(type, msg) {
        $('#deployBanner').attr('class', 'ops-banner ' + type).text(msg).show();
    }

    function renderDeployJob(st) {
        var stateMap = { running: '运行中', success: '成功', failed: '失败', rolled_back: '已回滚' };
        var stText = stateMap[st.state] || st.state || '-';
        $('#jobState').text(stText).attr('class', 'ops-job-state ' + (st.state || ''));
        var stageText = st.stage || '—';
        if (st.startedAt) stageText += ' · 开始 ' + fmtTime(st.startedAt);
        if (st.endedAt) stageText += ' · 结束 ' + fmtTime(st.endedAt);
        $('#jobStage').text(stageText);
        var pct = (typeof st.progress === 'number') ? st.progress : parseFloat(st.progress);
        if (isNaN(pct)) pct = 0;
        pct = Math.max(0, Math.min(100, pct));
        $('#jobPercent').text(trimNum(pct, 0) + '%');
        $('#jobBar').css('width', pct + '%')
            .removeClass('ok fail err')
            .addClass(st.state === 'success' ? 'ok' : (st.state === 'failed' || st.state === 'rolled_back' ? 'err' : ''));
        var log = st.log || '';
        var $log = $('#jobLog');
        var atBottom = isNearBottom($log[0]);
        if ($log.text() !== log) {
            $log.text(log);
            if (atBottom) $log[0].scrollTop = $log[0].scrollHeight;
        }
    }

    function startDeployJob(jobId, type) {
        if (deployJob && deployJob.timer) clearTimeout(deployJob.timer);
        deployJob = { jobId: jobId, type: type || 'deploy', timer: null, finished: false, state: 'running' };
        $('#deployJobPanel').show();
        $('#deployBanner').hide().text('');
        $('#jobState').text('运行中').attr('class', 'ops-job-state running');
        $('#jobStage').text('准备中…');
        $('#jobPercent').text('0%');
        $('#jobBar').css('width', '0%').removeClass('ok fail err');
        $('#jobLog').text('');
        updateDeployButtons();
        pollDeployJob();
    }

    function pollDeployJob() {
        if (!deployJob || deployJob.finished) return;
        var job = deployJob;
        if (currentTab !== 'deploy') {
            job.timer = null;
            return;
        }
        shellRequest('GET', '/shell/job/status?jobId=' + encodeURIComponent(job.jobId), null, 5000).then(function (st) {
            if (deployJob !== job) return;
            st = st || {};
            renderDeployJob(st);
            if (st.state === 'running' || !st.state) {
                job.timer = setTimeout(pollDeployJob, 1000);
                return;
            }
            job.finished = true;
            job.state = st.state;
            job.timer = null;
            updateDeployButtons();
            if (st.state === 'success') {
                toast(job.type === 'rollback' ? '回滚成功' : '部署成功', 'ok');
                loadDeploy();
                if (currentTab === 'overview') loadOverview();
            } else if (st.state === 'rolled_back') {
                showDeployBanner('err', '部署失败，已自动回滚到上一版本。');
            } else {
                showDeployBanner('err', '部署失败：' + (lastLine(st.log) || '请查看下方日志'));
            }
        }, function () {
            if (deployJob !== job) return;
            $('#jobState').text('轮询异常，重试中…').attr('class', 'ops-job-state running');
            job.timer = setTimeout(pollDeployJob, 2000);
        });
    }

    function onDeployClick() {
        if (!shellAvailable || (deployJob && !deployJob.finished)) return;
        showConfirm({
            title: '一键部署',
            message: '将执行：mvn 构建 → 备份旧版 → 拷贝 → 重启 → 健康检查（失败自动回滚）。\n发布期间服务会短暂中断，确认开始？',
            okText: '开始部署'
        }).then(function (ok) {
            if (!ok) return;
            updateDeployButtons(true);
            shellRequest('POST', '/shell/deploy', {}, 8000).then(function (res) {
                res = res || {};
                if (!res.jobId) {
                    toast('部署任务未返回 jobId', 'err');
                    updateDeployButtons();
                    return;
                }
                startDeployJob(res.jobId, 'deploy');
            }, function (err) {
                toast('启动部署失败：' + err.message, 'err');
                updateDeployButtons();
            });
        });
    }

    function onRollback(file) {
        if (!shellAvailable) return;
        if (deployJob && !deployJob.finished) {
            toast('已有部署任务在执行，请等待完成', 'warn');
            return;
        }
        var target = file ? ('版本 ' + file) : '上一版本';
        showConfirm({
            title: '回滚版本',
            message: '确认回滚到' + target + '？将重启应用，期间服务会短暂中断。',
            okText: '确认回滚',
            danger: true
        }).then(function (ok) {
            if (!ok) return;
            updateDeployButtons(true);
            shellRequest('POST', '/shell/deploy/rollback', { file: file || '' }, 8000).then(function (res) {
                res = res || {};
                if (!res.jobId) {
                    toast('回滚任务未返回 jobId', 'err');
                    updateDeployButtons();
                    return;
                }
                startDeployJob(res.jobId, 'rollback');
            }, function (err) {
                toast('回滚失败：' + err.message, 'err');
                updateDeployButtons();
            });
        });
    }

    // ===================== 日志 =====================

    function readLogFilters() {
        logsState.applied.source = $('#logSource').val() || 'app';
        logsState.applied.level = $('#logLevel').val() || '';
        logsState.applied.keyword = String($('#logKeyword').val() || '').trim();
        logsState.applied.tail = $('#logTail').val() || '200';
    }

    function renderLogs(res, scrollToBottom) {
        res = res || {};
        var lines = res.lines || [];
        var $view = $('#logView');
        var el = $view[0];
        var atBottom = isNearBottom(el);
        var html = '';
        if (!lines.length) {
            html = '<span class="ops-log-empty">暂无日志</span>';
        } else {
            for (var i = 0; i < lines.length; i++) {
                var line = String(lines[i]);
                var cls = '';
                if (line.indexOf('ERROR') !== -1) cls = ' log-error';
                else if (line.indexOf('WARN') !== -1) cls = ' log-warn';
                html += '<div class="log-line' + cls + '">' + (esc(line) || ' ') + '</div>';
            }
        }
        $view.html(html);
        if (scrollToBottom || atBottom) el.scrollTop = el.scrollHeight;
        var total = (res.total != null ? res.total : lines.length);
        $('#logMeta').text('来源 ' + logsState.applied.source
            + ' · 共 ' + total + ' 行'
            + ' · 文件大小 ' + fmtBytes(res.fileSize));
    }

    function fetchLogs(scrollToBottom) {
        if (logsState.loading) return Promise.resolve();
        logsState.loading = true;
        var f = logsState.applied;
        var params = { source: f.source, tail: f.tail };
        if (f.level) params.level = f.level;
        if (f.keyword) params.keyword = f.keyword;
        return apiGet('ops/logs', params).then(function (res) {
            renderLogs(res, scrollToBottom);
            logsState.loaded = true;
        }, function (err) {
            $('#logMeta').html('<span class="ops-err-text">加载失败：' + esc(err.message) + '</span>');
        }).then(function () {
            logsState.loading = false;
        });
    }

    function scheduleLogs() {
        clearTimeout(timers.logs);
        if (currentTab !== 'logs') return;
        if (!$('#logAuto').prop('checked')) return;
        timers.logs = setTimeout(function () {
            if (currentTab !== 'logs' || !$('#logAuto').prop('checked')) return;
            fetchLogs(false).then(scheduleLogs);
        }, 1500);
    }

    function enterLogs() {
        fetchLogs(true).then(scheduleLogs);
    }

    function onClearLogs() {
        showPrompt({
            title: '清空应用日志',
            message: '将清空应用日志文件 nohup.out，此操作不可恢复。\n请输入确认词 CLEAR：',
            expectWord: 'CLEAR',
            placeholder: 'CLEAR',
            okText: '确认清空',
            danger: true
        }).then(function (val) {
            if (val === null) return;
            var $btn = $('#btnLogClear').prop('disabled', true).text('清空中…');
            apiPost('ops/logs/clear', { confirm: 'CLEAR' }).then(function () {
                toast('日志已清空', 'ok');
                fetchLogs(true).then(scheduleLogs);
            }, function (err) {
                toast('清空失败：' + err.message, 'err');
            }).then(function () {
                $btn.prop('disabled', false).text('清空');
            });
        });
    }

    // ===================== 备份 =====================

    function updateBackupButtons() {
        $('#btnBackupRun').prop('disabled', backupBusy);
        $('#backupBody .btn-backup-restore').prop('disabled', backupBusy);
    }

    function renderBackupFiles(files) {
        files = files || [];
        if (!files.length) {
            $('#backupBody').html('<tr><td colspan="4" class="ops-empty">暂无备份文件</td></tr>');
            return;
        }
        var html = '';
        for (var i = 0; i < files.length; i++) {
            var f = files[i] || {};
            html += '<tr>'
                + '<td class="ops-nowrap">' + esc(fmtTime(f.time)) + '</td>'
                + '<td>' + esc(f.file || '-') + '</td>'
                + '<td>' + esc(fmtBytes(f.size)) + '</td>'
                + '<td><button class="btn-main ops-btn-sm btn-backup-restore" type="button" data-file="' + esc(f.file || '') + '"'
                + (backupBusy ? ' disabled' : '') + '>恢复</button></td>'
                + '</tr>';
        }
        $('#backupBody').html(html);
    }

    function loadBackups() {
        return apiGet('ops/backup/list').then(function (res) {
            res = res || {};
            $('#backupDir').text(res.dir || '-');
            $('#backupKeep').text(res.keep != null ? (res.keep + ' 份') : '-');
            renderBackupFiles(res.files || []);
        }, function (err) {
            $('#backupDir').text('读取失败：' + err.message);
            $('#backupBody').html('<tr><td colspan="4" class="ops-empty">加载失败：' + esc(err.message) + '</td></tr>');
        }).then(function () {
            updateBackupButtons();
        });
    }

    function onBackupRun() {
        if (backupBusy) return;
        backupBusy = true;
        updateBackupButtons();
        $('#btnBackupRun').text('备份中…');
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
            updateBackupButtons();
            $('#btnBackupRun').text('立即备份');
        });
    }

    function onRestoreBackup(file) {
        if (!file || backupBusy) return;
        showPrompt({
            title: '恢复数据库',
            message: '将用备份文件 ' + file + ' 覆盖当前数据库。\n恢复前会自动备份当前库。\n请输入确认词 RESTORE：',
            expectWord: 'RESTORE',
            placeholder: 'RESTORE',
            okText: '确认恢复',
            danger: true
        }).then(function (val) {
            if (val === null) return;
            backupBusy = true;
            updateBackupButtons();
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
                updateBackupButtons();
            });
        });
    }

    // ===================== 审计 =====================

    function renderAudit(list) {
        list = list || [];
        if (!list.length) {
            $('#auditBody').html('<tr><td colspan="6" class="ops-empty">暂无审计记录</td></tr>');
            return;
        }
        var html = '';
        for (var i = 0; i < list.length; i++) {
            var it = list[i] || {};
            var params = it.params;
            if (params != null && typeof params === 'object') {
                try { params = JSON.stringify(params); } catch (e) { params = String(params); }
            }
            params = params == null ? '' : String(params);
            html += '<tr>'
                + '<td class="ops-nowrap">' + esc(fmtTime(it.createdAt)) + '</td>'
                + '<td>' + esc(it.username || '-') + '</td>'
                + '<td>' + esc(it.action || '-') + '</td>'
                + '<td class="ops-params" title="' + esc(params) + '">' + esc(params || '-') + '</td>'
                + '<td>' + resultBadge(it.result) + '</td>'
                + '<td class="ops-nowrap">' + esc(fmtCost(it.costMs)) + '</td>'
                + '</tr>';
        }
        $('#auditBody').html(html);
    }

    function loadAudit() {
        if (auditLoading) return Promise.resolve();
        auditLoading = true;
        return apiGet('ops/audit/list', { limit: 100 }).then(function (list) {
            renderAudit(list);
            $('#auditUpdatedAt').text('更新于 ' + nowClock());
            auditLoadedOnce = true;
        }, function (err) {
            if (!auditLoadedOnce) {
                $('#auditBody').html('<tr><td colspan="6" class="ops-empty">加载失败：' + esc(err.message) + '</td></tr>');
            }
            $('#auditUpdatedAt').text('刷新失败（' + nowClock() + '）：' + err.message);
        }).then(function () {
            auditLoading = false;
        });
    }

    function scheduleAudit() {
        clearTimeout(timers.audit);
        if (currentTab !== 'audit') return;
        timers.audit = setTimeout(function () {
            if (currentTab !== 'audit') return;
            loadAudit().then(scheduleAudit);
        }, 10000);
    }

    function enterAudit() {
        loadAudit();
        scheduleAudit();
    }

    // ===================== 页签切换 =====================

    function stopTabTimers() {
        clearTimeout(timers.overview);
        clearTimeout(timers.service);
        clearTimeout(timers.audit);
        clearTimeout(timers.logs);
        timers.overview = null;
        timers.service = null;
        timers.audit = null;
        timers.logs = null;
        if (deployJob && deployJob.timer) {
            clearTimeout(deployJob.timer);
            deployJob.timer = null;
        }
    }

    function switchTab(tab) {
        if (TABS.indexOf(tab) < 0) tab = 'overview';
        currentTab = tab;
        $('#opsMenu .menu-item').removeClass('active').filter('[data-tab="' + tab + '"]').addClass('active');
        $('.ops-section').removeClass('active');
        $('#sec-' + tab).addClass('active');
        stopTabTimers();
        if (tab === 'overview') enterOverview();
        else if (tab === 'service') enterService();
        else if (tab === 'deploy') enterDeploy();
        // 模型管理（自工作台迁入）：与工作台共用 gateway.js，模块内部已做幂等
        else if (tab === 'modelManage' && window.Gateway) Gateway.init();
        // 版本控制（自工作台迁入）：appversion.js 内部 initialized 幂等
        else if (tab === 'appVersion' && window.AppVersion) AppVersion.init();
        // 菜单管理（自工作台迁入）：mount 对已挂载容器自动重载数据
        else if (tab === 'menuManage' && window.MenuManage) MenuManage.mount($('#menuManageBody')[0]);
        // 巡检日报（自工作台迁入）：patrol.js 内部 loaded 幂等
        else if (tab === 'patrol' && window.Patrol) Patrol.init();
        else if (tab === 'shell') enterShell();
        else if (tab === 'logs') enterLogs();
        else if (tab === 'backup') loadBackups();
        else if (tab === 'audit') enterAudit();
    }

    // ===================== 终端（交互式 WSL bash，xterm.js） =====================

    var term = null;
    var fitAddon = null;
    var termWs = null;
    var termConnecting = false;
    var RESIZE_PREFIX = '\u0000RES:';

    function setTermState(text, cls) {
        var $s = $('#termState').text(text).removeClass('term-on term-off term-idle');
        if (cls) $s.addClass(cls);
    }

    function updateTermBtn() {
        var connected = termWs && termWs.readyState === 1;
        $('#btnTermToggle').text(connected ? '断开' : '连接');
    }

    function ensureTerm() {
        if (term) return;
        term = new Terminal({
            cursorBlink: true,
            fontSize: 14,
            fontFamily: 'Consolas, "Microsoft YaHei Mono", "Courier New", monospace',
            scrollback: 5000,
            theme: {
                background: '#0d1117',
                foreground: '#e6edf3',
                cursor: '#7ee787',
                selectionBackground: '#264f78'
            }
        });
        fitAddon = new FitAddon.FitAddon();
        term.loadAddon(fitAddon);
        term.open($('#termHost')[0]);
        fitTerminal();
        term.onData(function (data) {
            if (termWs && termWs.readyState === 1) termWs.send(data);
        });
        $(window).on('resize', fitTerminal);
        term.writeln('\u001b[90m（WSL 交互式终端，支持 vim / top 等全屏程序）\u001b[0m');
    }

    function fitTerminal() {
        if (!term || !fitAddon) return;
        // 页签不可见时跳过，避免按 0 尺寸收缩
        if ($('#sec-shell').is(':hidden')) return;
        try {
            // 终端占满可视区剩余高度（底部留 24px 余量）
            var top = $('#termBox')[0].getBoundingClientRect().top;
            var avail = window.innerHeight - top - 24;
            if (avail > 260) {
                $('#termBox').css('height', avail + 'px');
            }
            fitAddon.fit();
            syncTermSize();
        } catch (e) { }
    }

    function syncTermSize() {
        if (termWs && termWs.readyState === 1 && term) {
            termWs.send(RESIZE_PREFIX + term.rows + ',' + term.cols + '\n');
        }
    }

    function connectTerm() {
        if (termWs && termWs.readyState === 1) return;
        if (termConnecting) return;
        ensureTerm();
        termConnecting = true;
        setTermState('连接中…', 'term-idle');
        apiGet('ops/terminal-token').then(function (t) {
            if (!t || !t.token) throw new Error('获取令牌失败');
            var url = new URL('terminal-ws?token=' + encodeURIComponent(t.token), location.href);
            url.protocol = (location.protocol === 'https:') ? 'wss:' : 'ws:';
            termWs = new WebSocket(url.toString());
            termWs.binaryType = 'arraybuffer';
            termWs.onopen = function () {
                termConnecting = false;
                setTermState('已连接', 'term-on');
                updateTermBtn();
                syncTermSize();
                term.focus();
            };
            termWs.onmessage = function (ev) {
                if (ev.data instanceof ArrayBuffer) {
                    term.write(new Uint8Array(ev.data));
                } else {
                    term.write(String(ev.data));
                }
            };
            termWs.onclose = function () {
                termConnecting = false;
                termWs = null;
                setTermState('已断开', 'term-off');
                updateTermBtn();
            };
            termWs.onerror = function () { };
        }, function (err) {
            termConnecting = false;
            setTermState('未连接', 'term-off');
            updateTermBtn();
            toast('终端连接失败：' + err.message, 'err');
        });
    }

    function disconnectTerm() {
        if (termWs && termWs.readyState === 1) {
            termWs.close();
        }
    }

    function enterShell() {
        ensureTerm();
        updateTermBtn();
        // 切到页签时自适应尺寸并自动连接
        setTimeout(function () {
            fitTerminal();
            if (!termWs || termWs.readyState !== 1) connectTerm();
        }, 60);
    }

    // ===================== 文件上传 / 下载（等价 rz / sz） =====================

    function termWriteLine(text, color) {
        if (term) {
            term.writeln(color ? ('\u001b[' + color + 'm' + text + '\u001b[0m') : text);
        }
    }

    function uploadFiles(files) {
        if (!files || !files.length) return;
        var list = Array.prototype.slice.call(files);
        termWriteLine('[upload] 开始上传 ' + list.length + ' 个文件…', '33');
        var done = 0, fail = 0;
        list.forEach(function (f) {
            var fd = new FormData();
            fd.append('file', f, f.name);
            $.ajax({
                url: 'ops/upload', type: 'post', data: fd,
                processData: false, contentType: false, dataType: 'json',
                success: function (res) {
                    done++;
                    if (res && res.errorCode === '000000') {
                        termWriteLine('[upload] ' + f.name + ' → ' + (res.body && res.body.path || '?'), '32');
                    } else {
                        fail++;
                        termWriteLine('[upload] ' + f.name + ' 失败：' + ((res && res.errorMsg) || '未知错误'), '31');
                    }
                    if (done + fail >= list.length) finishUpload();
                },
                error: function (xhr) {
                    done++;
                    fail++;
                    termWriteLine('[upload] ' + f.name + ' 失败：' + (xhr.statusText || '网络错误'), '31');
                    if (done + fail >= list.length) finishUpload();
                }
            });
        });
        function finishUpload() {
            if (fail > 0) toast('上传完成：' + (done - fail) + ' 成功 / ' + fail + ' 失败', 'err');
            else toast('上传完成：' + done + ' 个文件', 'ok');
        }
    }

    function downloadRemote(path) {
        if (!path || !path.trim()) { toast('请输入远端文件路径', 'err'); return; }
        var a = document.createElement('a');
        a.href = 'ops/download?path=' + encodeURIComponent(path.trim());
        a.download = '';
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        termWriteLine('[download] ' + path.trim() + ' → 浏览器开始下载', '36');
    }

    // ===================== 应用存活监听 =====================
    // 每 5 秒探活：只要能收到 HTTP 响应（含 401）就算应用在运行；
    // 连不上（网络层失败）即判定挂了 → 显示「开机」按钮。
    // 独立于总览轮询（切到其他页签也能及时发现应用停止）。

    function setAlive(up) {
        if (up === appUp) return;
        appUp = up;
        applyShellState();
        if (!up) {
            if (shellAvailable) {
                toast('检测到应用已停止，请点击顶部「开机」按钮', 'err');
            } else {
                toast('应用已停止，且桌面端未运行：请双击桌面「小泽助手」图标后再开机', 'err');
            }
            termWriteLine && termWriteLine('\u001b[33m[monitor] 应用已停止，终端连接中断\u001b[0m');
        } else {
            toast('应用已恢复运行', 'ok');
            if (currentTab === 'overview') loadOverview();
        }
    }

    function checkAlive() {
        $.ajax({
            url: 'ops/ping', type: 'get', dataType: 'json', timeout: 6000,
            success: function () { setAlive(true); },
            error: function (xhr) {
                // 有 HTTP 状态码（401/403/500 等）都说明应用活着；status=0 才是连不上
                setAlive(!!(xhr && xhr.status && xhr.status > 0));
            }
        });
    }

    // ===================== 事件绑定 & 初始化 =====================

    function bindEvents() {
        // 全局 401：未登录/会话过期 → 跳登录页
        $(document).ajaxError(function (event, xhr) {
            if (xhr && xhr.status === 401) {
                if (!window.__opsRedirecting) {
                    window.__opsRedirecting = true;
                    location.href = 'login.html';
                }
            }
        });

        // 左侧导航
        $('#opsMenu').on('click', '.menu-item', function () {
            switchTab($(this).attr('data-tab'));
        });

        // 顶部电源
        $('#btnPowerStart').on('click', onPowerStart);
        $('#btnPowerStop').on('click', onPowerStop);

        // 弹框
        $('#opsModalOk').on('click', onModalOk);
        $('#opsModalCancel').on('click', function () { closeModal({ ok: false }); });
        $('#opsModalClose').on('click', function () { closeModal({ ok: false }); });
        $('#opsModal').on('click', function (e) {
            if (e.target === this) closeModal({ ok: false });
        });
        $('#opsModalInput').on('keydown', function (e) {
            if (e.key === 'Enter' || e.keyCode === 13) {
                e.preventDefault();
                onModalOk();
            }
        });
        $(document).on('keydown', function (e) {
            if ((e.key === 'Escape' || e.keyCode === 27) && modalState) {
                closeModal({ ok: false });
            }
        });

        // 总览
        $('#btnRefreshOverview').on('click', function () {
            loadOverview();
        });

        // 服务
        $('#btnRefreshService').on('click', function () {
            loadServices();
        });
        $('#svcBody').on('click', '.btn-svc-restart', function () {
            onRestartService($(this).attr('data-name'));
        });

        // 部署
        $('#btnRefreshDeploy').on('click', function () {
            loadDeploy();
        });
        $('#btnDeploy').on('click', onDeployClick);
        $('#btnRollbackPrev').on('click', function () {
            onRollback('');
        });
        $('#deployHistory').on('click', '.btn-rb', function () {
            onRollback($(this).attr('data-file') || '');
        });

        // 日志
        $('#logSource, #logLevel, #logTail').on('change', function () {
            readLogFilters();
            fetchLogs(true).then(scheduleLogs);
        });
        $('#btnLogQuery').on('click', function () {
            readLogFilters();
            fetchLogs(true).then(scheduleLogs);
        });
        $('#logKeyword').on('keydown', function (e) {
            if (e.key === 'Enter' || e.keyCode === 13) {
                e.preventDefault();
                readLogFilters();
                fetchLogs(true).then(scheduleLogs);
            }
        });
        $('#logAuto').on('change', function () {
            if (this.checked) {
                fetchLogs(false).then(scheduleLogs);
            } else {
                clearTimeout(timers.logs);
                timers.logs = null;
            }
        });
        $('#btnLogClear').on('click', onClearLogs);

        // 备份
        $('#btnRefreshBackup').on('click', function () {
            loadBackups();
        });
        $('#btnBackupRun').on('click', onBackupRun);
        $('#backupBody').on('click', '.btn-backup-restore', function () {
            onRestoreBackup($(this).attr('data-file') || '');
        });

        // 终端
        $('#btnTermToggle').on('click', function () {
            if (termWs && termWs.readyState === 1) {
                disconnectTerm();
            } else {
                connectTerm();
            }
        });
        // 上传（按钮 + 拖拽到终端区域）
        $('#btnTermUpload').on('click', function () {
            $('#termFileInput').val('').trigger('click');
        });
        $('#termFileInput').on('change', function () {
            uploadFiles(this.files);
        });
        $('#termBox').on('dragover', function (e) {
            e.preventDefault();
            e.stopPropagation();
        }).on('drop', function (e) {
            e.preventDefault();
            e.stopPropagation();
            if (e.originalEvent && e.originalEvent.dataTransfer) {
                uploadFiles(e.originalEvent.dataTransfer.files);
            }
        });
        // 下载
        $('#btnTermDownload').on('click', function () {
            showPrompt({
                title: '从 WSL 下载文件',
                message: '输入远端文件的绝对路径（等价 sz）',
                placeholder: '/apps/project/wxyd/uploads/xxx',
                okText: '下载'
            }).then(function (path) {
                if (path) downloadRemote(path);
            });
        });

        // 审计
        $('#btnRefreshAudit').on('click', function () {
            loadAudit();
        });
    }

    // ===================== 主题 =====================

    var THEMES = ['dark', 'light', 'eyecare', 'techblue', 'orange', 'pink', 'system'];

    function systemTheme() {
        return (window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches) ? 'dark' : 'light';
    }

    function applyTheme(theme) {
        if (THEMES.indexOf(theme) < 0) theme = 'dark';
        document.documentElement.setAttribute('data-theme', theme === 'system' ? systemTheme() : theme);
        $('#themeSelect').val(theme);
        try { localStorage.setItem('wxyd-theme', theme); } catch (e) { }
    }

    function initTheme() {
        // 「跟随系统」时随系统配色实时切换
        var mq = window.matchMedia ? window.matchMedia('(prefers-color-scheme: dark)') : null;
        var onSysChange = function () {
            if ($('#themeSelect').val() === 'system') applyTheme('system');
        };
        if (mq) {
            if (mq.addEventListener) mq.addEventListener('change', onSysChange);
            else if (mq.addListener) mq.addListener(onSysChange);
        }
        $('#themeSelect').on('change', function () {
            var theme = $(this).val();
            applyTheme(theme);
            // 立即本地生效，再异步保存到当前用户
            apiPost('user/updateTheme', { theme: theme }).catch(function () { });
        });
        // 以服务端保存的主题为准（localStorage 仅用于首屏防闪烁）
        apiGet('user/theme').then(function (t) {
            applyTheme(t || 'dark');
        }, function () {
            var saved = null;
            try { saved = localStorage.getItem('wxyd-theme'); } catch (e) { }
            applyTheme(saved || 'dark');
        });
    }

    // ===================== 初始化 =====================

    function startConsole() {
        initTheme();
        bindEvents();
        switchTab('overview');
        checkAlive();
        setInterval(checkAlive, 5000);
        probeShell().then(function () {
            applyShellState();
            if (currentTab === 'deploy') loadDeploy();
        });
    }

    $(function () {
        // 非管理员拦截：运维台仅管理员可用。先验身份（ops/whoami，唯一不要求 admin 的 ops 端点），
        // role != 0 提示后自动切回工作台，页面其余逻辑不再初始化
        apiGet('ops/whoami').then(function (me) {
            if (!me || Number(me.role) !== 0) {
                toast('运维管理台仅管理员可用，正在返回工作台…', 'warn');
                setTimeout(function () { location.href = 'api.html'; }, 800);
                return;
            }
            startConsole();
        }, function (err) {
            // 未登录/会话过期已由 apiRequest 统一跳登录页，这里不再处理；
            // 其它异常（网络/服务异常）同样回工作台兜底
            if (err && err.message && err.message.indexOf('未登录') >= 0) return;
            toast('身份校验失败，正在返回工作台…', 'warn');
            setTimeout(function () { location.href = 'api.html'; }, 800);
        });
    });

})();
