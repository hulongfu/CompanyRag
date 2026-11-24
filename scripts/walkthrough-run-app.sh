#!/usr/bin/env bash
# 灰度前真机走查专用：以 .env 的环境加载方式启动应用（前台进程，由调用方后台化）。
# 单独成脚本的原因：.env 是 KEY=VALUE 明文，用 set -a + source 注入可避免逐个 export 漏项。
set -a
. ./.env
set +a
# 走查统一用 8080（README 与前端示例地址一致），覆盖 .env 里的 8081
export SERVER_PORT=8080
export LOG_PATH=./logs
exec "D:/programFile/java/jdk-17/bin/java" -jar company-rag-bootstrap/target/company-rag-bootstrap-1.0.0-SNAPSHOT.jar
