/**
 * APK 版本控制模块（仅管理员）：上传 APK（服务端自动解析版本号）/ 列表 / 删除。
 * 通过 window.AppVersion.init() 懒加载，由 index.js 在点击菜单时调用。
 * 接口：app/version/upload(multipart)、app/version/list、app/version/delete。
 */
window.AppVersion = (function () {
    let initialized = false;
    let pendingFile = null; // 已选择待上传的 APK

    function fmtSize(bytes) {
        if (bytes == null) return "-";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(2) + " KB";
        return (bytes / 1024 / 1024).toFixed(2) + " MB";
    }

    function fmtTime(ts) {
        if (!ts) return "-";
        let d = new Date(ts);
        let p = function (n) { return String(n).padStart(2, "0"); };
        return d.getFullYear() + "-" + p(d.getMonth() + 1) + "-" + p(d.getDate())
            + " " + p(d.getHours()) + ":" + p(d.getMinutes()) + ":" + p(d.getSeconds());
    }

    function escapeHtml(s) {
        return String(s == null ? "" : s)
            .replace(/&/g, "&amp;").replace(/</g, "&lt;").replace(/>/g, "&gt;")
            .replace(/"/g, "&quot;").replace(/'/g, "&#39;");
    }

    function loadList() {
        $.ajax({
            url: "app/version/list", type: "get", cache: false, dataType: "json",
            success: function (res) {
                let list = (res && res.body) || [];
                $("#avCount").text("共 " + list.length + " 个版本");
                if (list.length === 0) {
                    $("#avTableBody").html('<tr><td colspan="99" style="text-align:center;color:#999;">暂无版本</td></tr>');
                    return;
                }
                let html = "";
                for (let i = 0; i < list.length; i++) {
                    let v = list[i];
                    let forceBadge = v.forceFlag == 1
                        ? '<span style="color:#f87171;">强制</span>' : '否';
                    html += '<tr>'
                        + '<td>' + escapeHtml(v.versionName) + '</td>'
                        + '<td>' + escapeHtml(v.versionCode) + '</td>'
                        + '<td>' + forceBadge + '</td>'
                        + '<td>' + fmtSize(v.fileSize) + '</td>'
                        + '<td title="' + escapeHtml(v.md5) + '">' + escapeHtml(String(v.md5 || '').substring(0, 8)) + '</td>'
                        + '<td>' + escapeHtml(v.remark) + '</td>'
                        + '<td>' + escapeHtml(v.createTime) + '</td>'
                        + '<td><button class="btn-del" data-id="' + escapeHtml(v.id) + '">删除</button></td>'
                        + '</tr>';
                }
                $("#avTableBody").html(html);
            },
            error: function () {
                $("#avTableBody").html('<tr><td colspan="99" style="text-align:center;color:#999;">加载失败</td></tr>');
            }
        });
    }

    function showSelectedFile() {
        if (!pendingFile) {
            $("#avFileName").text("");
            return;
        }
        $("#avFileName").text("✅ " + pendingFile.name + " （" + fmtSize(pendingFile.size) + "）");
    }

    function upload() {
        if (!pendingFile) {
            $("#avUploadMsg").text("请先选择 APK 文件").css("color", "#f87171");
            return;
        }
        let fd = new FormData();
        fd.append("file", pendingFile);
        fd.append("force", $('input[name="avForce"]:checked').val() || "0");
        fd.append("remark", $("#avRemark").val() || "");
        $("#avUploadBtn").prop("disabled", true);
        $("#avUploadMsg").text("上传中…").css("color", "rgba(255,255,255,.75)");
        $.ajax({
            url: "app/version/upload", type: "post", data: fd,
            processData: false, contentType: false, dataType: "json",
            success: function (res) {
                $("#avUploadBtn").prop("disabled", false);
                if (res && res.errorCode === "000000") {
                    let b = (res && res.body) || {};
                    $("#avUploadMsg").text("发布成功 v" + (b.versionName || "") + "（code=" + (b.versionCode || "") + (b.overwrite ? "，同版本覆盖" : "") + "）").css("color", "#3EB575");
                    pendingFile = null;
                    $("#avFileInput").val("");
                    $("#avRemark").val("");
                    showSelectedFile();
                    loadList();
                } else {
                    $("#avUploadMsg").text((res && res.errorMsg) || "上传失败").css("color", "#f87171");
                }
            },
            error: function () {
                $("#avUploadBtn").prop("disabled", false);
                $("#avUploadMsg").text("上传失败，请稍后重试").css("color", "#f87171");
            }
        });
    }

    function deleteVersion(id) {
        $.ajax({
            url: "app/version/delete", type: "post",
            contentType: "application/json", dataType: "json",
            data: JSON.stringify({ body: { id: id } }),
            success: function (res) {
                if (res && res.errorCode === "000000") {
                    loadList();
                } else {
                    alterModal((res && res.errorMsg) || "删除失败");
                }
            },
            error: function () { alterModal("删除失败，请稍后重试"); }
        });
    }

    function bindEvents() {
        $("#avPickBtn").on("click", function () { $("#avFileInput").click(); });
        $("#avFileInput").on("change", function () {
            pendingFile = this.files && this.files[0] ? this.files[0] : null;
            showSelectedFile();
        });
        $("#avUploadBtn").on("click", upload);
        // 列表为动态渲染，事件委托
        $("#appVersion").on("click", ".btn-del", function () {
            let id = $(this).data("id");
            if (confirm("确认删除该版本？记录与 APK 文件将一并删除")) deleteVersion(id);
        });
    }

    return {
        init: function () {
            if (initialized) return;
            initialized = true;
            bindEvents();
            loadList();
        }
    };
})();
