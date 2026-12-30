/**
 * Dubbo 调用测试工具（移植自 do_dubbo，适配 wxyd 暗色玻璃风格 + jQuery）。
 * 请求配置按用户存于服务端 dubbo_request 表（dubbo/requests* 接口），支持目录分组：
 * 目录节点可折叠/展开（双击目录名或点箭头），折叠状态记于 localStorage。
 * 首次升级时自动把 localStorage 旧数据（键 dubbo-call-tool.requests）迁入服务端。
 */
var DubboTool = (function ($) {
    var STORAGE_KEY = 'dubbo-call-tool.requests';
    var COLLAPSE_KEY = 'dubbo-call-tool.collapsed';
    var DEFAULT_PARAM_JSON = JSON.stringify({ reqId: '$reqId', dataMap: {} }, null, 2);
    var currentId = null;
    var requests = [];          // 服务端拉取的请求列表（含 folder 字段）
    var searchTerm = '';
    var collapsed = {};         // 目录名 -> true 折叠

    function gid(id) { return document.getElementById(id); }

    function loadCollapsed() {
        try {
            var raw = localStorage.getItem(COLLAPSE_KEY);
            var obj = raw ? JSON.parse(raw) : null;
            return (obj && typeof obj === 'object') ? obj : {};
        } catch (e) { return {}; }
    }

    function saveCollapsed() {
        try { localStorage.setItem(COLLAPSE_KEY, JSON.stringify(collapsed)); } catch (e) { /* 忽略 */ }
    }

    /** Result 包裹类接口：POST {body:{...}}，回包 res.body / res.errorMsg */
    function postApi(url, body, done, fail) {
        $.ajax({
            url: url,
            type: 'POST',
            contentType: 'application/json',
            data: JSON.stringify({ body: body || {} })
        }).done(function (res) {
            if (res && res.errorCode && res.errorCode !== '000000') {
                (fail || showError)(res.errorMsg || '操作失败');
            } else if (done) {
                done(res ? res.body : null, res);
            }
        }).fail(function (jqXHR) {
            if (jqXHR.status === 401) return; // 全局 ajaxError 处理并跳转
            (fail || showError)('请求失败：HTTP ' + jqXHR.status);
        });
    }

    /** 从服务端拉取我的请求列表，随后可选执行回调 */
    function loadRequests(done) {
        $.ajax({ url: 'dubbo/requests', type: 'GET', dataType: 'json' })
            .done(function (res) {
                requests = (res && Array.isArray(res.body)) ? res.body : [];
                maybeMigrateLocal(function () {
                    refreshList();
                    refreshFolderList();
                    if (done) { done(); }
                });
            })
            .fail(function (jqXHR) {
                if (jqXHR.status === 401) return;
                showError('加载请求列表失败：HTTP ' + jqXHR.status);
            });
    }

    /**
     * 旧版 localStorage 数据迁移：服务端为空且本地有存量时，逐条推入服务端。
     * 本地数据保留不清除（下次服务端非空即不再迁移，留着兜底）。
     */
    function maybeMigrateLocal(done) {
        if (requests.length > 0) { done(); return; }
        var local = [];
        try {
            var raw = localStorage.getItem(STORAGE_KEY);
            var arr = raw ? JSON.parse(raw) : null;
            local = Array.isArray(arr) ? arr : [];
        } catch (e) { /* 忽略 */ }
        if (local.length === 0) { done(); return; }
        var pending = local.slice();
        (function next() {
            if (pending.length === 0) {
                loadRequests(function () { showError(''); alert('已把本地保存的 ' + local.length + ' 条请求迁入服务端'); });
                return;
            }
            var cfg = pending.shift();
            postApi('dubbo/requests/save', sanitize(cfg), function () { next(); }, function (msg) {
                showError('迁移失败：' + msg);
            });
        })();
    }

    /** 清洗一条配置为服务端可接受的字段 */
    function sanitize(cfg) {
        cfg = cfg || {};
        return {
            id: cfg.id || null,
            name: cfg.name || '',
            folder: cfg.folder || '',
            registryAddress: cfg.registryAddress || '',
            serviceName: cfg.serviceName || '',
            version: cfg.version || '',
            timeout: parseInt(cfg.timeout, 10) || 30000,
            interfaceName: cfg.interfaceName || '',
            methodName: cfg.methodName || '',
            paramJson: cfg.paramJson || ''
        };
    }

    function folders() {
        var set = {};
        requests.forEach(function (c) { if (c.folder) { set[c.folder] = true; } });
        return Object.keys(set).sort();
    }

    function isNameTaken(name, folder, excludeId) {
        var n = (name || '').trim();
        var f = folder || '';
        if (!n) { return false; }
        return requests.some(function (c) {
            return c.name === n && (c.folder || '') === f && c.id !== excludeId;
        });
    }

    function readForm() {
        return {
            id: gid('dubboId').value || null,
            name: gid('dubboName').value.trim(),
            folder: gid('dubboFolder').value.trim(),
            registryAddress: gid('dubboRegistryAddress').value.trim(),
            serviceName: gid('dubboServiceName').value.trim(),
            version: gid('dubboVersion').value.trim(),
            timeout: parseInt(gid('dubboTimeout').value, 10) || 30000,
            interfaceName: gid('dubboInterfaceName').value.trim(),
            methodName: gid('dubboMethodName').value.trim(),
            paramJson: gid('dubboParamJson').value.trim()
        };
    }

    function fillForm(cfg) {
        cfg = cfg || {};
        gid('dubboId').value = cfg.id || '';
        gid('dubboName').value = cfg.name || '';
        gid('dubboFolder').value = cfg.folder || '';
        gid('dubboRegistryAddress').value = cfg.registryAddress || 'zookeeper://127.0.0.1:2181';
        gid('dubboServiceName').value = cfg.serviceName || '';
        gid('dubboVersion').value = cfg.version || '1.0.0';
        gid('dubboTimeout').value = cfg.timeout || 30000;
        gid('dubboInterfaceName').value = cfg.interfaceName || 'com.ifp.core.flow.service.FlowService';
        gid('dubboMethodName').value = cfg.methodName || 'execute';
        // 参数 JSON 默认值：无保存值时展示含 $reqId 的默认模板
        gid('dubboParamJson').value = cfg.paramJson || DEFAULT_PARAM_JSON;
        currentId = cfg.id || null;
    }

    function clearResult() {
        gid('dubboResult').textContent = '';
        gid('dubboError').textContent = '';
        gid('dubboCost').textContent = '';
    }

    function showError(msg) {
        gid('dubboError').textContent = msg || '';
    }

    /**
     * 项目默认风格的输入弹框（替代原生 prompt）。
     * dubboPrompt('输入新名称：', '默认值', function(value) { ... })；
     * 取消/关闭不回调，确认回调 trim 后的非空值。
     */
    var _promptCb = null;
    function dubboPrompt(title, defVal, cb) {
        _promptCb = cb;
        gid('dubboPromptTitle').textContent = title || '提示';
        gid('dubboPromptInput').value = defVal || '';
        $('#dubboPromptModal').show();
        var input = gid('dubboPromptInput');
        setTimeout(function () { input.focus(); input.select(); }, 50);
    }
    function closePromptModal() {
        $('#dubboPromptModal').hide();
        _promptCb = null;
    }

    function showResult(cr) {
        gid('dubboCost').textContent = '(' + cr.costMs + ' ms)';
        gid('dubboResult').textContent = cr.success ? JSON.stringify(cr.response, null, 2) : '';
        gid('dubboError').textContent = cr.success ? '' : (cr.error || '');
    }

    /* ---------------- 左侧目录树 ---------------- */

    function requestItem(cfg) {
        var li = document.createElement('li');
        li.className = 'dubbo-sub';
        var a = document.createElement('a');
        a.textContent = cfg.name || cfg.id || '';
        a.href = 'javascript:void(0)';
        a.title = (cfg.folder ? '[' + cfg.folder + '] ' : '') + (cfg.interfaceName || '') + '#' + (cfg.methodName || '');
        a.addEventListener('click', function () { loadConfig(cfg.id); });
        var rn = document.createElement('button');
        rn.textContent = '改名';
        rn.className = 'btn-api dubbo-mini';
        rn.addEventListener('click', function (e) { e.stopPropagation(); renameConfig(cfg.id); });
        var del = document.createElement('button');
        del.textContent = '删';
        del.className = 'btn-del dubbo-mini';
        del.addEventListener('click', function (e) { e.stopPropagation(); deleteConfig(cfg.id); });
        li.appendChild(a);
        li.appendChild(rn);
        li.appendChild(del);
        return li;
    }

    function folderItem(folder, children) {
        var li = document.createElement('li');
        li.className = 'dubbo-folder';
        li.setAttribute('data-folder', folder);
        if (collapsed[folder]) { li.classList.add('collapsed'); }
        // 头部行（flex）：箭头 + 目录名 + 操作按钮；子请求列表独立在下，避免被父级 flex 横排
        var head = document.createElement('div');
        head.className = 'dubbo-folder-head';
        var arrow = document.createElement('span');
        arrow.className = 'dubbo-folder-arrow';
        arrow.textContent = collapsed[folder] ? '▸' : '▾';
        arrow.addEventListener('click', function (e) { e.stopPropagation(); toggleFolder(folder, li); });
        var label = document.createElement('a');
        label.className = 'dubbo-folder-name';
        label.textContent = '📁 ' + folder;
        label.href = 'javascript:void(0)';
        label.title = '双击折叠/展开';
        // 双击折叠/展开（需求指定）；阻止双击选中文本
        label.addEventListener('dblclick', function (e) {
            e.preventDefault();
            toggleFolder(folder, li);
        });
        var rn = document.createElement('button');
        rn.textContent = '改名';
        rn.className = 'btn-api dubbo-mini';
        rn.addEventListener('click', function (e) { e.stopPropagation(); renameFolder(folder); });
        var del = document.createElement('button');
        del.textContent = '删';
        del.className = 'btn-del dubbo-mini';
        del.title = '删除目录（目录下请求回落根目录）';
        del.addEventListener('click', function (e) { e.stopPropagation(); deleteFolder(folder); });
        head.appendChild(arrow);
        head.appendChild(label);
        head.appendChild(rn);
        head.appendChild(del);
        var ul = document.createElement('ul');
        ul.className = 'dubbo-folder-children';
        children.forEach(function (cfg) { ul.appendChild(requestItem(cfg)); });
        li.appendChild(head);
        li.appendChild(ul);
        return li;
    }

    function toggleFolder(folder, li) {
        collapsed[folder] = !collapsed[folder];
        if (!collapsed[folder]) { delete collapsed[folder]; }
        if (li) { li.classList.toggle('collapsed', !!collapsed[folder]); }
        saveCollapsed();
    }

    function refreshList() {
        var ul = gid('dubboConfigList');
        ul.innerHTML = '';
        var q = searchTerm.trim().toLowerCase();

        // 搜索态：平铺匹配的请求，忽略目录结构
        if (q) {
            requests.forEach(function (cfg) {
                var label = (cfg.name || cfg.id || '');
                if (label.toLowerCase().indexOf(q) === -1) { return; }
                ul.appendChild(requestItem(cfg));
            });
            if (!ul.firstChild) {
                var empty = document.createElement('li');
                empty.className = 'dubbo-empty';
                empty.textContent = '无匹配请求';
                ul.appendChild(empty);
            }
            return;
        }

        // 根目录请求在前，其后按目录分组
        requests.filter(function (c) { return !c.folder; })
            .forEach(function (cfg) { ul.appendChild(requestItem(cfg)); });
        folders().forEach(function (f) {
            ul.appendChild(folderItem(f, requests.filter(function (c) { return c.folder === f; })));
        });
        if (!ul.firstChild) {
            var empty = document.createElement('li');
            empty.className = 'dubbo-empty';
            empty.textContent = '暂无请求，点「新建请求」开始';
            ul.appendChild(empty);
        }
    }

    /** 刷新表单里目录下拉（datalist）的可选项 */
    function refreshFolderList() {
        var dl = gid('dubboFolderList');
        dl.innerHTML = '';
        folders().forEach(function (f) {
            var opt = document.createElement('option');
            opt.value = f;
            dl.appendChild(opt);
        });
    }

    /* ---------------- 请求操作 ---------------- */

    function loadConfig(id) {
        var cfg = requests.filter(function (c) { return c.id === id; })[0];
        if (cfg) { fillForm(cfg); clearResult(); }
        else { showError('列表中没有找到该请求'); }
    }

    function newRequest() {
        fillForm({});
        clearResult();
    }

    function saveConfig() {
        var cfg = readForm();
        if (!cfg.name) { showError('请填写名称'); return; }
        // 防误覆盖：名称或目录与已加载请求不一致 → 视为新请求（改名请用「改名」按钮），
        // 否则在别的请求上改名字保存会悄悄把原请求整个覆盖掉
        var loaded = cfg.id ? requests.filter(function (c) { return c.id === cfg.id; })[0] : null;
        if (cfg.id && loaded && (loaded.name !== cfg.name || (loaded.folder || '') !== cfg.folder)) {
            cfg.id = null;
        }
        if (isNameTaken(cfg.name, cfg.folder, cfg.id)) {
            var hint = cfg.folder ? ('目录「' + cfg.folder + '」下已存在：' + cfg.name) : ('已存在同名请求：' + cfg.name);
            dubboPrompt(hint + '，请输入新名称：', cfg.name + '-副本', function (newName) {
                gid('dubboName').value = cfg.name = newName;
                saveConfig();
            });
            return;
        }
        $("#loadingMsg").text("正在保存…");
        loading(true);
        postApi('dubbo/requests/save', cfg, function (saved) {
            loading(false);
            if (saved) {
                fillForm(saved);
                upsertLocal(saved);
            }
            refreshList();
            refreshFolderList();
            clearResult();
        }, function (msg) {
            loading(false);
            showError(msg || '保存失败');
        });
    }

    /** 用服务端回包同步内存列表 */
    function upsertLocal(saved) {
        for (var i = 0; i < requests.length; i++) {
            if (requests[i].id === saved.id) { requests[i] = saved; return; }
        }
        requests.push(saved);
    }

    function renameConfig(id) {
        var cfg = requests.filter(function (c) { return c.id === id; })[0];
        if (!cfg) { return; }
        dubboPrompt('输入新名称：', cfg.name || '', function (newName) {
            cfg = $.extend({}, sanitize(cfg), { id: id, name: newName });
            postApi('dubbo/requests/save', cfg, function (saved) {
                if (saved) {
                    upsertLocal(saved);
                    if (currentId === id) { fillForm(saved); }
                }
                refreshList();
                clearResult();
            }, function (msg) { showError(msg || '改名失败'); });
        });
    }

    function deleteConfig(id) {
        confirmModal('确定删除该请求？', function () {
            postApi('dubbo/requests/delete', { id: id }, function () {
                requests = requests.filter(function (c) { return c.id !== id; });
                if (currentId === id) { fillForm({}); }
                refreshList();
                clearResult();
            }, function (msg) { showError(msg || '删除失败'); });
        });
    }

    /* ---------------- 目录操作 ---------------- */

    function renameFolder(folder) {
        dubboPrompt('输入目录新名称：', folder, function (newName) {
            postApi('dubbo/folders/rename', { old: folder, new: newName }, function () {
                if (collapsed[folder]) { delete collapsed[folder]; collapsed[newName] = true; saveCollapsed(); }
                loadRequests();
            }, function (msg) { showError(msg || '目录改名失败'); });
        });
    }

    function deleteFolder(folder) {
        confirmModal('删除目录「' + folder + '」？目录下的请求会回落到根目录（不会删除请求）。', function () {
            postApi('dubbo/folders/delete', { folder: folder }, function () {
                if (collapsed[folder]) { delete collapsed[folder]; saveCollapsed(); }
                loadRequests();
            }, function (msg) { showError(msg || '目录删除失败'); });
        });
    }

    /* ---------------- 导入/导出 ---------------- */

    function exportFile() {
        var data = { version: 2, requests: requests };
        var blob = new Blob([JSON.stringify(data, null, 2)], { type: 'application/json' });
        var url = URL.createObjectURL(blob);
        var a = document.createElement('a');
        a.href = url;
        a.download = 'dubbo-configs.json';
        document.body.appendChild(a);
        a.click();
        document.body.removeChild(a);
        URL.revokeObjectURL(url);
    }

    function importFile(file) {
        if (!file) { return; }
        var reader = new FileReader();
        reader.onload = function (ev) {
            try {
                var obj = JSON.parse(ev.target.result);
                var arr = Array.isArray(obj)
                    ? obj
                    : (obj && Array.isArray(obj.requests)) ? obj.requests : null;
                if (!arr) { throw new Error('文件中缺少请求数组（应为数组或 { version, requests }）'); }
                var pending = arr.map(function (c) {
                    if (!c || typeof c !== 'object') { return null; }
                    return sanitize(c);
                }).filter(function (c) { return c !== null; });
                if (pending.length === 0) { showError('文件中没有有效请求'); return; }
                var okCount = 0;
                (function next() {
                    if (pending.length === 0) {
                        loadRequests(function () { showError(''); alert('已导入 ' + okCount + ' 条请求'); });
                        return;
                    }
                    var cfg = pending.shift();
                    postApi('dubbo/requests/save', cfg, function () { okCount++; next(); },
                        function (msg) { next(); });
                })();
            } catch (err) {
                showError('加载文件失败：' + err.message + '（当前列表保持不变）');
            }
        };
        reader.onerror = function () { showError('读取文件失败'); };
        reader.readAsText(file);
        gid('dubboFileInput').value = '';
    }

    function invoke() {
        var cfg = readForm();
        if (!cfg.registryAddress || !cfg.serviceName) { showError('请填写注册中心与服务名'); return; }
        clearResult();
        $("#loadingMsg").text("正在调用 Dubbo 接口…");
        showLoading();
        $.ajax({
            url: 'dubbo/invoke',
            type: 'POST',
            contentType: 'application/json',
            data: JSON.stringify(cfg)
        }).done(function (cr) {
            showResult(cr);
        }).fail(function (jqXHR) {
            if (jqXHR.status === 401) return; // 全局 ajaxError 处理并跳转
            showError('调用失败：HTTP ' + jqXHR.status);
        }).always(function () {
            hideLoading();
        });
    }

    function showLoading() { loading(true); }
    function hideLoading() { loading(false); }

    function formatJson() {
        var raw = gid('dubboParamJson').value.trim();
        if (!raw) { return; }
        try {
            gid('dubboParamJson').value = JSON.stringify(JSON.parse(raw), null, 2);
        } catch (err) {
            showError('JSON 格式有误：' + err.message);
        }
    }

    /**
     * 一键沉淀（R2）：把当前 Dubbo 调用配置存为我的私有笔记。
     * Dubbo 没有资料页，摘录对象是「可复用的调用样例」——
     * 调通过的接口 + 参数是最值得沉淀的经验之一，下次直接翻笔记复用。
     */
    function saveAsNote() {
        var cfg = readForm();
        if (!cfg.interfaceName || !cfg.methodName) {
            showError('请先填写接口名与方法名');
            return;
        }
        var title = (cfg.name || (cfg.serviceName || 'Dubbo') + '.' + cfg.methodName);
        var md = [
            '## 调用配置',
            '```json',
            JSON.stringify({
                registryAddress: cfg.registryAddress,
                serviceName: cfg.serviceName,
                version: cfg.version,
                interfaceName: cfg.interfaceName,
                methodName: cfg.methodName,
                timeout: cfg.timeout
            }, null, 2),
            '```',
            '## 请求参数',
            '```json',
            cfg.paramJson || '{}',
            '```'
        ];
        var res = gid('dubboResult').textContent;
        if (res) {
            md.push('## 上次调用结果');
            md.push('```json');
            md.push(res.length > 4000 ? res.slice(0, 4000) + '\n...（已截断）' : res);
            md.push('```');
        }
        if (typeof Note === 'undefined' || !Note.saveFromSource) {
            showError('笔记模块未就绪');
            return;
        }
        Note.saveFromSource('dubbo/' + (currentId || cfg.name || 'call'),
            title, 'Dubbo', md.join('\n'), function (ok, msg) {
                if (ok) {
                    showError('');
                    alert('已存为私有笔记：' + msg);
                } else {
                    showError(msg || '保存失败');
                }
            });
    }

    function init() {
        collapsed = loadCollapsed();
        // 输入弹框（项目默认风格）：确认/取消/关闭 + 回车提交
        $('#dubboPromptOk').click(function () {
            var v = gid('dubboPromptInput').value.trim();
            if (!v) { return; }
            var cb = _promptCb;
            closePromptModal();
            if (cb) { cb(v); }
        });
        $('#dubboPromptCancel').click(closePromptModal);
        $('#dubboPromptClose').click(closePromptModal);
        $('#dubboPromptInput').keydown(function (e) {
            if (e.key === 'Enter') { $('#dubboPromptOk').click(); }
        });
        gid('dubboNew').addEventListener('click', newRequest);
        gid('dubboSave').addEventListener('click', saveConfig);
        gid('dubboInvokeTop').addEventListener('click', invoke);
        gid('dubboInvoke').addEventListener('click', invoke);
        gid('dubboRename').addEventListener('click', function () {
            if (currentId) { renameConfig(currentId); } else { showError('请先保存或从左侧列表加载请求'); }
        });
        gid('dubboDelete').addEventListener('click', function () {
            if (currentId) { deleteConfig(currentId); } else { showError('请先保存或从左侧列表加载请求'); }
        });
        gid('dubboFormat').addEventListener('click', formatJson);
        var $btn = document.getElementById('dubboSaveNote');
        if ($btn) { $btn.addEventListener('click', saveAsNote); }
        gid('dubboSearch').addEventListener('input', function (e) {
            searchTerm = e.target.value || '';
            refreshList();
        });
        gid('dubboLoadBtn').addEventListener('click', function () { gid('dubboFileInput').click(); });
        gid('dubboFileInput').addEventListener('change', function (e) { importFile(e.target.files[0]); });
        gid('dubboSaveFileBtn').addEventListener('click', exportFile);

        newRequest();
        loadRequests();
    }

    return { init: init };
})(jQuery);

$(function () { DubboTool.init(); });
