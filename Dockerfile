# 多阶段构建（设计 D7 / §4.3）：
#   阶段 1 builder：mvn package（复用 maven-settings.xml 阿里云镜像 + dependency:go-offline 依赖层缓存）
#   阶段 2 runtime：只留 JRE + jar + agent_skills，最终镜像不含任何 .env 密钥文件
# 已知代价：首次构建需在容器内下载全部依赖，明显变慢（用户已接受）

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
# 只下载依赖（不打包），缓存该层，避免每次改业务代码都重新拉依赖
RUN mvn -B -q dependency:go-offline
# 再复制全部源码打包
COPY . .
RUN mvn -B -q clean package -DskipTests

# ============================================
# 阶段 2：运行（保留原依赖安装与用户创建逻辑）
# ============================================
FROM docker.m.daocloud.io/library/eclipse-temurin:17-jre
WORKDIR /app

# 安装 Python 和系统依赖
RUN apt-get update && apt-get install -y --no-install-recommends \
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

# 创建日志目录并设置属主
RUN mkdir -p /app/logs && \
    chown appuser:appgroup app.jar && \
    chown -R appuser:appgroup /app/agent_skills && \
    chown -R appuser:appgroup /app/logs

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
