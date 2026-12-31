#!/bin/bash
# 校验迁移模块 JS 引用的元素 ID 是否都存在于 ops-h5.html
JS_DIR=/apps/GIT/wxyd/app/src/main/resources/static/Assets/js
H5=/apps/GIT/wxyd/app/src/main/resources/static/ops-h5.html
MISS=0
for f in gateway.js appversion.js menu-manage.js patrol.js; do
    # 提取 $('#id') / getElementById('id') / '#id' 形式的元素引用
    ids=$(grep -oE "\\\$\(['\"]#[A-Za-z0-9_-]+['\"]\)|getElementById\(['\"][A-Za-z0-9_-]+" "$JS_DIR/$f" \
        | grep -oE "[A-Za-z0-9_-]+$" | sort -u)
    for id in $ids; do
        if ! grep -q "id=\"$id\"" "$H5"; then
            echo "MISSING[$f] #$id"
            MISS=$((MISS+1))
        fi
    done
done
echo "MISSING_TOTAL=$MISS"
