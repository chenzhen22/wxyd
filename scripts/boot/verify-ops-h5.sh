#!/bin/bash
# H5 运维台部署内容校验
H=$(curl -s --max-time 5 http://127.0.0.1:8090/api/ops-h5.html)
echo "menu_cards=$(printf '%s' "$H" | grep -c oh-menu-card)"
echo "model_page=$(printf '%s' "$H" | grep -c ohPageModel)"
echo "appver_page=$(printf '%s' "$H" | grep -c ohPageAppversion)"
echo "menumanage_page=$(printf '%s' "$H" | grep -c ohPageMenumanage)"
echo "patrol_page=$(printf '%s' "$H" | grep -c ohPagePatrol)"
echo "gw_dom_kpi=$(printf '%s' "$H" | grep -c mmKpiAccounts)"
echo "av_dom_input=$(printf '%s' "$H" | grep -c avFileInput)"
echo "patrol_dom_list=$(printf '%s' "$H" | grep -c patrolReportList)"
echo "tabbar_left=$(printf '%s' "$H" | grep -c ohTabbar)"
