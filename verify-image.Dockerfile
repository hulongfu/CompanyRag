# 验收 ⑭ 的可复现探针：在真实构建产物的镜像内、以最终运行身份复现只读断言。
# 用法：docker build -t company-rag:fullcheck . && docker build -f verify-image.Dockerfile .
# 之所以写成构建期 RUN 而非 docker exec：断言失败能让构建本身失败，可直接接入门禁。
FROM company-rag:fullcheck

USER appuser

RUN set -u; \
    echo "=== 运行身份 ==="; id; \
    echo "=== jar 与入口 ==="; ls -l /app/app.jar; java -version 2>&1 | head -1; \
    echo "=== 技能目录属主与权限 ==="; ls -ld /app/agent_skills; \
    echo "残留写位数量(必须为0): $(find /app/agent_skills -perm /222 | wc -l)"; \
    if [ "$(find /app/agent_skills -perm /222 | wc -l)" != "0" ]; then echo "FAIL: 仍存在写位"; exit 1; fi; \
    if touch /app/agent_skills/_probe 2>/dev/null; then echo "FAIL: 技能目录可新建文件"; exit 1; fi; \
    echo "OK: 无法新建文件"; \
    if printf evil >> /app/agent_skills/requirements.txt 2>/dev/null; then echo "FAIL: 技能文件可追加"; exit 1; fi; \
    echo "OK: 无法篡改"; \
    rm -f /app/agent_skills/requirements.txt 2>/dev/null; \
    if [ ! -f /app/agent_skills/requirements.txt ]; then echo "FAIL: 技能文件可删除"; exit 1; fi; \
    echo "OK: 无法删除"; \
    echo "=== 技能内容仍可读（FileSystemSkillRegistry 启动扫描依赖） ==="; \
    ls /app/agent_skills | head -5; head -2 /app/agent_skills/get-weather/SKILL.md; \
    echo "=== 运行期目录必须仍可写 ==="; \
    touch /app/logs/_p /app/downloads/_p /app/data/uploads/_p /app/uploads/_p; \
    echo "runtime_dirs_writable=$?"; \
    echo "=== PYTHON_EXEC_PATH ==="; echo "$PYTHON_EXEC_PATH"; python3 --version
