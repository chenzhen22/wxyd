/**
 * TRAE LM Probe — 探针扩展（一次性诊断工具，非正式功能）
 *
 * 目的：验证 Trae 客户端的 vscode.lm 扩展 API 能拿到哪些语言模型、
 * sendRequest 是否走客户端准入通道（免 credits 判定）。
 *
 * 输出：
 *  1. 命令面板 "TRAE Probe: List Language Models" → 输出面板打印模型清单
 *  2. 命令面板 "TRAE Probe: Test Chat Request" → 对第一个模型发一条
 *     "回复ok" 并打印响应（成功=准入通；报错=错误码即判定依据）
 *  3. 探测结果同时写日志文件 ~/.trae-cn/lm-probe.log（便于 WSL 侧读取）
 */
const vscode = require('vscode');
const fs = require('fs');
const os = require('os');
const path = require('path');

function log(msg) {
    const line = `[${new Date().toISOString()}] ${msg}`;
    console.log(line);
    try {
        const dir = path.join(os.homedir(), '.trae-cn');
        fs.mkdirSync(dir, { recursive: true });
        fs.appendFileSync(path.join(dir, 'lm-probe.log'), line + '\n');
    } catch (e) { /* 忽略日志失败 */ }
}

async function listModels() {
    log('===== listModels 开始 =====');
    let total = 0;
    // vscode.lm.selectChatModels 的候选 filter 组合逐个试（兼容度未知）
    const filtersList = [
        undefined,                                   // 全量
        { family: 'glm' }, { family: 'deepseek' },   // 常见 family
        { vendor: 'trae' }, { vendor: 'icube' },
    ];
    for (const filters of filtersList) {
        try {
            const models = await vscode.lm.selectChatModels(filters);
            log(`filters=${JSON.stringify(filters)} -> ${models.length} 个`);
            for (const m of models) {
                log(`  [${filters ? JSON.stringify(filters) : 'all'}] id=${m.id} family=${m.family} vendor=${m.vendor} version=${m.version} maxInput=${m.maxInputTokens}`);
            }
            total = Math.max(total, models.length);
        } catch (e) {
            log(`filters=${JSON.stringify(filters)} 异常: ${e.message}`);
        }
    }
    // 兜底：看有没有 trae 自有命名空间 API（部分内核不挂 vscode.lm 而挂私有模块）
    try {
        const trae = vscode.extensions.getExtension('trae.solo') || vscode.extensions.getExtension('trae.ai');
        log('trae 扩展: ' + (trae ? trae.id + ' active=' + trae.isActive : '(未找到)'));
    } catch (e) { log('trae 扩展探测异常: ' + e.message); }
    log(`===== listModels 结束（最大 ${total} 个）=====`);
    vscode.window.showInformationMessage(`TRAE Probe: 发现 ${total} 个模型，详见 lm-probe.log`);
}

async function testChat() {
    log('===== testChat 开始 =====');
    try {
        const models = await vscode.lm.selectChatModels();
        if (!models.length) {
            log('无可用模型，testChat 终止');
            vscode.window.showWarningMessage('TRAE Probe: selectChatModels 返回空');
            return;
        }
        const m = models[0];
        log(`用模型 id=${m.id} family=${m.family} vendor=${m.vendor} 发送测试请求`);
        const messages = [vscode.LanguageModelChatMessage.User('回复ok两个字母即可')];
        const started = Date.now();
        const resp = await m.sendRequest(messages, {}, new vscode.CancellationTokenSource().token);
        let text = '', chunks = 0;
        for await (const part of resp.text) { text += part; chunks++; }
        const ms = Date.now() - started;
        log(`响应完成: ${ms}ms, ${chunks} 片, 文本长度 ${text.length}, 内容前100字: ${text.slice(0, 100)}`);
        // usage 探测
        try {
            const u = resp.usage;
            if (u) log(`usage: in=${u.inputTokens} out=${u.outputTokens}`);
        } catch (e) { log('usage 不可读: ' + e.message); }
        vscode.window.showInformationMessage(`TRAE Probe: 响应成功 ${ms}ms（详见 lm-probe.log）`);
    } catch (e) {
        // 关键诊断点：错误码/类型即服务端判定依据（4008=credits、4011=风控、其它=准入形态）
        log(`testChat 失败: name=${e.name} code=${e.code} message=${e.message}`);
        vscode.window.showErrorMessage(`TRAE Probe 失败: ${e.message} (code=${e.code})`);
    }
    log('===== testChat 结束 =====');
}

function activate(context) {
    log('TRAE LM Probe 已激活（探针模式，仅手动触发命令，无后台行为）');
    context.subscriptions.push(
        vscode.commands.registerCommand('traeProbe.list', listModels),
        vscode.commands.registerCommand('traeProbe.chat', testChat),
    );
}

function deactivate() {}

module.exports = { activate, deactivate };
