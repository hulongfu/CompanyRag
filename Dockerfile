# 多阶段构建（设计 D7 / §4.3）：
#   阶段 1 builder：mvn package（复用 maven-settings.xml 阿里云镜像 + dependency:go-offline 依赖层缓存）
#   阶段 2 runtime：只留 JRE + jar + agent_skills，最终镜像不含任何 .env 密钥文件
# 已知代价：首次构建需在容器内下载全部依赖（约 10 分钟）。
# 注意 maven-settings.xml 的 mirrorOf 必须覆盖 spring-milestones/spring-snapshots，
# 否则 Maven 会为每个依赖直连 repo.spring.io 查元数据，容器内该域名超时 63s，
# go-offline 层会拖到数小时（实测 3 小时未完成 vs 修复后 10 分钟完成）。

# ============================================
# 阶段 1：构建
# ============================================
FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /build
# 复用仓库已有的阿里云镜像配置
COPY maven-settings.xml /root/.m2/settings.xml
# 先只拷 pom.xml 以最大化依赖层缓存
COPY pom.xml .
COPY company-rag-common/pom.xml company-rag-common/
COPY company-rag-tenant/pom.xml company-rag-tenant/
COPY company-rag-document/pom.xml company-rag-document/
COPY company-rag-rag/pom.xml company-rag-rag/
COPY company-rag-agent/pom.xml company-rag-agent/
COPY company-rag-web/pom.xml company-rag-web/
COPY company-rag-bootstrap/pom.xml company-rag-bootstrap/
COPY company-rag-mcp/pom.xml company-rag-mcp/
COPY company-rag-mcp-client/pom.xml company-rag-mcp-client/
COPY company-rag-workflow/pom.xml company-rag-workflow/
# 只下载依赖（不打包），缓存该层，避免每次改业务代码都重新拉依赖
RUN mvn -B -q dependency:go-offline
# 再复制全部源码打包
# 用 maven.test.skip 而非 skipTests：.dockerignore 已排除 *Test.java，
# skipTests 仍会编译测试源码，测试源码被排除后引用缺失会直接编译失败。
COPY . .
RUN mvn -B -q clean package -Dmaven.test.skip=true

# ============================================
# 阶段 2：运行（保留原依赖安装与用户创建逻辑）
# ============================================
FROM docker.m.daocloud.io/library/eclipse-temurin:17-jre
WORKDIR /app

# 安装 Python 和系统依赖
# 先把 apt 源换到清华镜像：基础镜像（eclipse-temurin:17-jre，Ubuntu resolute）默认源走
# archive.ubuntu.com 的 80 端口，本机网络对该端口是 connection refused，
# 导致 apt-get update 索引全部拉取失败、后续包全部 "Unable to locate package"。
# 基础镜像使用 deb822 格式（sources.list.d/ubuntu.sources），故两个位置都做替换。
RUN set -eux; \
    for f in /etc/apt/sources.list /etc/apt/sources.list.d/ubuntu.sources; do \
        if [ -f "$f" ]; then \
            sed -i \
                -e 's|http://archive.ubuntu.com/ubuntu|https://mirrors.tuna.tsinghua.edu.cn/ubuntu|g' \
                -e 's|http://security.ubuntu.com/ubuntu|https://mirrors.tuna.tsinghua.edu.cn/ubuntu|g' \
                "$f"; \
        fi; \
    done; \
    apt-get update && apt-get install -y --no-install-recommends \
    python3 \
    python3-pip \
    python3-venv \
    libxml2-dev \
    libxslt1-dev \
    libmagic1 \
    libssl-dev \
    libjpeg-dev \
    zlib1g-dev \
    gcc \
    && rm -rf /var/lib/apt/lists/* \
    && ln -s /usr/bin/python3 /usr/bin/python \
    && python3 --version \
    && pip3 --version

# 创建非 root 用户（显式 UID/GID，与 k8s runAsUser 保持一致）
RUN set -eux; \
    getent group appgroup >/dev/null 2>&1 || groupadd -r -g 1000 appgroup 2>/dev/null || groupadd -r appgroup; \
    getent passwd appuser >/dev/null 2>&1 || useradd -r -g appgroup -u 1000 -m -s /usr/sbin/nologin appuser 2>/dev/null || useradd -r -g appgroup -m -s /usr/sbin/nologin appuser

# 只复制构建产物与 agent_skills（不含 .env / .env.docker）
COPY --from=builder /build/company-rag-bootstrap/target/*.jar app.jar
COPY agent_skills /app/agent_skills

# 安装 Python 依赖
RUN if [ -s /app/agent_skills/requirements.txt ]; then \
        echo "Installing Python dependencies from requirements.txt..."; \
        pip3 install --no-cache-dir \
            --break-system-packages \
            -i https://pypi.tuna.tsinghua.edu.cn/simple \
            -r /app/agent_skills/requirements.txt; \
    else \
        echo "No requirements.txt found or file is empty, skipping Python dependency installation"; \
    fi

# 预创建运行期目录并把 /app 整体交给非 root 用户：
# 容器以 appuser 运行，若 /app 属 root，则应用启动时创建任何子目录
# （下载目录、上传临时目录、挂载卷初始化）都会抛 AccessDeniedException 导致启动失败。
RUN mkdir -p /app/logs /app/data/uploads /app/downloads /app/uploads && \
    chown -R appuser:appgroup /app

# 技能目录收口为只读：技能脚本随镜像发版、运行期只读执行，进程不应有改写能力。
# 必须放在上面的 chown -R /app 之后，否则会被重新 chown 回 appuser 而失去保护。
# 属主 root + 0755 让以 appuser(1000) 运行的进程只能读与执行，无法植入或篡改脚本。
RUN chown -R root:root /app/agent_skills && \
    chmod -R a-w /app/agent_skills

# 环境变量（凭据全部由 compose env_file / k8s Secret 注入，不在镜像内写死）
ENV PYTHON_EXEC_PATH=/usr/bin/python
ENV SKILLS_PATH=/app/agent_skills
ENV SPRING_PROFILES_ACTIVE=prod

USER appuser

EXPOSE 8080
# 容器健康检查（已随 management.server.port=9081 迁移，设计 §3.2.1）
HEALTHCHECK --interval=15s --timeout=3s --start-period=30s --retries=5 \
  CMD wget -qO- http://localhost:9081/actuator/health/liveness >/dev/null 2>&1 || exit 1
ENTRYPOINT ["java", "-jar", "app.jar"]
