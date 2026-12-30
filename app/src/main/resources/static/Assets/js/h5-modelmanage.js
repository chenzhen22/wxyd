(function () {

    var initialized = false;
    var state = { models: [], defaultModel: '', admin: false, autoRunning: {}, autoData: null };

    function esc(s) {
        return s == null ? '' : String(s)
            .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
            .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
    }

    function postJSON(url, body) {
        return $.ajax({ url: url, type: 'POST', contentType: 'application/json',
            data: JSON.stringify(body == null ? {} : { body: body }) });
    }

    function fmtNum(n) {
        n = Number(n) || 0;
        return n >= 10000 ? (n / 1000).toFixed(1) + 'k' : String(n);
    }

    function fmtMs(ms) {
        if (!ms) return '-';
        var d = new Date(Number(ms));
        function p(n) { return n < 10 ? '0' + n : n; }
        return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' ' + p(d.getHours()) + ':' + p(d.getMinutes());
    }

    /* ================= 状态徽章（账号池视角） ================= */

    function renderProviderCards(st) {
        var ps = (st && st.providers) || {};
        var html = '';
        Object.keys(ps).forEach(function (k) {
            var s = ps[k] || {};
            if (typeof s.poolSize !== 'undefined' || Array.isArray(s.accounts)) {
                var total = Number(s.poolSize) || 0, healthy = Number(s.healthy) || 0;
                html += '<div style="background:var(--glass-3);border:1px solid var(--glass-5);border-radius:10px;padding:10px;margin-bottom:8px;">' +
                    '<div style="display:flex;justify-content:space-between;font-size:13px;color:var(--text-1);font-weight:600;margin-bottom:4px;">主账号池' +
                    '<span style="font-weight:400;font-size:11px;color:var(--text-5);">' + healthy + '/' + total + ' 可用</span></div>';
                (s.accounts || []).forEach(function (a) {
                    html += '<div style="font-size:12px;color:var(--text-2);line-height:1.8;">' + esc(a.label || a.id) + ' · ' +
                        (typeof a.credits === 'number' ? a.credits + ' 积分' : '积分未知') + '</div>';
                });
                html += '</div>';
            } else {
                html += '<div style="background:var(--glass-3);border:1px solid var(--glass-5);border-radius:10px;padding:10px;">' +
                    '<div style="display:flex;justify-content:space-between;font-size:13px;color:var(--text-1);font-weight:600;margin-bottom:4px;">备用通道' +
                    '<span style="font-weight:400;font-size:11px;color:var(--text-5);">' + (s.signedIn ? '已登录' : '未登录') + '</span></div>' +
                    '<div style="font-size:12px;color:var(--text-2);line-height:1.8;">' + esc(s.user || '-') + '<br>余额：' +
                    (typeof s.credits === 'number' ? s.credits : '-') + ' 积分</div></div>';
            }
        });
        $('#h5MmProviderCards').html(html || '<div class="h5-empty">暂无数据</div>');
    }

    function refreshStatus() {
        var $b = $('#h5MmStatus').text('🟡 …');
        $.getJSON('gateway/status').done(function (res) {
            if (res.errorCode !== '000000' || !res.body) {
                $b.text('🔴 凭据不可用');
                return;
            }
            var st = res.body;
            var rows = st.accounts || [];
            var totalCredits = 0, hasErr = false;
            rows.forEach(function (r) {
                if (typeof r.credits === 'number') totalCredits += r.credits;
                else hasErr = true;
            });
            if (!rows.length) $b.text('🔴 账号池为空');
            else $b.text('🟢 ' + (st.healthy || 0) + '/' + rows.length + ' 可用 · ' + totalCredits + ' 积分');
            $('#h5MmKpiAccounts').text((st.healthy || 0) + '/' + rows.length);
            $('#h5MmKpiAccountsHint').text(rows.length ? '账号池实时状态' : '尚未发现账号');
            $('#h5MmKpiCredits').text(totalCredits > 0 ? totalCredits : (rows.length ? '0' : '-'));
            renderProviderCards(st);
        }).fail(function () {
            $b.text('🔴 凭据不可用');
        });
    }

    /* ================= 管理员区（仅管理员，默认全收起） ================= */

    function loadAdmin() {
        /* cache:false：管理配置必须实时拉取，避免浏览器缓存导致开关状态回旧值 */
        $.ajax({ url: 'gateway/admin/config', type: 'GET', dataType: 'json', cache: false }).done(function (res) {
            if (res.errorCode !== '000000') return; /* 非管理员：隐藏整个区块 */
            state.admin = true;
            $('#h5MmStatus').show();
            $('#h5MmAdmin').show();
            refreshStatus();
            var on = res.body && res.body.modelSwitch;
            $('#h5MmSwitch').prop('checked', !!on);
            $('#h5MmSwitchLabel').text(on ? '开（用户自选模型生效）' : '关（静默映射免费模型）');
            loadAdminKeys();
            loadPool();
            loadUsage();
            loadAutomation();
            loadFreePriority();
            loadFallbackModels();
            loadQoderCheckin();
            $.getJSON('gateway/admin/models').done(function (r2) {
                if (r2.errorCode !== '000000') return;
                var b = r2.body || {};
                $('#h5MmModelsSource').text('目录：' + (b.source === 'live' ? '实时' : '兜底'));
                var $l = $('#h5MmAdminModels').html('');
                (b.list || []).forEach(function (m) {
                    var provs = (m.providers || '').split(',').filter(Boolean).map(function (p) {
                        return p === 'workbuddy' ? '主账号池' : '备用通道';
                    }).join(' + ');
                    $l.append('<div style="display:flex;justify-content:space-between;gap:8px;font-size:12px;color:var(--text-2);padding:4px 0;border-bottom:1px solid var(--glass-5);">' +
                        '<span style="min-width:0;word-break:break-all;">' + esc(m.id) +
                        '<span style="font-size:10px;color:var(--text-5);margin-left:6px;">' + esc(provs) + '</span></span>' +
                        '<span style="flex:0 0 auto;">' + (m.free ? '<span style="color:#4ade80;">免费</span>' : '计费') + '</span></div>');
                });
            });
        }).fail(function () { /* 非管理员 */ });
    }

    function loadAdminKeys() {
        /* cache:false：override 状态必须实时（保存后重拉 + 避免缓存回旧值） */
        $.ajax({ url: 'gateway/admin/keys', type: 'GET', dataType: 'json', cache: false }).done(function (res) {
            if (res.errorCode !== '000000') return;
            var list = (res.body && res.body.list) || [];
            var $l = $('#h5MmAdminKeys').html('');
            $('#h5MmKpiKeys').text(list.length);
            $('#h5MmAdminKeysEmpty').toggle(!list.length);
            list.forEach(function (k) {
                var ov = k.override || 'auto';
                var $card = $('<div/>').css({ background: 'var(--glass-3)', border: '1px solid var(--glass-5)', borderRadius: '10px', padding: '10px', marginBottom: '8px' });
                $card.append('<div style="display:flex;justify-content:space-between;font-size:13px;color:var(--text-1);margin-bottom:4px;">' +
                    '<span>' + esc((k.ownerName || k.username || '?') + ' · ' + (k.name || '(未命名)')) + '</span>' +
                    '<span style="font-size:11px;">' + (k.enabled ? '🟢' : '⏸️') + '</span></div>');
                $card.append('<div style="font-size:12px;color:var(--text-5);margin-bottom:6px;"><code style="color:var(--accent);">' + esc(k.maskedKey) + '</code> · 模型：' + esc(k.model || '跟随系统（自动）') + '</div>');
                $card.append('<select class="h5-mm-admin-ov" data-id="' + k.id + '" style="width:100%;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);">' +
                    '<option value="auto"' + (ov === 'auto' ? ' selected' : '') + '>模型开关：跟随全局</option>' +
                    '<option value="on"' + (ov === 'on' ? ' selected' : '') + '>模型开关：开（覆盖）</option>' +
                    '<option value="off"' + (ov === 'off' ? ' selected' : '') + '>模型开关：关（覆盖）</option></select>');
                $l.append($card);
            });
        });
    }

    /* ================= 免费模型优先级 ================= */

    function renderFreePriority(b) {
        b = b || {};
        var manual = b.manual || [], auto = b.auto || [], eff = b.effective || [], bad = b.invalid || [];
        $('#h5MmFree').val(manual.join('\n'));
        var $c = $('#h5MmFreeCandidates').html('');
        if (!auto.length) $c.html('<span style="font-size:11px;color:var(--text-5);">（当前没有免费模型）</span>');
        auto.forEach(function (m) {
            $('<span class="h5-btn-ghost h5-btn-sm" style="margin:0 6px 6px 0;">' + esc(m) + '</span>')
                .on('click', function () {
                    var cur = ($('#h5MmFree').val() || '').split(/\r?\n/)
                        .map(function (s) { return $.trim(s); }).filter(function (s) { return !!s; });
                    if (cur.indexOf(m) < 0) cur.push(m);
                    $('#h5MmFree').val(cur.join('\n'));
                })
                .appendTo($c);
        });
        var h = '自动：' + (auto.length ? esc(auto.join(' → ')) : '（暂无）');
        h += '<br>生效：' + (eff.length ? esc(eff.join(' → ')) : '（没有免费模型）');
        if (bad.length) h += '<br><span style="color:#f87171;">已失效（忽略）：' + esc(bad.join('、')) + '</span>';
        $('#h5MmFreeHint').html(h);
    }

    function renderFallbackModels(b) {
        b = b || {};
        $('#h5MmFallback').val((b.manual || []).join('\n'));
        var eff = b.effective || [], bad = b.invalid || [];
        var h = '生效顺序：' + (eff.length ? esc(eff.join(' → ')) : '（未配置）');
        if (bad.length) h += '<br><span style="color:#f87171;">已失效（忽略）：' + esc(bad.join('、')) + '</span>';
        $('#h5MmFallbackHint').html(h);
    }

    function loadFallbackModels() {
        $.ajax({ url: 'gateway/admin/fallback-models', type: 'GET', dataType: 'json', cache: false })
            .done(function (res) { if (res.errorCode === '000000') renderFallbackModels(res.body); });
    }

    function loadFreePriority() {
        $.ajax({ url: 'gateway/admin/free-priority', type: 'GET', dataType: 'json', cache: false })
            .done(function (res) {
                if (res.errorCode === '000000') renderFreePriority(res.body);
            });
    }

    /* ================= 账号池 ================= */

    function loadPool() {
        $.getJSON('gateway/status').done(function (res) {
            if (res.errorCode !== '000000') return;
            var rows = (res.body && res.body.accounts) || [];
            var $l = $('#h5MmPool').html('');
            $('#h5MmPoolEmpty').toggle(!rows.length);
            var opts = (state.models || []).map(function (m) { return '<option>' + esc(m) + '</option>'; }).join('');
            if (!opts) opts = '<option>（目录加载中）</option>';
            rows.forEach(function (r) {
                var warn = '';
                if (r.credentialDeadUntilMs) {
                    warn = (r.lastError || '').indexOf('风控') >= 0
                        ? ' <span style="color:#f87171;">⛔ 被限制</span>'
                        : ' <span style="color:#f87171;">⚠ 登录态失效</span>';
                }
                else if (r.cooldownUntilMs) warn = ' <span style="color:#e0a800;">⚠ 冷却</span>';
                var credits = typeof r.credits === 'number' ? r.credits : esc(r.creditsError || '?');
                var enabled = r.enabled !== false;
                if (r.enabled === false) warn += ' <span style="color:#e0a800;">已停用</span>';
                var $card = $('<div/>').css({ background: 'var(--glass-3)', border: '1px solid var(--glass-5)', borderRadius: '10px', padding: '10px', marginBottom: '8px' });
                $card.append('<div style="display:flex;justify-content:space-between;font-size:13px;color:var(--text-1);margin-bottom:4px;">' +
                    '<span>' + esc(r.label || r.id) + warn + '</span>' +
                    '<span style="font-size:11px;color:var(--text-5);">' + esc(r.source === 'live' || r.source === 'desktop' ? '桌面登录' : '快照') + '</span></div>');
                $card.append('<div style="font-size:12px;color:var(--text-5);margin-bottom:2px;">剩余积分：<b style="color:var(--accent);">' + credits + '</b> · 令牌到期：' + fmtMs(r.expiresAtMs) + '</div>');
                $card.append('<div style="display:flex;gap:8px;align-items:center;margin-bottom:8px;">' +
                    '<label style="font-size:12px;color:var(--text-5);display:flex;align-items:center;gap:6px;cursor:pointer;">' +
                    (r.removable
                        ? '<input type="checkbox" class="h5-pool-enabled" data-id="' + esc(r.id) + '"' + (enabled ? ' checked' : '') + '>启用（模型调用使用该账号）</label>'
                        : '<span style="font-size:12px;color:var(--text-5);">通道展示行（不支持启停）</span></label>') +
                    '<span style="flex:1;"></span>' +
                    (r.removable ? '<button class="h5-btn-ghost h5-btn-sm h5-pool-del" data-id="' + esc(r.id) + '" data-label="' + esc(r.label || r.id) + '">删除</button>' : '') + '</div>');
                $card.append('<select style="width:100%;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);">' + opts + '</select>');
                $l.append($card);
            });
        });
    }

    /* ================= 令牌消耗统计 ================= */

    function loadUsage() {
        var date = $('#h5MmUsageDate').val() || '';
        $.getJSON('gateway/admin/usage/summary').done(function (res) {
            if (res.errorCode !== '000000') return;
            var b = res.body || {};
            var t = b.totals || {}, td = b.today || {};
            var chip = function (l, v) { return '<span style="padding:4px 10px;border-radius:8px;background:var(--glass-3);border:1px solid var(--glass-5);font-size:11px;color:var(--text-5);">' + l + ' <b style="color:var(--accent);">' + esc(v) + '</b></span>'; };
            $('#h5MmUsageChips').html(chip('总请求', t.count || 0) + chip('输入', fmtNum(t.inputTokens)) + chip('输出', fmtNum(t.outputTokens)) + chip('今日', td.count || 0));
            $('#h5MmKpiToday').text(td.count || 0);
            $('#h5MmKpiTodayHint').text('输入 ' + fmtNum(td.inputTokens) + ' · 输出 ' + fmtNum(td.outputTokens));
        });
        $.getJSON('gateway/admin/usage/logs', { pageNum: 1, pageSize: 20, date: date }).done(function (res) {
            if (res.errorCode !== '000000') return;
            var logs = (res.body && res.body.list) || [];
            var $l = $('#h5MmUsageLogs').html('');
            $('#h5MmUsageEmpty').toggle(!logs.length);
            logs.forEach(function (x) {
                var $row = $('<div/>').css({ padding: '6px 0', borderBottom: '1px solid var(--glass-5)', fontSize: '12px' });
                $row.append('<div style="display:flex;justify-content:space-between;align-items:center;">' +
                    '<div><span style="color:var(--text-5);font-size:11px;">#' + esc(x.id) + '</span>' +
                    ' <span style="color:var(--text-1);">' + esc(x.ownerName || x.userId) + '</span>' +
                    ' <span style="color:var(--accent);">' + esc(x.requestedModel || '(默认)') + '</span>' +
                    (x.requestedModel && x.requestedModel !== x.usedModel ? ' <span style="color:var(--text-5);">→ ' + esc(x.usedModel || '?') + '</span>' : '') +
                    '<div style="color:var(--text-5);font-size:11px;">' + esc(x.createTime) + ' · ' + esc(x.account || '-') + ' · ' + Math.round(x.durationMs / 100) / 10 + 's' +
                    (x.status !== 'ok' ? ' · <span style="color:#f87171;">' + esc(x.errorKind || '失败') + '</span>' : '') + '</div></div>' +
                    '<span class="h5-btn-ghost h5-btn-sm h5-mm-detail" data-id="' + x.id + '">详情</span></div>');
                $l.append($row);
            });
        });
    }

    function openUsageDetail(id) {
        loading(true);
        $.getJSON('gateway/admin/usage/detail', { id: id }).done(function (res) {
            loading(false);
            if (res.errorCode !== '000000' || !res.body) {
                toast(res.errorMsg || '详情获取失败');
                return;
            }
            var b = res.body;
            var fmt = function (s) {
                if (!s) return '(无)';
                try { return JSON.stringify(JSON.parse(s), null, 2); } catch (e) { return s; }
            };
            openDialog('<h3>调用详情 <span style="font-weight:400;font-size:12px;color:var(--text-5);">' + esc((b.ownerName || '') + ' · ' + (b.createTime || '')) + '</span></h3>' +
                '<div style="max-height:60vh;overflow:auto;">' +
                '<div style="font-size:12px;font-weight:600;color:var(--text-2);margin:4px 0;">请求数据</div>' +
                '<pre style="margin:0 0 10px;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);font-size:11px;white-space:pre-wrap;word-break:break-all;max-height:220px;overflow:auto;">' + esc(fmt(b.requestData)) + '</pre>' +
                '<div style="font-size:12px;font-weight:600;color:var(--text-2);margin-bottom:4px;">应答数据</div>' +
                '<pre style="margin:0;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);font-size:11px;white-space:pre-wrap;word-break:break-all;max-height:220px;overflow:auto;">' + esc(fmt(b.responseData)) + '</pre></div>' +
                '<div class="h5-dialog-actions"><button class="h5-btn-primary" onclick="closeDialog()">关闭</button></div>');
        }).fail(function () {
            loading(false);
            toast('详情获取失败');
        });
    }

    /* ================= 浏览器扫码登录 ================= */

    var loginTimer = null;

    function stopLoginPolling() {
        if (loginTimer) { clearInterval(loginTimer); loginTimer = null; }
    }

    function setLoginStatus(html, show) {
        var $s = $('#h5MmLoginStatus');
        if (show === false) { $s.hide().html(''); return; }
        $s.html(html).show();
    }

    function startBrowserLogin() {
        var product = $('#h5MmLoginProduct').attr('data-product') || 'buddy';
        stopLoginPolling();
        toast('正在生成登录链接…');
        postJSON('gateway/admin/browser-login/start', { product: product }).done(function (res) {
            if (res.errorCode !== '000000' || !res.body) {
                toast(res.errorMsg || '发起登录失败');
                return;
            }
            var sessionId = res.body.sessionId;
            var authUrl = res.body.authUrl;
            setLoginStatus('<a href="' + esc(authUrl) + '" target="_blank" rel="noopener" style="color:var(--accent);word-break:break-all;">点此打开登录页扫码</a>，完成后本页自动检测。', true);
            var deadline = Date.now() + 5 * 60 * 1000;
            loginTimer = setInterval(function () {
                if (Date.now() > deadline) {
                    stopLoginPolling();
                    setLoginStatus('登录超时，请重新发起。', true);
                    $('#h5MmBrowserLoginBtn').text('🌐 扫码/网页登录');
                    return;
                }
                postJSON('gateway/admin/browser-login/poll', { sessionId: sessionId }).done(function (r) {
                    if (r.errorCode !== '000000' || !r.body) return;
                    var b = r.body;
                    if (b.status === 'authorized') {
                        stopLoginPolling();
                        setLoginStatus('🟢 ' + esc(b.message || '登录成功，账号已入池'), true);
                        $('#h5MmBrowserLoginBtn').text('🌐 扫码/网页登录');
                        loadPool();
                    } else if (b.status === 'failed') {
                        stopLoginPolling();
                        setLoginStatus('🔴 ' + esc(b.message || '登录失败'), true);
                        $('#h5MmBrowserLoginBtn').text('🌐 扫码/网页登录');
                    }
                }).fail(function () { /* 网络抖动：下个周期重试 */ });
            }, 2000);
        }).fail(function (xhr) {
            var r = xhr.responseJSON || {};
            toast(r.errorMsg || '发起登录失败');
        });
    }

    function cancelBrowserLogin() {
        stopLoginPolling();
        setLoginStatus('', false);
        $('#h5MmBrowserLoginBtn').text('🌐 扫码/网页登录');
    }

    /* ================= Qoder 每日签到 ================= */

    function renderQoderCheckin(b) {
        b = b || {};
        var lines = [];
        if (!b.signedIn) {
            lines.push('未检测到 Qoder 登录态');
        } else {
            var st = b.active
                ? (b.todayCheckedIn ? '<span style="color:#4ade80;">🟢 今日已领取</span>' : '<span style="color:#e0a800;">🟡 今日待领取</span>')
                : '<span style="color:var(--text-5);">⚪ 暂无签到活动</span>';
            lines.push('签到：' + st);
            if (b.amount) lines.push('奖励：<b style="color:var(--accent);">' + esc(b.amount) + '</b> ' + esc(b.unit || 'credits')
                + (b.validDays ? '（' + b.validDays + ' 天有效）' : ''));
            if (b.endsAtMs) lines.push('截止：' + fmtMs(b.endsAtMs));
            if (typeof b.credits === 'number') lines.push('余额：<b style="color:var(--accent);">' + esc(b.credits) + '</b> credits');
        }
        lines.push('<label style="display:flex;align-items:center;gap:8px;margin-top:4px;">自动领取：'
            + '<input type="checkbox" id="h5MmQoderAuto"' + (b.enabled ? ' checked' : '') + '></label>');
        $('#h5MmQoderCard').html(lines.join('<br>'));
        $('#h5MmQoderHint').text(b.autoHours || '');
        $('#h5MmQoderAuto').off('change').on('change', function () {
            var on = $(this).prop('checked');
            postJSON('gateway/admin/qoder/checkin/enabled', { enabled: on }).done(function (res) {
                if (res.errorCode !== '000000') { toast(res.errorMsg || '保存失败'); return; }
                renderQoderCheckin(res.body);
                toast(on ? '已开启自动领取' : '已关闭自动领取');
            }).fail(function () { toast('保存失败'); });
        });
    }

    function loadQoderCheckin() {
        $.ajax({ url: 'gateway/admin/qoder/checkin', type: 'GET', dataType: 'json', cache: false })
            .done(function (res) {
                if (res.errorCode === '000000') renderQoderCheckin(res.body);
            });
    }

    /* ================= 积分自动化 ================= */

    var AUTO_KIND_LABEL = { checkin: '签到', report: '活跃上报', events: '事件链补分', tasks: '任务领奖', streak: '连登兑换+抽奖', travel: '猫猫旅行', compensation: '故障补偿' };

    function renderAuto(b) {
        b = b || state.autoData || {};
        $('#h5MmAutoEnabled').prop('checked', !!b.enabled);
        $('#h5MmAutoEnabledLabel').text(b.enabled ? '已开启' : '已关闭');
        var $l = $('#h5MmAutoList').html('');
        (b.jobs || []).forEach(function (j) {
            var running = !!state.autoRunning[j.kind];
            var $card = $('<div/>').css({ background: 'var(--glass-3)', border: '1px solid var(--glass-5)', borderRadius: '10px', padding: '10px', marginBottom: '8px' });
            var hs = (j.hours || []).join(',') + ' 点';
            var run = running ? '<span class="gw-spin"></span>执行中…' : (j.lastRunAtMs ? fmtMs(j.lastRunAtMs) : '尚未运行');
            $card.append('<div style="display:flex;justify-content:space-between;font-size:13px;color:var(--text-1);margin-bottom:4px;">' +
                '<span>' + esc(AUTO_KIND_LABEL[j.kind] || j.kind) + ' <span style="font-size:11px;color:var(--text-5);">' + esc(hs) + '</span></span>' +
                (running ? '<span style="font-size:11px;color:var(--text-5);">执行中</span>' : '<span class="h5-btn-ghost h5-btn-sm h5-mm-auto-run" data-kind="' + esc(j.kind) + '">立即执行</span>') + '</div>');
            $card.append('<div style="font-size:11px;color:var(--text-5);margin-bottom:2px;">' + run + ' · ' + esc(j.message || '') + '</div>');
            var det = (j.detail || []);
            if (det.length) $card.append('<div style="font-size:11px;color:var(--text-2);">' + det.map(esc).join('<br>') + '</div>');
            $l.append($card);
        });
    }

    function loadAutomation() {
        $.getJSON('gateway/admin/automation').done(function (res) {
            if (res.errorCode !== '000000') return;
            state.autoData = res.body || {};
            renderAuto(state.autoData);
        });
    }

    /* ================= 渲染 ================= */

    function refreshPage() {
        if (!$('#h5MmUsageDate').val()) {
            var d = new Date();
            function p2(n) { return n < 10 ? '0' + n : n; }
            $('#h5MmUsageDate').val(d.getFullYear() + '-' + p2(d.getMonth() + 1) + '-' + p2(d.getDate()));
        }
        $.getJSON('gateway/models').done(function (res) {
            if (res.errorCode === '000000') state.models = (res.body && res.body.models) || [];
        }).always(function () { loadAdmin(); });
    }

    function renderModelManage($page) {
        /* 页面只渲染一次：保留已绑定的委托事件，重进只刷新数据 */
        if ($page.data('h5mm')) {
            refreshPage();
            return;
        }
        $page.data('h5mm', true);
        $page.html(
            '<style>' +
            '.h5-mm-kpis{display:grid;grid-template-columns:repeat(2,1fr);gap:8px;margin-bottom:12px;}' +
            '.h5-mm-kpi{background:var(--glass-2);border:1px solid var(--glass-5);border-radius:12px;padding:10px;}' +
            '.h5-mm-kpi span{display:block;font-size:11px;color:var(--text-5);margin-bottom:4px;}' +
            '.h5-mm-kpi b{font-size:20px;color:var(--text-1);}' +
            '.h5-mm-kpi i{display:block;font-style:normal;font-size:10px;color:var(--text-10);margin-top:4px;}' +
            '.h5-mm-tabs{display:flex;gap:6px;overflow-x:auto;padding-bottom:8px;margin-bottom:10px;border-bottom:1px solid var(--glass-5);}' +
            '.h5-mm-tab{flex:0 0 auto;padding:6px 12px;border-radius:20px;font-size:12px;color:var(--text-5);background:var(--glass-2);border:1px solid var(--glass-5);}' +
            '.h5-mm-tab.active{color:var(--accent);border-color:var(--accent);background:var(--accent-ring);}' +
            '.h5-mm-panel{display:none;}.h5-mm-panel.active{display:block;}' +
            '.h5-mm-card{background:var(--glass-2);border:1px solid var(--glass-5);border-radius:12px;padding:12px;margin-bottom:10px;}' +
            '.h5-mm-card-tit{font-size:13px;font-weight:600;color:var(--text-1);margin-bottom:8px;}' +
            '</style>' +
            '<div class="h5-section-title">模型管理 <span id="h5MmStatus" style="font-size:12px;color:var(--text-5);cursor:pointer;">🟡 …</span></div>' +
            '<div id="h5MmAdmin" style="display:none;">' +
            '<div class="h5-mm-kpis">' +
            '<div class="h5-mm-kpi"><span>可用账号</span><b id="h5MmKpiAccounts">-</b><i id="h5MmKpiAccountsHint">账号池</i></div>' +
            '<div class="h5-mm-kpi"><span>Key 总数</span><b id="h5MmKpiKeys">-</b><i>全部用户</i></div>' +
            '<div class="h5-mm-kpi"><span>今日请求</span><b id="h5MmKpiToday">-</b><i id="h5MmKpiTodayHint">—</i></div>' +
            '<div class="h5-mm-kpi"><span>可用积分</span><b id="h5MmKpiCredits">-</b><i>各通道余额合计</i></div></div>' +

            '<div class="h5-mm-tabs" id="h5MmTabs">' +
            '<span class="h5-mm-tab active" data-tab="overview">概览</span>' +
            '<span class="h5-mm-tab" data-tab="models">模型与路由</span>' +
            '<span class="h5-mm-tab" data-tab="keys">全部 Key</span>' +
            '<span class="h5-mm-tab" data-tab="pool">账号池</span>' +
            '<span class="h5-mm-tab" data-tab="usage">用量</span>' +
            '<span class="h5-mm-tab" data-tab="auto">自动化</span></div>' +

            '<div class="h5-mm-panel active" data-panel="overview">' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">路由开关</div>' +
            '<label style="display:flex;align-items:center;gap:8px;font-size:13px;color:var(--text-2);cursor:pointer;">' +
            '<input type="checkbox" id="h5MmSwitch"> <span id="h5MmSwitchLabel"></span></label>' +
            '<div style="font-size:11px;color:var(--text-5);margin-top:6px;">关 = 所有请求静默映射到免费模型（对用户不可见）</div></div>' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">上游账号</div><div id="h5MmProviderCards">加载中…</div></div>' +
            '</div>' +

            '<div class="h5-mm-panel" data-panel="models">' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">模型目录 <span id="h5MmModelsSource" style="font-weight:400;font-size:11px;color:var(--text-5);"></span></div>' +
            '<div id="h5MmAdminModels"></div></div>' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">免费模型优先级</div>' +
            '<div style="font-size:11px;color:var(--text-5);line-height:1.7;margin-bottom:6px;">模型开关关闭时的静默映射顺序，每行一个模型 id，越靠前越优先；留空或失效时按目录自动顺序。</div>' +
            '<textarea id="h5MmFree" spellcheck="false" style="width:100%;box-sizing:border-box;min-height:96px;padding:10px;border-radius:10px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);font-family:Consolas,Menlo,monospace;font-size:12px;line-height:1.7;"></textarea>' +
            '<div style="font-size:11px;color:var(--text-5);margin-top:6px;">可选免费模型（点击加入）</div>' +
            '<div id="h5MmFreeCandidates" style="display:flex;flex-wrap:wrap;margin:6px 0 4px;"></div>' +
            '<div id="h5MmFreeHint" style="font-size:11px;color:var(--text-5);line-height:1.8;margin:6px 0;"></div>' +
            '<div style="display:flex;gap:8px;"><span class="h5-btn-primary h5-btn-sm" id="h5MmFreeSave">保存优先级</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmFreeReset">恢复自动</span></div></div>' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">兜底模型</div>' +
            '<div style="font-size:11px;color:var(--text-5);line-height:1.7;margin-bottom:6px;">免费模型都用不了时的最后手段（付费），每行一个模型 id，按顺序尝试。</div>' +
            '<textarea id="h5MmFallback" spellcheck="false" style="width:100%;box-sizing:border-box;min-height:80px;padding:10px;border-radius:10px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);font-family:Consolas,Menlo,monospace;font-size:12px;line-height:1.7;"></textarea>' +
            '<div id="h5MmFallbackHint" style="font-size:11px;color:var(--text-5);line-height:1.8;margin:6px 0;"></div>' +
            '<div style="display:flex;gap:8px;"><span class="h5-btn-primary h5-btn-sm" id="h5MmFallbackSave">保存兜底</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmFallbackClear">清空</span></div></div>' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">账号最优先</div>' +
            '<div style="font-size:11px;color:var(--text-5);line-height:1.7;margin-bottom:6px;">路由时优先使用指定通道的账号（可用通道才有资格置顶）：trae-cn = TRAE 企业版 · qoder-cn = Qoder · workbuddy = 主账号池。留空 = 自动排序。</div>' +
            '<textarea id="h5MmPriorityProviders" spellcheck="false" style="width:100%;box-sizing:border-box;min-height:64px;padding:10px;border-radius:10px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);font-family:Consolas,Menlo,monospace;font-size:12px;line-height:1.7;"></textarea>' +
            '<div id="h5MmPriorityProvidersHint" style="font-size:11px;color:var(--text-5);line-height:1.8;margin:6px 0;"></div>' +
            '<div style="display:flex;gap:8px;"><span class="h5-btn-primary h5-btn-sm" id="h5MmPriorityProvidersSave">保存优先</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmPriorityProvidersClear">清空</span></div></div></div>' +

            '<div class="h5-mm-panel" data-panel="keys">' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">全部用户 Key</div>' +
            '<div id="h5MmAdminKeys"></div>' +
            '<div class="h5-empty" id="h5MmAdminKeysEmpty" style="display:none;">还没有用户创建 Key</div></div></div>' +

            '<div class="h5-mm-panel" data-panel="pool">' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">账号池</div>' +
            '<div id="h5MmPool"></div>' +
            '<div class="h5-empty" id="h5MmPoolEmpty" style="display:none;">池内没有账号（桌面 App 未登录？）</div>' +
            '<div style="display:flex;gap:8px;align-items:center;margin-top:8px;flex-wrap:wrap;">' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmLoginProduct" style="cursor:pointer;" data-product="buddy">国内通道 ▾</span>' +
            '<span class="h5-btn-primary h5-btn-sm" id="h5MmBrowserLoginBtn" style="display:none;">🌐 扫码/网页登录</span></div>' +
            '<div id="h5MmLoginStatus" style="font-size:12px;color:var(--text-2);line-height:1.8;margin-top:6px;display:none;"></div></div></div>' +

            '<div class="h5-mm-panel" data-panel="usage">' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">用量概览</div>' +
            '<div id="h5MmUsageChips" style="display:flex;gap:8px;flex-wrap:wrap;margin-bottom:8px;"></div>' +
            '<input type="date" id="h5MmUsageDate" style="width:100%;box-sizing:border-box;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);margin-bottom:8px;color-scheme:dark;">' +
            '<div id="h5MmUsageLogs"></div>' +
            '<div class="h5-empty" id="h5MmUsageEmpty" style="display:none;">当日暂无调用记录</div></div></div>' +

            '<div class="h5-mm-panel" data-panel="auto">' +
            '<div class="h5-mm-card"><div class="h5-mm-card-tit">积分自动化</div>' +
            '<div style="display:flex;gap:8px;margin-bottom:8px;">' +
            '<span class="h5-btn-ghost h5-btn-sm h5-auto-tab" data-tab="wb" style="border-color:var(--accent);color:var(--accent);">主账号池</span>' +
            '<span class="h5-btn-ghost h5-btn-sm h5-auto-tab" data-tab="qoder">备用通道</span>' +
            '<span class="h5-btn-ghost h5-btn-sm h5-auto-tab" data-tab="trae">TRAE 企业版</span></div>' +
            '<div id="h5MmAutoWb">' +
            '<div style="display:flex;align-items:center;gap:10px;margin-bottom:8px;flex-wrap:wrap;">' +
            '<label style="display:flex;align-items:center;gap:8px;font-size:13px;color:var(--text-2);cursor:pointer;">' +
            '<input type="checkbox" id="h5MmAutoEnabled"> <span id="h5MmAutoEnabledLabel" style="color:var(--text-5);"></span></label>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmAutoRunAll">▶ 一键执行全部</span></div>' +
            '<div id="h5MmAutoList"></div>' +
            '<div style="font-size:11px;color:var(--text-5);">每日每任务最多自动跑一次（按配置小时整点触发）；「立即执行」不占用当日档位。</div></div>' +
            '<div id="h5MmAutoQoder" style="display:none;">' +
            '<div id="h5MmQoderCard" style="background:var(--glass-3);border:1px solid var(--glass-5);border-radius:10px;padding:10px;font-size:12px;line-height:1.9;color:var(--text-2);">加载中…</div>' +
            '<div style="display:flex;gap:8px;margin-top:8px;">' +
            '<span class="h5-btn-primary h5-btn-sm" id="h5MmQoderClaim">🎁 立即领取</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmQoderRefresh">刷新</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmQoderLoginBtn">🌐 扫码/网页登录</span></div>' +
            '<div id="h5MmQoderLoginStatus" style="font-size:12px;color:var(--text-2);line-height:1.8;margin-top:6px;display:none;"></div>' +
            '<div id="h5MmQoderHint" style="font-size:11px;color:var(--text-5);margin-top:6px;"></div></div>' +
            '<div id="h5MmAutoTrae" style="display:none;">' +
            '<div id="h5MmTraeCard" style="background:var(--glass-3);border:1px solid var(--glass-5);border-radius:10px;padding:10px;font-size:12px;line-height:1.9;color:var(--text-2);">加载中…</div>' +
            '<div style="display:flex;gap:8px;margin-top:8px;">' +
            '<span class="h5-btn-primary h5-btn-sm" id="h5MmTraeSaveCred">🔑 粘贴凭据</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmTraeRefresh">刷新</span></div>' +
            '<div style="font-size:11px;color:var(--text-5);margin-top:6px;">TRAE 企业版通道：粘贴回调整段 URL / 裸 JWT / refresh_token（自动识别），服务端自动续期。</div>' +
            '<div id="h5MmTraePersonalBlock">' +
            '<div style="font-size:12px;font-weight:600;color:var(--text-2);margin:10px 0 4px;">个人版</div>' +
            '<div id="h5MmTraePersonalCard" style="background:var(--glass-3);border:1px solid var(--glass-5);border-radius:10px;padding:10px;font-size:12px;line-height:1.9;color:var(--text-2);">加载中…</div>' +
            '<div style="display:flex;gap:8px;margin-top:8px;flex-wrap:wrap;">' +
            '<span class="h5-btn-primary h5-btn-sm" id="h5MmTraePersonalCheckin">🎁 立即签到</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmTraePersonalExtractBtn">📄 IDE 提取（推荐）</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmTraePersonalScan">🌐 扫码登录</span>' +
            '<span class="h5-btn-ghost h5-btn-sm" id="h5MmTraePersonalPasteBtn">🔑 降级粘贴</span></div>' +
            '<div id="h5MmTraePersonalExtractBox" style="display:none;margin-top:8px;">' +
            '<div style="font-size:11px;color:var(--text-5);margin-bottom:6px;">扫码授权已被 TRAE 限制为仅 127.0.0.1 回调。在装有 TRAE IDE 且已登录个人账号的电脑上打开 %APPDATA%\\Trae CN\\User\\globalStorage\\storage.json，把全文粘贴到下面，服务端解密提取（原文即焚、不入日志）。</div>' +
            '<textarea id="h5MmTraePersonalExtractInput" rows="4" placeholder="粘贴 storage.json 全文……" style="width:100%;box-sizing:border-box;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);font-size:12px;color-scheme:dark;margin-bottom:6px;"></textarea>' +
            '<label style="font-size:11px;color:var(--text-2);margin-right:8px;"><input type="checkbox" id="h5MmTraePersonalDirectJwt"> JWT 直用（跳过轮换）</label>' +
            '<span class="h5-btn-primary h5-btn-sm" id="h5MmTraePersonalExtractSave">提取并登录</span></div>' +
            '<div id="h5MmTraePersonalPasteBox" style="display:none;margin-top:8px;">' +
            '<textarea id="h5MmTraePersonalCredInput" rows="3" placeholder="粘贴个人版凭据：回调整段 URL / 裸 JWT / refresh_token" style="width:100%;box-sizing:border-box;padding:8px;border-radius:8px;background:var(--glass-3);color:var(--text-1);border:1px solid var(--glass-5);font-size:12px;color-scheme:dark;margin-bottom:6px;"></textarea>' +
            '<span class="h5-btn-primary h5-btn-sm" id="h5MmTraePersonalCredSave">提交个人版凭据</span></div></div>' +
            '</div></div>' +
            '</div>');

        if (!initialized) {
            initialized = true;
            $('#h5MmTabs').on('click', '.h5-mm-tab', function () {
                var tab = $(this).attr('data-tab');
                $('.h5-mm-tab').removeClass('active');
                $(this).addClass('active');
                $('.h5-mm-panel').removeClass('active');
                $('.h5-mm-panel[data-panel="' + tab + '"]').addClass('active');
                if (tab === 'usage') loadUsage();
            });
            $('#h5MmAdminKeys').on('change', '.h5-mm-admin-ov', function () {
                var $sel = $(this);
                postJSON('gateway/admin/keys/switch', { id: Number($sel.data('id')), override: $sel.val() }).done(function (res) {
                    if (res.errorCode !== '000000') {
                        toast(res.errorMsg || '设置失败');
                        loadAdminKeys();
                        return;
                    }
                    toast('已设置');
                });
            });
            $('#h5MmUsageLogs').on('click', '.h5-mm-detail', function () {
                openUsageDetail(Number($(this).data('id')));
            });
            /* 账号池单账号开关：关 = 模型调用不再使用该账号 */
            $('#h5MmPool').on('change', '.h5-pool-enabled', function () {
                var $cb = $(this);
                postJSON('gateway/admin/pool/enabled', { id: $cb.data('id'), enabled: $cb.prop('checked') })
                    .done(function (res) {
                        if (res.errorCode !== '000000') {
                            toast(res.errorMsg || '操作失败');
                            $cb.prop('checked', !$cb.prop('checked'));
                            return;
                        }
                        toast($cb.prop('checked') ? '已启用该账号' : '已停用：模型调用不再使用该账号');
                        loadPool();
                    }).fail(function () {
                        toast('操作失败');
                        $cb.prop('checked', !$cb.prop('checked'));
                    });
            });
            /* 账号池手动删除：移除后写排除表，重扫不再自动回池（同账号重新扫码登录可恢复） */
            $('#h5MmPool').on('click', '.h5-pool-del', function () {
                var id = $(this).data('id');
                var label = $(this).data('label') || id;
                if (!window.confirm('确定从账号池删除「' + label + '」？删除后重扫不会再自动加入，同账号重新扫码登录可恢复。')) return;
                postJSON('gateway/admin/pool/remove', { id: id }).done(function (res) {
                    if (res.errorCode !== '000000') {
                        toast(res.errorMsg || '删除失败');
                        return;
                    }
                    toast('已从账号池删除');
                    loadPool();
                }).fail(function () { toast('删除失败'); });
            });
            $('#h5MmUsageDate').on('change', function () { loadUsage(); });
            $('#h5MmAdmin').on('click', '.h5-auto-tab', function () {
                var tab = $(this).attr('data-tab');
                $('.h5-auto-tab').css({ 'border-color': '', color: '' });
                $(this).css({ 'border-color': 'var(--accent)', color: 'var(--accent)' });
                $('#h5MmAutoWb').toggle(tab === 'wb');
                $('#h5MmAutoQoder').toggle(tab === 'qoder');
                $('#h5MmAutoTrae').toggle(tab === 'trae');
                if (tab === 'qoder') loadQoderCheckin();
                if (tab === 'trae') loadTraeStatus();
            });
            $('#h5MmQoderRefresh').off('click').on('click', loadQoderCheckin);

            /* ================= TRAE 企业版（手动粘贴凭据） ================= */

            function renderTraeStatus(s) {
                s = s || {};
                var lines = [];
                if (!s.enabled) lines.push('⚠ TRAE 通道已禁用');
                if (!s.signedIn) {
                    lines.push('<span style="color:var(--text-5);">⚪ 未配置凭据</span>：点「粘贴凭据」输入 refresh_token');
                } else {
                    lines.push('账号：<b>' + esc(s.user || s.uid || '') + '</b>' + (s.enterpriseId ? '（企业 ' + esc(s.enterpriseId) + '）' : ''));
                    if (s.expiresAtMs) {
                        var left = s.expiresAtMs - Date.now();
                        lines.push('令牌：' + (left > 0 ? '<span style="color:#4ade80;">至 ' + fmtMs(s.expiresAtMs) + '</span>' : '<span style="color:#f87171;">⚠ 已过期</span>'));
                    }
                    if (typeof s.credits === 'number' && s.credits >= 0) {
                        lines.push('企业额度：<b style="color:var(--accent);">' + esc(s.credits) + '</b> credits');
                    }
                    if (s.refreshTokenDead) {
                        lines.push('<span style="color:#f87171;">⛔ refresh_token 已失效，请重新粘贴</span>');
                    }
                }
                lines.push('模型：' + (s.models || 0) + ' 个（' + esc(s.catalogSource || 'fallback') + '）');
                $('#h5MmTraeCard').html(lines.join('<br>'));
            }

            function loadTraeStatus() {
                $.ajax({ url: 'gateway/admin/trae/status', type: 'GET', dataType: 'json', cache: false })
                    .done(function (res) {
                        if (res.errorCode !== '000000') return;
                        var b = res.body || {};
                        renderTraeStatus(b);
                        fmtPersonalCard(b.personal);
                    });
            }

            $('#h5MmTraeRefresh').off('click').on('click', loadTraeStatus);

            /* ================= TRAE 个人版（扫码登录 + 粘贴降级） ================= */

            function fmtPersonalCheckin(ck) {
                if (!ck) return '';
                if (ck.message) return '签到：<span style="color:var(--text-5);">' + esc(ck.message) + '</span>';
                if (!ck.enabled) return '签到：<span style="color:var(--text-5);">未启用</span>';
                return ck.checkedIn
                    ? '<span style="color:#4ade80;">✔ 已签到' + (typeof ck.dailyCredit === 'number' ? '（+' + ck.dailyCredit + '）' : '') + '</span>'
                    : '<span style="color:#e0a800;">今日未签到</span>' + (typeof ck.dailyCredit === 'number' ? '（每日 ' + ck.dailyCredit + ' credits）' : '');
            }

            function fmtPersonalCard(p) {
                var $block = $('#h5MmTraePersonalBlock');
                if (!p) { $block.hide(); return; }
                $block.show();
                var lines = [];
                if (!p.enabled) {
                    lines.push('<span style="color:var(--text-5);">个人版通道已禁用</span>');
                } else if (!p.signedIn) {
                    lines.push('<span style="color:var(--text-5);">⚪ 未登录</span>：点「扫码登录」完成 TRAE 个人版授权，或走降级粘贴');
                } else {
                    lines.push('账号：<b>' + esc(p.user || p.uid || '') + '</b>' + (p.uid && p.user !== p.uid ? '（uid ' + esc(p.uid) + '）' : ''));
                    if (p.expiresAtMs) {
                        var left = p.expiresAtMs - Date.now();
                        lines.push('令牌：' + (left > 0 ? '<span style="color:#4ade80;">至 ' + fmtMs(p.expiresAtMs) + '</span>' : '<span style="color:#f87171;">⚠ 已过期</span>'));
                    } else {
                        lines.push('令牌：<span style="color:var(--text-5);">有效期未知</span>');
                    }
                    lines.push('可用：' + (p.usable ? '<span style="color:#4ade80;">✔</span>' : '<span style="color:#f87171;">✘</span>'));
                    if (typeof p.credits === 'number' && p.credits >= 0) {
                        lines.push('额度：<b>' + p.credits + '</b> credits');
                    }
                    if (p.refreshTokenDead) {
                        lines.push('<span style="color:#f87171;">⛔ refresh_token 已失效，请重新扫码或粘贴</span>'
                            + (p.refreshError ? '<br><span style="font-size:11px;color:var(--text-5);">' + esc(p.refreshError) + '</span>' : ''));
                    }
                    var ck = fmtPersonalCheckin(p.checkin);
                    if (ck) lines.push(ck);
                }
                $('#h5MmTraePersonalCard').html(lines.join('<br>'));
            }

            $('#h5MmTraePersonalScan').off('click').on('click', function () {
                var $btn = $(this);
                $btn.text('发起中…');
                postJSON('gateway/admin/trae/personal/login', {}).done(function (res) {
                    $btn.text('🌐 扫码登录');
                    if (res.errorCode !== '000000' || !res.body || !res.body.loginUrl) {
                        toast(res.errorMsg || '扫码登录发起失败（回调地址未配置？）');
                        $('#h5MmTraePersonalPasteBox').show();
                        return;
                    }
                    window.open(res.body.loginUrl, '_blank');
                }).fail(function () {
                    $btn.text('🌐 扫码登录');
                    toast('扫码登录发起失败');
                });
            });

            $('#h5MmTraePersonalPasteBtn').off('click').on('click', function () {
                $('#h5MmTraePersonalPasteBox').toggle();
            });

            /* 个人版手动签到（幂等） */
            $('#h5MmTraePersonalCheckin').off('click').on('click', function () {
                var $btn = $('#h5MmTraePersonalCheckin');
                $btn.text('签到中…');
                postJSON('gateway/admin/trae/personal/checkin', {}).done(function (res) {
                    $btn.text('🎁 立即签到');
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '签到失败'); return; }
                    var b = res.body || {};
                    toast(b.message || '签到完成');
                    loadTraeStatus();
                }).fail(function () {
                    $btn.text('🎁 立即签到');
                    toast('签到失败');
                });
            });

            /* storage.json 提取通道（2026-12-25）：扫码授权被 TRAE 限制为 127.0.0.1 回调后推荐路径 */
            $('#h5MmTraePersonalExtractBtn').off('click').on('click', function () {
                $('#h5MmTraePersonalExtractBox').toggle();
            });

            $('#h5MmTraePersonalExtractSave').off('click').on('click', function () {
                var text = $('#h5MmTraePersonalExtractInput').val() || '';
                if (!$.trim(text)) { toast('请先粘贴 storage.json 全文'); return; }
                var $btn = $('#h5MmTraePersonalExtractSave');
                $btn.text('提取中…');
                var directJwt = $('#h5MmTraePersonalDirectJwt').is(':checked');
                postJSON('gateway/admin/trae/personal/extract', { storageJson: text, directJwt: directJwt }).done(function (res) {
                    $btn.text('提取并登录');
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '提取失败'); return; }
                    var b = res.body || {};
                    renderTraeStatus(b);
                    fmtPersonalCard(b.personal);
                    $('#h5MmTraePersonalExtractInput').val('');
                    $('#h5MmTraePersonalExtractBox').hide();
                    toast('TRAE 个人版凭据已从 storage.json 提取并生效' + (directJwt ? '（JWT 直用）' : ''));
                }).fail(function () {
                    $btn.text('提取并登录');
                    toast('提取失败');
                });
            });

            $('#h5MmTraePersonalCredSave').off('click').on('click', function () {
                var token = $.trim($('#h5MmTraePersonalCredInput').val() || '');
                if (!token) { toast('请先粘贴个人版凭据'); return; }
                postJSON('gateway/admin/trae/personal/credential', { credential: token }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '凭据换取失败'); return; }
                    var b = res.body || {};
                    renderTraeStatus(b);
                    fmtPersonalCard(b.personal);
                    $('#h5MmTraePersonalCredInput').val('');
                    $('#h5MmTraePersonalPasteBox').hide();
                    toast('TRAE 个人版凭据已更新');
                }).fail(function () { toast('凭据换取失败'); });
            });

            $('#h5MmTraeSaveCred').off('click').on('click', function () {
                var token = prompt('粘贴 TRAE 企业版凭据：回调整段 URL / 裸 JWT / refresh_token');
                if (!token || !$.trim(token)) return;
                postJSON('gateway/admin/trae/credential', { refreshToken: $.trim(token) }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '凭据换取失败'); return; }
                    renderTraeStatus(res.body);
                    toast('TRAE 凭据已更新');
                }).fail(function () { toast('凭据换取失败'); });
            });

            /* Qoder device 登录：浏览器授权 + 2s 轮询 */
            var qoderLoginTimer = null;
            function stopQoderLoginPolling() { if (qoderLoginTimer) { clearInterval(qoderLoginTimer); qoderLoginTimer = null; } }
            function setQoderLoginStatus(html, show) {
                var $s = $('#h5MmQoderLoginStatus');
                if (show === false) { $s.hide().html(''); return; }
                $s.html(html).show();
            }
            $('#h5MmQoderLoginBtn').off('click').on('click', function () {
                if (qoderLoginTimer) {
                    postJSON('gateway/admin/qoder/device-login/cancel', { sessionId: $('#h5MmQoderLoginBtn').attr('data-session') || '' });
                    stopQoderLoginPolling();
                    setQoderLoginStatus('', false);
                    $(this).text('🌐 扫码/网页登录');
                    return;
                }
                var $btn = $(this).text('发起中…');
                postJSON('gateway/admin/qoder/device-login/start', {}).done(function (res) {
                    $btn.text('取消登录');
                    if (res.errorCode !== '000000' || !res.body) {
                        toast(res.errorMsg || '发起登录失败');
                        $btn.text('🌐 扫码/网页登录');
                        return;
                    }
                    var sessionId = res.body.sessionId;
                    var authUrl = res.body.authUrl;
                    $btn.attr('data-session', sessionId);
                    setQoderLoginStatus('<a href="' + esc(authUrl) + '" target="_blank" rel="noopener" style="color:var(--accent);word-break:break-all;">点此打开授权页</a>选账号授权，完成后本页自动检测。', true);
                    var deadline = Date.now() + 5 * 60 * 1000;
                    qoderLoginTimer = setInterval(function () {
                        if (Date.now() > deadline) {
                            stopQoderLoginPolling();
                            setQoderLoginStatus('登录超时，请重新发起。', true);
                            $('#h5MmQoderLoginBtn').text('🌐 扫码/网页登录');
                            return;
                        }
                        postJSON('gateway/admin/qoder/device-login/poll', { sessionId: sessionId }).done(function (r) {
                            if (r.errorCode !== '000000' || !r.body) return;
                            var b = r.body;
                            if (b.status === 'authorized') {
                                stopQoderLoginPolling();
                                setQoderLoginStatus('🟢 ' + esc(b.message || '登录成功'), true);
                                $('#h5MmQoderLoginBtn').text('🌐 扫码/网页登录');
                                loadQoderCheckin();
                            } else if (b.status === 'failed') {
                                stopQoderLoginPolling();
                                setQoderLoginStatus('🔴 ' + esc(b.message || '登录失败'), true);
                                $('#h5MmQoderLoginBtn').text('🌐 扫码/网页登录');
                            }
                        }).fail(function () { /* 网络抖动：下个周期重试 */ });
                    }, 2000);
                }).fail(function (xhr) {
                    var r = xhr.responseJSON || {};
                    toast(r.errorMsg || '发起登录失败');
                    $btn.text('🌐 扫码/网页登录');
                });
            });
            $('#h5MmQoderClaim').off('click').on('click', function () {
                postJSON('gateway/admin/qoder/checkin/claim', {}).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '领取失败'); return; }
                    renderQoderCheckin(res.body);
                    toast(((res.body && res.body.claim) || {}).message || '已处理');
                }).fail(function () { toast('领取失败'); });
            });

            $('#h5MmFreeSave').off('click').on('click', function () {
                var lines = ($('#h5MmFree').val() || '').split(/\r?\n/)
                    .map(function (s) { return $.trim(s); }).filter(function (s) { return !!s; });
                postJSON('gateway/admin/free-priority', { list: lines }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '保存失败'); return; }
                    renderFreePriority(res.body);
                    toast('优先级已保存');
                }).fail(function () { toast('保存失败'); });
            });
            $('#h5MmFreeReset').off('click').on('click', function () {
                postJSON('gateway/admin/free-priority', { list: [] }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '操作失败'); return; }
                    renderFreePriority(res.body);
                    toast('已恢复自动顺序');
                }).fail(function () { toast('操作失败'); });
            });

            $('#h5MmFallbackSave').off('click').on('click', function () {
                var lines = ($('#h5MmFallback').val() || '').split(/\r?\n/)
                    .map(function (s) { return $.trim(s); }).filter(function (s) { return !!s; });
                postJSON('gateway/admin/fallback-models', { list: lines }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '保存失败'); return; }
                    renderFallbackModels(res.body);
                    toast('兜底模型已保存');
                }).fail(function () { toast('保存失败'); });
            });
            $('#h5MmFallbackClear').off('click').on('click', function () {
                postJSON('gateway/admin/fallback-models', { list: [] }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '操作失败'); return; }
                    renderFallbackModels(res.body);
                    toast('已清空兜底模型');
                }).fail(function () { toast('操作失败'); });
            });

            /* ================= 账号最优先（provider 置顶） ================= */

            function renderPriorityProviders(b) {
                b = b || {};
                $('#h5MmPriorityProviders').val((b.manual || []).join('\n'));
                var known = b.known || [], manual = b.manual || [];
                var nameOf = {};
                known.forEach(function (k) { nameOf[k.id] = k.name; });
                $('#h5MmPriorityProvidersHint').html(manual.length
                    ? '当前生效：' + manual.map(function (id) { return esc(nameOf[id] || id); }).join(' → ')
                    : '未配置，自动排序');
            }

            function loadPriorityProviders() {
                $.ajax({ url: 'gateway/admin/priority-providers', type: 'GET', dataType: 'json', cache: false })
                    .done(function (res) {
                        if (res.errorCode === '000000') renderPriorityProviders(res.body);
                    });
            }
            loadPriorityProviders();

            $('#h5MmPriorityProvidersSave').off('click').on('click', function () {
                var lines = ($('#h5MmPriorityProviders').val() || '').split(/\r?\n/)
                    .map(function (s) { return $.trim(s); }).filter(function (s) { return !!s; });
                postJSON('gateway/admin/priority-providers', { list: lines }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '保存失败'); return; }
                    renderPriorityProviders(res.body);
                    toast('账号最优先已保存');
                }).fail(function () { toast('保存失败'); });
            });
            $('#h5MmPriorityProvidersClear').off('click').on('click', function () {
                postJSON('gateway/admin/priority-providers', { list: [] }).done(function (res) {
                    if (res.errorCode !== '000000') { toast(res.errorMsg || '操作失败'); return; }
                    renderPriorityProviders(res.body);
                    toast('已清空，恢复自动排序');
                }).fail(function () { toast('操作失败'); });
            });

            $('#h5MmSwitch').off('change').on('change', function () {
                var on = $(this).prop('checked');
                postJSON('gateway/admin/switch', { on: on }).done(function (res) {
                    if (res.errorCode !== '000000') {
                        toast(res.errorMsg || '切换失败');
                        $('#h5MmSwitch').prop('checked', !on);
                        return;
                    }
                    $('#h5MmSwitchLabel').text(on ? '开（用户自选模型生效）' : '关（静默映射免费模型）');
                });
            });
            $('#h5MmStatus').off('click').on('click', refreshStatus);
            $('#h5MmAutoEnabled').on('change', function () {
                var on = $(this).prop('checked');
                postJSON('gateway/admin/automation/enabled', { enabled: on }).done(function (res) {
                    if (res.errorCode === '000000') {
                        $('#h5MmAutoEnabledLabel').text(on ? '已开启' : '已关闭');
                        toast(on ? '积分自动化已开启' : '积分自动化已关闭');
                    } else {
                        toast(res.errorMsg || '保存失败');
                        $('#h5MmAutoEnabled').prop('checked', !on);
                    }
                }).fail(function () { toast('保存失败'); $('#h5MmAutoEnabled').prop('checked', !on); });
            });
            $('#h5MmAutoRunAll').on('click', function () {
                var $btn = $(this);
                $btn.text('执行中…');
                Object.keys(AUTO_KIND_LABEL).forEach(function (k) { state.autoRunning[k] = true; });
                renderAuto();
                postJSON('gateway/admin/automation/runAll', {}).done(function (res) {
                    $btn.text('▶ 一键执行全部');
                    state.autoRunning = {};
                    if (res.errorCode === '000000') {
                        var rows = res.body || [];
                        toast(rows.map(function (s) { return (AUTO_KIND_LABEL[s.kind] || s.kind) + ': ' + (s.message || ''); }).join(' | '));
                        loadAutomation();
                    } else { toast(res.errorMsg || '执行失败'); renderAuto(); }
                }).fail(function () { $btn.text('▶ 一键执行全部'); state.autoRunning = {}; renderAuto(); toast('执行失败'); });
            });
            $('#h5MmAutoList').on('click', '.h5-mm-auto-run', function () {
                var kind = $(this).data('kind');
                state.autoRunning[kind] = true;
                renderAuto();
                postJSON('gateway/admin/automation/run', { kind: kind }).done(function (res) {
                    $btn.text('立即执行');
                    if (res.errorCode === '000000') {
                        toast('执行完成：' + ((res.body && res.body.message) || ''));
                        loadAutomation();
                    } else {
                        toast(res.errorMsg || '执行失败');
                    }
                }).fail(function () { $btn.text('立即执行'); toast('执行失败'); });
            });

            /* 浏览器扫码登录 */
            $('#h5MmBrowserLoginBtn').show();
            $('#h5MmBrowserLoginBtn').off('click').on('click', function () {
                if (loginTimer) cancelBrowserLogin();
                else startBrowserLogin();
            });
            $('#h5MmLoginProduct').off('click').on('click', function () {
                var $t = $(this);
                var next = $t.attr('data-product') === 'buddy' ? 'workbuddy' : 'buddy';
                $t.attr('data-product', next).text(next === 'buddy' ? '国内通道 ▾' : '国际通道 ▾');
            });
        }

        refreshPage();
    }

    registerH5Module('modelManage', renderModelManage);

})();