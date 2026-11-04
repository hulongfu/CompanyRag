#!/bin/sh
# Alertmanager 启动前渲染 SMTP 凭据。
#
# 为什么需要这一步：Alertmanager 不会展开配置文件里的 ${VAR}，会把 "${SMTP_USERNAME}"
# 当成字面量用户名去登录 SMTP，导致 QQ 返回 "535 Login fail"，且日志不会提示是占位符问题。
# 因此把配置文件以 .tmpl 只读挂载，启动时在容器内渲染成真实值再交给 Alertmanager。
#
# 渲染结果写入 /tmp（容器可写、非持久卷），避免明文凭据落盘到宿主机或数据卷。
set -eu

TEMPLATE=/etc/alertmanager/alertmanager.yml.tmpl
RENDERED=/tmp/alertmanager.yml

# 缺变量时立刻失败：否则会得到难以定位的 SMTP 535 认证错误。
for var in SMTP_FROM SMTP_USERNAME SMTP_AUTHORIZATION_CODE SMTP_TO; do
    if [ -z "$(printenv "$var")" ]; then
        echo "alertmanager-entrypoint: 环境变量 $var 未设置，拒绝启动" >&2
        exit 1
    fi
done

sed \
    -e "s|\${SMTP_FROM}|${SMTP_FROM}|g" \
    -e "s|\${SMTP_USERNAME}|${SMTP_USERNAME}|g" \
    -e "s|\${SMTP_AUTHORIZATION_CODE}|${SMTP_AUTHORIZATION_CODE}|g" \
    -e "s|\${SMTP_TO}|${SMTP_TO}|g" \
    "$TEMPLATE" > "$RENDERED"

exec /bin/alertmanager \
    --config.file="$RENDERED" \
    --storage.path=/alertmanager
