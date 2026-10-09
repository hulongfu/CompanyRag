# 上线就绪加固实现计划（Production Deploy Hardening）

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 修复 CompanyRag 的部署链断裂、密钥/弱口令防护缺口与可观测性告警链失真，使 compose 与 k8s 都能一键起并带真实的安全校验与告警。

**Architecture:** 按「拓扑 / 凭据」二分环境变量契约（`.env.example` 为唯一契约源）；新增 `ProductionConfigValidator` 在 `SpringApplication.run` 前做 prod fail-fast 校验；把 actuator 管理端口拆到 9081 并以白名单 `envsubst` 注入 DB 口令；Dockerfile 改多阶段构建；升级 `run-it.sh` 为 `--strict` 强制 RLS 验收关卡。

**Tech Stack:** Java 17、Spring Boot 3.4.4、Maven 多模块、Micrometer、Docker Compose、k8s、bash、PostgreSQL + PGVector、Redis。

**依据**：设计文档 `docs/superpowers/specs/2026-10-07-production-deploy-hardening-design.md`（v1.3，已批准）。

---

## 文件结构

| 作用 | 路径 | 类型 |
|---|---|---|
| prod fail-fast 校验器（新） | `company-rag-common/src/main/java/com/company/rag/common/config/ProductionConfigValidator.java` | 新建 |
| JWT 校验器（抽黑名单共享） | `company-rag-common/src/main/java/com/company/rag/common/config/JwtSecurityValidator.java` | 修改 |
| 校验器单测（新） | `company-rag-common/src/test/java/com/company/rag/common/config/ProductionConfigValidatorTest.java` | 新建 |
| 启动类（调用校验器，删内联逻辑） | `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/CompanyRagApplication.java` | 修改 |
| 主配置（管理端口 9081、删死配置、histogram） | `company-rag-bootstrap/src/main/resources/application.yml` | 修改 |
| dev 配置（URL 占位符、清 Redis 明文默认） | `company-rag-bootstrap/src/main/resources/application-dev.yml` | 修改 |
| test 配置（清 Redis 明文默认） | `company-rag-bootstrap/src/main/resources/application-test.yml` | 修改 |
| prod 配置（DB 用户、Redis 口令校验项依赖） | `company-rag-bootstrap/src/main/resources/application-prod.yml` | 只读依据 |
| 契约源（改 DB 用户、补超管口令） | `.env.example` | 修改 |
| 一键起 + 拓扑注入 + redis 密码 | `docker-compose.yml` | 修改 |
| 多阶段构建 | `Dockerfile` | 修改 |
| 构建上下文密钥屏蔽 | `.dockerignore` | 修改 |
| 抓取目标改 9081 | `prometheus.yml` | 修改 |
| 规则表达式修复 | `prometheus-rules.yml` | 修改 |
| 空接收器 + 通道注释 | `alertmanager.yml` | 修改 |
| 部署前预检脚本（新，设计 §1.2） | `scripts/preflight.sh` | 新建 |
| 指标自检脚本（新） | `scripts/check-alert-metrics.sh` | 新建 |
| RLS 回归关卡（容器名对齐 + `--strict`） | `scripts/run-it.sh` | 修改 |
| k8s 对齐 | `k8s/configmap.yaml`、`k8s/secret.yaml`、`k8s/deployment.yaml`、`k8s/redis.yaml`、`k8s/postgres.yaml`、`k8s/initdb-configmap.yaml`、`k8s/generate-secret.sh` | 修改 |
| DB 口令 envsubst 包装（新） | `sql/initdb/00-init.sh` | 新建 |

**依赖顺序**：Task 1-3（Java 校验器）独立，可先行；Task 4-9（配置/部署清单）互相独立；Task 10-12（可观测性）独立；Task 13（k8s）依赖前面各项的最终值；Task 14（验收）最后。

---

### Task 1: `ProductionConfigValidator` — prod fail-fast 校验器

**核心常量**：唯一 `PLACEHOLDER_MARKERS` 定义源（`contains`: `your-`、`your_`、`<`、`default_`；`startswith`: `sk-your-`）。弱口令黑名单此前在 `JwtSecurityValidator` 内，抽取到本类共享。

**用途：** 在 `SpringApplication.run` 之前执行；仅当 profile 含 `prod` 时启用；不注册为 Spring Bean（静态方法，避开容器未就绪问题）。

### Task 2: 单测 `ProductionConfigValidatorTest`

覆盖：正常（prod 全配置通过）、缺失（抛出）、弱口令（`company_rag_app123456`/`changeme` 抛出）、占位符四标记（含 `default_dashscope_api_key`）、dev 豁免。

### Task 3: 接入 `CompanyRagApplication.main()`

删除 `validateProductionEnvironment()` 的 `POSTGRES_PASSWORD`、`DASHSCOPE_API_KEY` 内联逻辑，改为调用静态入口 `ProductionConfigValidator.validate(profile, System::getProperty)`。

### Task 4: `.env.example` 契约源

`POSTGRES_USER` 改 `company_rag_app`；新增 `POSTGRES_SUPERUSER_PASSWORD` 占位；新增注释项 `POSTGRES_SUPERUSER`（非机密，`:-postgres` 默认）；给 8 个必需凭据项加 `# preflight:required` 标记；删除废弃的 `.env.docker.example`。

### Task 4b: `scripts/preflight.sh` 部署前预检

设计 §1.2 要求：必需 key 列表解析自 `.env.example`（不硬编码），占位符标记与 Java 侧逐字一致；退出码 1=有缺失/占位项。

### Task 5: `application.yml` / `application-dev.yml` / `application-test.yml`

- `application.yml`：`management.server.port: 9081`；删除 `:232-233` 的 `management.security` 死配置；`management.metrics.distribution` 为 `rag.llm.duration` 与 `rag.request.total` 开 `percentiles-histogram: true`。
- `application-dev.yml:3` URL 改占位符 `jdbc:postgresql://${POSTGRES_HOST:localhost}:${POSTGRES_PORT:5433}/${POSTGRES_DB:company_rag}`。
- `application-dev.yml:60`、`application-test.yml:44` 的 Redis 默认值清空为 `${REDIS_PASSWORD:}`。

### Task 6: `docker-compose.yml`

postgres：`POSTGRES_USER` 改用超管变量 `:${POSTGRES_SUPERUSER:-postgres}`、`POSTGRES_PASSWORD` 用超管 `:?`；挂载改 `sql/init.sql` 到 `/opt/rag/init.sql` + `sql/initdb/00-init.sh` 到 initdb.d（不挂整个 `./sql`）；redis 加 `--requirepass`；app：加 `env_file: .env` + 拓扑类 `environment:` + `expose: ["9081"]`；prometheus target 改 `app:9081`。

### Task 7: `Dockerfile` 多阶段构建 + `.dockerignore`

多阶段：builder（maven 镜像 + 先拷 pom 依赖层 + `dependency:go-offline` + `clean package -DskipTests`）；runtime 只留 JRE + jar + agent_skills，删 `:52` 的 `.env.docker` COPY，HEALTHCHECK 改 9081。`.dockerignore`：加密钥屏蔽 + `**/target/`。

### Task 8: `sql/initdb/00-init.sh`

生成本机 5433 一次性 SQL 的可复用包装：白名单 `envsubst '${RAG_DB_PASSWORD}'` + `test -n` 前置断言。**注意**：本节为「模板脚本」落地，本机一次性 SQL 的手动执行见 §6.1 验收第 5/6 项前置。

### Task 9: `prometheus.yml` / `prometheus-rules.yml` / `alertmanager.yml`

- `prometheus.yml:19` target 改 `app:9081`。
- 规则：NoTraffic 改 `absent(rag_requests_total) or increase(rag_requests_total[10m]) == 0`；CacheHitRate 统一 `rate()`（分母求和）；LLM/RAG P95 依赖 histogram（Task 5 已开）。
- `alertmanager.yml`：`route.receiver` 指向 `blackhole` 空接收器，注释改为「当前无有效通知渠道」。

### Task 10: `scripts/check-alert-metrics.sh`

从 `prometheus-rules.yml` 抽 `rag_*` 引用 → 剥 `_bucket/_count/_sum/_max`（**不剥 `_total`**）→ 与 `/actuator/prometheus` 的 `# TYPE` 家族名比对；非 200 退出码 2，存在未暴露指标退出码 3。

### Task 11: `scripts/run-it.sh`

容器名默认对齐 compose（`company-rag-postgres` / `company-rag-redis`）；新增 `--strict`：未检测到容器 / 租户 IT 未真实执行 → 非零退出。

### Task 12: k8s 对齐

`configmap.yaml` 补 `POSTGRES_DB`、`POSTGRES_USER`；`secret.yaml` 改占位 + 补 `REDIS_PASSWORD`；`deployment.yaml` 补 `REDIS_PASSWORD`、`containerPort: 9081`、探针 port→9081；`redis.yaml` 加 `--requirepass`；`postgres.yaml` 加 `RAG_DB_PASSWORD`；`initdb-configmap.yaml` 语法对齐 §4.6；`generate-secret.sh` 拒绝 `changeme`。

### Task 13: 验收（§6 的 10 项，窄命令）

按设计 §6 逐项运行，重点：第 2 项（指标自检 3 场景）、第 3 项（4 状态码实测前置）、第 5 项（run-it `--strict` 含反向验证）、第 8 项（同样本双向断言）、第 10 项（admin bcrypt 完整性 + 实际登录）。

---

### Task 1: 新增 `ProductionConfigValidator`

**Files:**
- Create: `company-rag-common/src/main/java/com/company/rag/common/config/ProductionConfigValidator.java`
- Test: `company-rag-common/src/test/java/com/company/rag/common/config/ProductionConfigValidatorTest.java`（Task 2）

- [ ] **Step 1: 编写完整实现类**

```java
package com.company.rag.common.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;

/**
 * 生产环境配置校验器。
 *
 * 调用形态：在 SpringApplication.run 之前由 CompanyRagApplication.main() 静态调用，
 * 因此不注册为 Spring Bean（容器尚不存在）。
 * 仅当激活 Profile 含 "prod" 时执行 fail-fast 校验；dev / test / 无 profile 全部跳过。
 *
 * 占位符判定口径的唯一语义源（两个实现必须逐字相同）：
 *   Java 侧见本类 constants；shell 侧见 scripts/preflight.sh（注释引用本处）。
 *   一致性由验收第 8 项用同一组样本值双向断言守住。
 */
public final class ProductionConfigValidator {

    private static final Logger log = LoggerFactory.getLogger(ProductionConfigValidator.class);

    /** 占位符标记集合（contains 类）。见设计 §2.2 —— 唯一定义源。 */
    private static final Set<String> CONTAINS_MARKERS = new HashSet<>(List.of(
            "your-", "your_", "<", "default_"
    ));
    /** 占位符标记集合（startswith 类）。 */
    private static final Set<String> STARTSWITH_MARKERS = new HashSet<>(List.of(
            "sk-your-"
    ));

    /** API Key 变量：prod 必需，仅需 !isPlaceholder。 */
    private static final List<String> API_KEY_VARS = List.of(
            "DASHSCOPE_API_KEY", "SILICONFLOW_API_KEY"
    );
    /** Redis 口令：prod 必需（服务端已强制 requirepass）。 */
    private static final String REDIS_PASSWORD_VAR = "REDIS_PASSWORD";
    /** DB 口令：prod 必需 + 再走弱口令黑名单。 */
    private static final String POSTGRES_PASSWORD_VAR = "POSTGRES_PASSWORD";
    /** JWT 口令：prod 必需 + 走 JwtSecurityValidator 的强度校验。 */
    private static final String JWT_SECRET_VAR = "JWT_SECRET";
    /** NOTES: GRAFANA 由 compose ${VAR:?} 拦截，产线无需在此校验。 */

    /** 数据库弱口令黑名单（真实生产值不得命中）。 */
    static final List<String> DB_WEAK_PASSWORDS = List.of(
            "company_rag_app123456", "changeme"
    );

    private ProductionConfigValidator() {
        // 工具类，禁止实例化
    }

    /** 生产 Profile 判定（与既有 resolveActiveProfile 语义一致：含 "prod" 即视为生产）。 */
    public static boolean isProd(String activeProfile) {
        return activeProfile != null && activeProfile.toLowerCase().contains("prod");
    }

    /**
     * 占位符判定 —— 唯一定义源，各处（含 preflight.sh）须与此逐字一致。
     * 空值 → 占位符；值命中任一标记 → 占位符。
     */
    public static boolean isPlaceholder(String value) {
        if (value == null || value.trim().isEmpty()) {
            return true;
        }
        String v = value.trim();
        for (String marker : STARTSWITH_MARKERS) {
            if (v.startsWith(marker)) {
                return true;
            }
        }
        for (String marker : CONTAINS_MARKERS) {
            if (v.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 校验入口。任一失败立即抛 IllegalStateException（fail-fast）。
     * 消息只允许含掩码，禁止打印原始口令/密钥（违反铁律 R5 / R9）。
     *
     * @param activeProfile 当前激活 profile（可空）
     * @param envLookup     环境变量取值函数（main() 传 System::getProperty）
     */
    public static void validate(String activeProfile, Function<String, String> envLookup) {
        if (!isProd(activeProfile)) {
            log.info("非生产 Profile（{}），跳过配置强校验", activeProfile);
            return;
        }
        log.info("生产 Profile 检测到，开始配置强校验...");

        for (String var : API_KEY_VARS) {
            String v = envLookup.apply(var);
            if (isPlaceholder(v)) {
                throw fail(var, "未配置或为占位符", "请通过环境变量注入真实的 API Key");
            }
            log.info("✓ {} 已配置", var);
        }

        String redisPwd = envLookup.apply(REDIS_PASSWORD_VAR);
        if (isPlaceholder(redisPwd)) {
            throw fail(REDIS_PASSWORD_VAR, "未配置或为占位符", "请通过环境变量注入 Redis 口令");
        }
        log.info("✓ {} 已配置", REDIS_PASSWORD_VAR);

        String dbPwd = envLookup.apply(POSTGRES_PASSWORD_VAR);
        if (isPlaceholder(dbPwd)) {
            throw fail(POSTGRES_PASSWORD_VAR, "未配置或为占位符", "请通过环境变量注入数据库口令");
        }
        String dbPwdTrim = dbPwd.trim();
        if (DB_WEAK_PASSWORDS.contains(dbPwdTrim)) {
            throw fail(POSTGRES_PASSWORD_VAR, "使用了弱口令", "请勿使用默认/示例数据库口令");
        }
        log.info("✓ {} 已配置", POSTGRES_PASSWORD_VAR);

        String jwtSecret = envLookup.apply(JWT_SECRET_VAR);
        if (isPlaceholder(jwtSecret)) {
            throw fail(JWT_SECRET_VAR, "未配置或为占位符", "openssl rand -base64 32");
        }
        validateJwtStrength(jwtSecret);

        log.info("生产配置强校验全部通过");
    }

    /** JWT 强度校验（Base64 + 解码后 ≥32 字节）。与 JwtSecurityValidator 保持一致。 */
    private static void validateJwtStrength(String secret) {
        String trim = secret.trim();
        if (JwtSecurityValidator.isWeakOrExampleKeyPublic(trim)) {
            throw fail(JWT_SECRET_VAR, "使用了弱密钥或示例密钥", "openssl rand -base64 32");
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(trim);
            if (decoded.length < 32) {
                throw fail(JWT_SECRET_VAR, "Base64 解码后长度不足 32 字节",
                        "openssl rand -base64 32 | tr -d '\\n'");
            }
        } catch (IllegalArgumentException e) {
            throw fail(JWT_SECRET_VAR, "不是有效的 Base64 编码", "openssl rand -base64 32 | tr -d '\\n'");
        }
        log.info("✓ {} 已配置且强度合格", JWT_SECRET_VAR);
    }

    private static IllegalStateException fail(String var, String reason, String hint) {
        return new IllegalStateException(
                "【安全警告】" + var + " " + reason + "。\n"
                        + "当前值（掩码）：" + mask(var) + "。\n"
                        + "处理：" + hint);
    }

    /** 脱敏：此处不持有原始值，仅用变量名提示。掩码统一输出变量名后的掩码占位。 */
    private static String mask(String var) {
        return var + "=***（已脱敏）";
    }
}
```

- [ ] **Step 2: 修改 `JwtSecurityValidator` 抽取黑名单共享方法**

`JwtSecurityValidator` 现有 `isWeakOrExampleKey` 与 `maskKey` 为 `private`。把 `isWeakOrExampleKey` 改为 `public static`，暴露给 `ProductionConfigValidator` 复用（消除两处重复，设计 §2.2）。

将：

```java
    private boolean isWeakOrExampleKey(String secret) {
```

改为（保持方法体不变）：

```java
    /** 弱/示例密钥判定（抽为 public static，供 ProductionConfigValidator 共享，消除两处重复）。 */
    public static boolean isWeakOrExampleKeyPublic(String secret) {
        return isWeakOrExampleKey(secret);
    }

    private static boolean isWeakOrExampleKey(String secret) {
```

并在现有 `isWeakOrExampleKey` 的弱密钥黑名单数组中追加 `"changeme"`：

```java
    private static boolean isWeakOrExampleKey(String secret) {
        // 常见弱密钥模式
        String[] weakPatterns = {
            "your_jwt_secret",
            "your_secret",
            "secret_key",
            "jwt_secret",
            "this-is-a-secret",
            "example",
            "test",
            "demo",
            "default",
            "changeme"
        };
```

（其余逻辑不变。）

- [ ] **Step 3: 编译单模块确认**

Run: `mvn -o -q -pl company-rag-common -am compile`
Expected: BUILD SUCCESS，无编译错误。

- [ ] **Step 4: Commit**

```bash
git add company-rag-common/src/main/java/com/company/rag/common/config/ProductionConfigValidator.java company-rag-common/src/main/java/com/company/rag/common/config/JwtSecurityValidator.java
git commit -m "feat(common): 新增 ProductionConfigValidator prod fail-fast 校验器"
```

---

### Task 2: `ProductionConfigValidatorTest` 单元测试

**Files:**
- Create: `company-rag-common/src/test/java/com/company/rag/common/config/ProductionConfigValidatorTest.java`

- [ ] **Step 1: 编写测试类（正常 / 缺失 / 弱口令 / 占位符四标记 / dev 豁免）**

```java
package com.company.rag.common.config;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

/**
 * ProductionConfigValidator 单测。
 * 覆盖：正常通过、prod 缺失抛错、弱口令抛错、占位符四标记、dev 豁免。
 * 仅验证静态逻辑，不加载 Spring 容器。
 */
public class ProductionConfigValidatorTest {

    private Map<String, String> env = new HashMap<>();

    private void putAll(String... kv) {
        for (int i = 0; i + 1 < kv.length; i += 2) {
            env.put(kv[i], kv[i + 1]);
        }
    }

    private Function<String, String> lookup() {
        return env::get;
    }

    private static final String STRONG_JWT =
            "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="; // 32 字节强随机，不含占位标记
    private static final String STRONG_DB_PWD = "s3cr3t-ish-not-placeholder-99221!";
    private static final String STRONG_REDIS = "redis-str0ng-99331!";
    private static final String STRONG_KEY = "sk-live-abc1234567890XYZ";

    @Test
    public void prodFullConfig_passes() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD,
            "JWT_SECRET", STRONG_JWT
        );
        // 正常场景不应抛异常
        ProductionConfigValidator.validate("prod", lookup());
    }

    @Test
    public void prodMissingJwt_throws() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        assertTrue(ex.getMessage().contains("JWT_SECRET"));
    }

    @Test
    public void prodMissingDbPassword_throws() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "JWT_SECRET", STRONG_JWT
        );
        assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
    }

    @Test
    public void prodPlaceholderDefaultDashscope_throws() {
        // default_dashscope_api_key 是 application-prod.yml:22 的真实 yml 默认值 —— 最易漏的哨兵
        putAll(
            "DASHSCOPE_API_KEY", "default_dashscope_api_key",
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD,
            "JWT_SECRET", STRONG_JWT
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        assertTrue(ex.getMessage().contains("DASHSCOPE_API_KEY"));
    }

    @Test
    public void prodWeakDbPassword_throws() {
        // input 值 company_rag_app123456 是设计 §2.3 明确要求拦截的弱口令
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", "company_rag_app123456",
            "JWT_SECRET", STRONG_JWT
        );
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
        assertTrue(ex.getMessage().contains("POSTGRES_PASSWORD"));
    }

    @Test
    public void prodWeakJwtChangeme_throws() {
        putAll(
            "DASHSCOPE_API_KEY", STRONG_KEY,
            "SILICONFLOW_API_KEY", STRONG_KEY,
            "REDIS_PASSWORD", STRONG_REDIS,
            "POSTGRES_PASSWORD", STRONG_DB_PWD,
            "JWT_SECRET", "Y2hhbmdlbWU=" // base64("changeme")
        );
        assertThrows(IllegalStateException.class,
                () -> ProductionConfigValidator.validate("prod", lookup()));
    }

    @Test
    public void devMissingConfig_doesNotThrow() {
        // dev 豁免：缺 key 也不应抛
        putAll("SPRING_PROFILES_ACTIVE", "dev");
        ProductionConfigValidator.validate("dev", lookup());
    }

    @Test
    public void noProfile_doesNotThrow() {
        ProductionConfigValidator.validate(null, lookup());
    }

    // ---- 占位符判定（同样本双向断言的一半：Java 侧）----
    @Test
    public void isPlaceholder_coversAllMarkers() {
        assertTrue(ProductionConfigValidator.isPlaceholder("your_dashscope_api_key_here"));   // your_
        assertTrue(ProductionConfigValidator.isPlaceholder("sk-your-dashscope-api-key"));     // sk-your-
        assertTrue(ProductionConfigValidator.isPlaceholder("default_dashscope_api_key"));     // default_
        assertTrue(ProductionConfigValidator.isPlaceholder("<your_strong_database_password_here>")); // <
        assertTrue(ProductionConfigValidator.isPlaceholder(""));
        assertTrue(ProductionConfigValidator.isPlaceholder(null));
        assertFalse(ProductionConfigValidator.isPlaceholder(STRONG_DB_PWD));
    }
}
```

- [ ] **Step 2: 运行该测试类（最窄）**

Run: `mvn -o -q -pl company-rag-common -Dtest=ProductionConfigValidatorTest test`
Expected: 全部测试 PASS（红色无——本类为白盒静态单测，Task 1 已实现，属寄存器式验证而非 TDD 红灯）。

- [ ] **Step 3: Commit**

```bash
git add company-rag-common/src/test/java/com/company/rag/common/config/ProductionConfigValidatorTest.java
git commit -m "test(common): ProductionConfigValidator 单测覆盖正常/缺失/弱口令/占位符/dev豁免"
```

---

### Task 3: 接入 `CompanyRagApplication.main()`

**Files:**
- Modify: `company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/CompanyRagApplication.java:57-106`（`validateProductionEnvironment()`）与 `:48`（调用点）

- [ ] **Step 1: 改写校验方法为委托调用**

将 `CompanyRagApplication.java:57-106` 的整个 `validateProductionEnvironment()` 方法体替换为：

```java
    /**
     * 生产环境安全检查（委托给 ProductionConfigValidator，见 company-rag-common/config）。
     * 保持调用时机不变：在 SpringApplication.run 之前执行，可覆盖 java -jar 路径。
     */
    private static void validateProductionEnvironment() {
        log.info("开始生产环境安全检查...");
        ProductionConfigValidator.validate(resolveActiveProfile(), System::getProperty);
        log.info("生产环境安全检查完成");
    }
```

并在文件顶部 import：

```java
import com.company.rag.common.config.ProductionConfigValidator;
```

- [ ] **Step 2: 确认删除的旧逻辑不再有残留引用**

确认 `CompanyRagApplication.java` 中不再引用 `your_strong_database_password_here`、`your_dashscope_api_key_here`、`company_rag_app123456` 等字符串（这些已收编进 `ProductionConfigValidator` / `JwtSecurityValidator`）。

Run: `grep -n "your_dashscope\|your_strong_database\|company_rag_app123456" company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/CompanyRagApplication.java`
Expected: 无输出（已删除）。

- [ ] **Step 3: 编译 bootstrap（联动 common）**

Run: `mvn -o -q -pl company-rag-bootstrap -am -DskipTests compile`
Expected: BUILD SUCCESS。

- [ ] **Step 4: Commit**

```bash
git add company-rag-bootstrap/src/main/java/com/company/rag/bootstrap/CompanyRagApplication.java
git commit -m "refactor(bootstrap): 启动校验委托 ProductionConfigValidator，删除内联重复逻辑"
```

---

### Task 4: `.env.example` 契约源更新

**Files:**
- Modify: `.env.example:10-16`（数据库段）

- [ ] **Step 1: 更新数据库段**

将 `.env.example:10-16`：

```yaml
# 数据库配置
POSTGRES_HOST=localhost
POSTGRES_PORT=5433
POSTGRES_DB=company_rag
POSTGRES_USER=company_rag_user
POSTGRES_PASSWORD=your-secure-postgres-password
```

改为：

```yaml
# 数据库配置
# ⚠️ 以下是「拓扑类」变量：仅本机开发用。容器内 / k8s 由部署清单写死覆盖，勿依赖此值。
POSTGRES_HOST=localhost
POSTGRES_PORT=5433
POSTGRES_DB=company_rag
POSTGRES_USER=company_rag_app
POSTGRES_PASSWORD=your-secure-postgres-password
# 非机密、恒为 postgres：compose 已有默认值 ${POSTGRES_SUPERUSER:-postgres}，仅当命名不同时需要显式覆盖
# POSTGRES_SUPERUSER=postgres
# 仅 postgres 容器初始化消费（compose ${VAR:?} 强制必填；k8s 从 Secret 取）
POSTGRES_SUPERUSER_PASSWORD=<部署时填写>
```

- [ ] **Step 2: 删除废弃的 `.env.docker.example`（契约源统一到根 `.env`）**

`company-rag-bootstrap/.env.docker.example` 为 git 跟踪文件（实为 `POSTGRES_PORT=5432`、KEY==VALUE 模板，设计 §1.4 判定作废）。废弃它的方式：删除文件本身使其不再被新克隆污染。

Run:
```bash
git rm company-rag-bootstrap/.env.docker.example
```
Expected: 该文件从索引移除；`git ls-files | grep -i env.docker` 无该文件。
（`.env.docker` 本机文件已在 `.gitignore:25`，无需处理，且其内容为历史旧契约，不再被 builder 引用。）

- [ ] **Step 3: 给必需凭据项加 `preflight:required` 标记（供 §1.2 预检脚本解析）**

设计 §1.2 要求 `scripts/preflight.sh` 的必需 key 列表**从 `.env.example` 解析得出**、脚本内不硬编码清单（避免两处漂移）。需要一个可解析的标记机制：在必需项那一行**上方**加注释 `# preflight:required`。

给以下 8 项各加一行 `# preflight:required`（其余项不加，含可空的 SMTP 四项与 `POSTGRES_SUPERUSER`）：
`DASHSCOPE_API_KEY`、`SILICONFLOW_API_KEY`、`JWT_SECRET`、`POSTGRES_USER`、`POSTGRES_PASSWORD`、`POSTGRES_SUPERUSER_PASSWORD`、`REDIS_PASSWORD`、`GRAFANA_ADMIN_PASSWORD`。

示例（`DASHSCOPE_API_KEY` 处）：

```yaml
# DashScope API 配置（通义千问）
# preflight:required
DASHSCOPE_API_KEY=sk-your-dashscope-api-key
```

注意：`.env.example` 自身的示例值本就是占位符（`sk-your-...`、`<...>`），这是模板应有的形态 —— 预检脚本针对的是**用户真实的 `.env`**，不是模板。

- [ ] **Step 4: Commit**

```bash
git add .env.example
git commit -m "chore(env): 契约源 DB 用户统一 company_rag_app，补超管口令与 preflight 必需项标记；废弃 .env.docker.example"
```

---

### Task 4b: `scripts/preflight.sh` 部署前预检

**Files:**
- Create: `scripts/preflight.sh`

**为什么是本计划的独立任务**：设计 §1.2 与 §6 第 8 项都要求该脚本存在（占位符判定的 shell 侧实现、与 Java 侧同样本双向断言）。缺少它，Task 13 第 8 项无法执行。

- [ ] **Step 1: 创建脚本**

```bash
#!/usr/bin/env bash
# ================================================
# 部署前配置预检（设计 §1.2）
#
# 只校验「凭据 / 开关类」必需项：值非空且不命中占位符标记。
# 必需 key 列表从 .env.example 解析（标记行 `# preflight:required`），
# 脚本内不硬编码清单，避免与契约源两处漂移。
#
# 占位符标记集合的唯一定义源是 Java 侧
#   company-rag-common/src/main/java/com/company/rag/common/config/ProductionConfigValidator.java
# （设计 §2.2）。shell 与 Java 无法共享代码，故本脚本必须与其逐字相同，
# 由验收第 8 项用同一组样本值双向断言守住漂移。
#
# 用法：scripts/preflight.sh [ENV_FILE]   默认 .env
# 退出码：0 通过；1 存在缺失/占位项（或 env 文件不存在）
# 输出：只打印变量名，禁止打印变量值（铁律 R5/R9）
# ================================================
set -uo pipefail

ENV_FILE="${1:-.env}"
TEMPLATE="${PREFLIGHT_TEMPLATE:-.env.example}"

[ -f "$ENV_FILE" ] || { echo "[preflight] 错误：找不到环境文件 $ENV_FILE" >&2; exit 1; }
[ -f "$TEMPLATE" ] || { echo "[preflight] 错误：找不到契约模板 $TEMPLATE" >&2; exit 1; }

# ---- 占位符标记（定义源：ProductionConfigValidator，须逐字一致）----
PLACEHOLDER_CONTAINS=("your-" "your_" "<" "default_")
PLACEHOLDER_STARTSWITH=("sk-your-")

is_placeholder() {
  local v="$1"
  # 全空白视为空
  [ -z "${v//[[:space:]]/}" ] && return 0
  local m
  for m in "${PLACEHOLDER_STARTSWITH[@]}"; do
    [[ "$v" == "$m"* ]] && return 0
  done
  for m in "${PLACEHOLDER_CONTAINS[@]}"; do
    [[ "$v" == *"$m"* ]] && return 0
  done
  return 1
}

# ---- 从契约模板解析必需 key：标记行之后的第一个 KEY=VALUE ----
mapfile -t REQUIRED_KEYS < <(awk '
  /^[[:space:]]*#[[:space:]]*preflight:required/ { flag = 1; next }
  /^[[:space:]]*#/     { next }
  /^[[:space:]]*$/     { next }
  {
    if (flag) {
      eq = index($0, "=")
      if (eq > 1) print substr($0, 1, eq - 1)
      flag = 0
    }
  }
' "$TEMPLATE")

[ "${#REQUIRED_KEYS[@]}" -gt 0 ] || {
  echo "[preflight] 错误：$TEMPLATE 中未解析到任何 preflight:required 标记" >&2
  exit 1
}

# ---- 读取 .env 中某 key 的值（取最后一次出现；剥 CR、首尾空格、成对引号）----
get_value() {
  local key="$1" raw
  raw=$(grep -E "^[[:space:]]*${key}[[:space:]]*=" "$ENV_FILE" | tail -n 1)
  raw="${raw#*=}"
  raw="${raw%$'\r'}"
  # 去首尾空白
  raw="${raw#"${raw%%[![:space:]]*}"}"
  raw="${raw%"${raw##*[![:space:]]}"}"
  # 去成对引号
  [[ "$raw" == \"*\" ]] && raw="${raw:1:${#raw}-2}"
  [[ "$raw" == \'*\' ]] && raw="${raw:1:${#raw}-2}"
  printf '%s' "$raw"
}

fail_count=0
for key in "${REQUIRED_KEYS[@]}"; do
  value=$(get_value "$key")
  if is_placeholder "$value"; then
    echo "[preflight] ✗ ${key} 缺失或为占位符（值已按安全规范省略）" >&2
    fail_count=$((fail_count + 1))
  fi
done

if [ "$fail_count" -gt 0 ]; then
  echo "[preflight] 共 ${fail_count} 项未通过；请编辑 $ENV_FILE 填入真实值后重试" >&2
  exit 1
fi

echo "[preflight] 通过：${#REQUIRED_KEYS[@]} 个必需项均已配置"
exit 0
```

- [ ] **Step 2: 语法与可执行位**

Run: `bash -n scripts/preflight.sh && git update-index --chmod=+x scripts/preflight.sh`
Expected: `bash -n` 无输出（语法通过）。

- [ ] **Step 3: 用临时 env 文件跑正反用例（不依赖 Docker）**

```bash
# 反例：用模板本身当 env（全是占位符）→ 必须非零退出
cp .env.example /tmp/pref-bad.env && bash scripts/preflight.sh /tmp/pref-bad.env; echo "exit=$?"
# 期望 exit=1，且输出逐项列出 DASHSCOPE_API_KEY 等变量名、不含任何值

# 正例：构造全强值 env → 必须 0 退出
cat > /tmp/pref-ok.env <<'EOF'
DASHSCOPE_API_KEY=sk-live-9f3a1c7b2e5d4a6f
SILICONFLOW_API_KEY=sk-live-7c2b5e8d1a4f6b3c
JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=
POSTGRES_USER=company_rag_app
POSTGRES_PASSWORD=Kx9mT2vLp7Qw4Zr8Yb3Nc6Hj
POSTGRES_SUPERUSER_PASSWORD=Gt5Rk8Pw2Zm9Xc4Vb7Nq
REDIS_PASSWORD=Vn3Jm6Qw8Zt2Kx5Rc9Lp4Hb7
GRAFANA_ADMIN_PASSWORD=Tz7Yk2Wq9Pm4Xc8Vb3Nc6Hj5
EOF
bash scripts/preflight.sh /tmp/pref-ok.env; echo "exit=$?"
# 期望 exit=0，输出「通过：8 个必需项均已配置」
rm -f /tmp/pref-bad.env /tmp/pref-ok.env
```

- [ ] **Step 4: Commit**

```bash
git add scripts/preflight.sh
git commit -m "feat(scripts): 新增部署前预检脚本，必需项清单解析自 .env.example"
```

---

### Task 5: `application.yml` / `application-dev.yml` / `application-test.yml`

**Files:**
- Modify: `company-rag-bootstrap/src/main/resources/application.yml:207-234`
- Modify: `company-rag-bootstrap/src/main/resources/application-dev.yml:1-4` 与 `:58-60`
- Modify: `company-rag-bootstrap/src/main/resources/application-test.yml:40-44`

- [ ] **Step 1: `application.yml` — 拆分管理端口 9081、删死配置、开 histogram**

将 `application.yml:208-233` 的 management 段改为：

```yaml
management:
  # 独立管理端口：所有 actuator 端点（含 liveness/readiness 探针）迁至 9081，
  # 只经 compose expose / k8s containerPort 对内，不对宿主机发布（设计 §3.2/§3.2.1）
  server:
    port: 9081
  # 启用 Micrometer Tracing，将 traceId/spanId 自动写入日志 MDC
  tracing:
    enabled: true
  endpoints:
    web:
      exposure:
        include: health,info,prometheus
      base-path: /actuator
    # 禁用敏感端点
    jmx:
      exposure:
        exclude: "*"
  endpoint:
    health:
      # 启用 k8s 存活/就绪探针端点（/actuator/health/liveness 与 /actuator/health/readiness）
      probes:
        enabled: true
      show-details: when-authorized
      show-components: when-authorized
  metrics:
    tags:
      application: ${spring.application.name}
    # 为 P95 告警所需 Timer 开启百分位直方图，使 *_bucket 序列真实存在（设计 §3.3 根因 1）
    distribution:
      percentiles-histogram:
        rag.llm.duration: true
        rag.request.total: true
  # ⚠️ 原 management.security.enabled 为 Spring Boot 2.x 遗留死配置，
  #   3.4 下不绑定任何 @ConfigurationProperties，属"账面配置" —— 已删除（设计 §3.2.2）
```

**说明**：`management.server.port` 使全部 `/actuator/**` 跨到 9081，主服务 8080 不再暴露任何 actuator 端点。此为设计 §3.2 的前提，由验收第 3 项先行实测。

- [ ] **Step 2: `application-dev.yml` — URL 占位符**

将 `application-dev.yml:3`：

```yaml
    url: jdbc:postgresql://localhost:5433/company_rag
```

改为：

```yaml
    url: jdbc:postgresql://${POSTGRES_HOST:localhost}:${POSTGRES_PORT:5433}/${POSTGRES_DB:company_rag}
```

（保留 5433 作默认值，对齐 `application.yml:35`，使 `.env` 缺失时本机仍能起。）

- [ ] **Step 3: `application-dev.yml`、`application-test.yml` — 清空 Redis 明文默认值**

将 `application-dev.yml:60` 与 `application-test.yml:44`：

```yaml
      password: ${REDIS_PASSWORD:[REDACTED-REDIS-PASSWORD]}
```

改为：

```yaml
      password: ${REDIS_PASSWORD:}
```

（真实口令只留 `.env`，止血设计 §2.3。注意：这两行的值是仓库里被跟踪的历史凭据，清空默认只止血，不撤销历史泄露，登记于 §2.4。）

- [ ] **Step 4: 编译 bootstrap 配置无误**

Run: `mvn -o -q -pl company-rag-bootstrap -am -DskipTests compile`
Expected: BUILD SUCCESS（配置文件改动不影响编译，此处确认无占位符语法破坏）。

- [ ] **Step 5: Commit**

```bash
git add company-rag-bootstrap/src/main/resources/application.yml company-rag-bootstrap/src/main/resources/application-dev.yml company-rag-bootstrap/src/main/resources/application-test.yml
git commit -m "config(bootstrap): 管理端口拆分 9081、删 management.security 死配置、开 histogram、dev/test 清明文默认"
```

---

### Task 6: `docker-compose.yml`

**Files:**
- Modify: `docker-compose.yml:7-20`（postgres）、`:22-33`（redis）、`:35-58`（app）、`:60-68`（prometheus）

- [ ] **Step 1: postgres 服务 — 超管变量 + 逐文件挂载**

将 `docker-compose.yml:7-20`：

```yaml
    environment:
      POSTGRES_DB: company_rag
      POSTGRES_USER: ${POSTGRES_USER:-company_rag_user}
      POSTGRES_PASSWORD: ${POSTGRES_PASSWORD:-}
    ports:
      - "5432:5432"
    volumes:
      - pgdata:/var/lib/postgresql/data
      - ./sql/init.sql:/docker-entrypoint-initdb.d/init.sql
```

改为：

```yaml
    environment:
      POSTGRES_DB: company_rag
      # 超管语义（设计 §1.3）：仅 postgres 容器初始化消费，应用不读
      POSTGRES_USER: ${POSTGRES_SUPERUSER:-postgres}
      POSTGRES_PASSWORD: ${POSTGRES_SUPERUSER_PASSWORD:?POSTGRES_SUPERUSER_PASSWORD is required}
      # 应用用户口令中转名（脱离 POSTGRES_* 命名空间，供 00-init.sh 读取；取值链见设计 §4.6）
      RAG_DB_PASSWORD: ${POSTGRES_PASSWORD:?POSTGRES_PASSWORD is required}
    ports:
      - "5432:5432"
    volumes:
      - pgdata:/var/lib/postgresql/data
      # 模板挂到 initdb 目录之外，避免被字母序自动执行（设计 §4.6.1）
      - ./sql/init.sql:/opt/rag/init.sql:ro
      - ./sql/initdb/00-init.sh:/docker-entrypoint-initdb.d/00-init.sh:ro
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U ${POSTGRES_SUPERUSER:-postgres}"]
      interval: 5s
      timeout: 5s
      retries: 5
```

- [ ] **Step 2: redis 服务 — 强制密码**

将 `docker-compose.yml:22-33` 改为：

```yaml
  redis:
    image: redis:7-alpine
    container_name: company-rag-redis
    ports:
      - "6379:6379"
    volumes:
      - redisdata:/data
    command: ["redis-server", "--requirepass", "${REDIS_PASSWORD:?REDIS_PASSWORD is required}"]
    healthcheck:
      test: ["CMD-SHELL", "redis-cli -a \"$REDIS_PASSWORD\" ping | grep PONG"]
      interval: 5s
      timeout: 3s
      retries: 5
```

- [ ] **Step 3: app 服务 — env_file + 拓扑类 + expose 9081**

将 `docker-compose.yml:35-58` 改为：

```yaml
  app:
    build: .
    container_name: company-rag-app
    # 凭据/开关类：唯一契约源（设计 §1.2）
    env_file: .env
    # 拓扑类：容器内网固定值，服务级 environment 优先级高于 env_file，写死覆盖（设计 §4.4）
    environment:
      SPRING_PROFILES_ACTIVE: prod
      POSTGRES_HOST: postgres
      POSTGRES_PORT: "5432"
      REDIS_HOST: redis
      REDIS_PORT: "6379"
    ports:
      - "8080:8080"
    # 9081 仅供 prometheus 内部抓取，不对外发布（设计 §3.2 / §3.2.1）
    expose:
      - "9081"
    healthcheck:
      # 探针路径已随 management.server.port=9081 迁到 9081（设计 §3.2.1）
      test: ["CMD-SHELL", "wget -qO- http://localhost:9081/actuator/health/liveness >/dev/null 2>&1 || exit 1"]
      interval: 15s
      timeout: 3s
      start_period: 30s
      retries: 5
    depends_on:
      postgres:
        condition: service_healthy
      redis:
        condition: service_healthy
    volumes:
      - uploads:/app/uploads
```

- [ ] **Step 4: prometheus 抓取目标改 9081**

将 `prometheus.yml:19` 的 `targets: ['app:8080']` 改为 `targets: ['app:9081']`（此处改的是 `docker-compose.yml` 挂载的 `prometheus.yml` 文件，见 Task 9 一并确认）。

此步骤同时改 `prometheus.yml` 文件内容：

`prometheus.yml`（独立文件，Task 9 Step 1 覆盖）无需在此 commit，统一在 Task 9 处理。本 Step 只在 compose 内确认 `prometheus` 服务挂载无误。

- [ ] **Step 5: 校验 compose 语法**

Run: `docker compose config --quiet`
Expected: 无输出（语法通过）。若本机无 Docker，则跳过并以"未执行，需在部署机验证"记录，不伪造通过。

- [ ] **Step 6: Commit**

```bash
git add docker-compose.yml
git commit -m "feat(compose): 一键起拓扑/凭据二分注入、redis 强制密码、DB 口令 envsubst、9081 expose"
```

---

### Task 7: `Dockerfile` 多阶段构建 + `.dockerignore` 密钥屏蔽

**Files:**
- Modify: `Dockerfile`
- Modify: `.dockerignore`

- [ ] **Step 1: 重写 `Dockerfile` 为多阶段构建**

重写 `Dockerfile` 全部内容：

```dockerfile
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
```

**注意：必须删除了原 `:52` 的 `COPY company-rag-bootstrap/.env.docker /app/.env` 行**（上方新内容已不含该行，对应设计 §4.3 / §1.4）。

- [ ] **Step 2: `.dockerignore` 加密钥屏蔽 + `**/target/`**

在 `.dockerignore` 的「# 其他」段前追加密钥屏蔽段，并把 `target/` 改为 `**/target/`：

将 `.dockerignore:12-13`：

```
# Maven
target/
*.log
```

改为：

```
# Maven（**/ 覆盖各模块 target/，根级 target/ 按 Docker 规范不匹配子目录）
**/target/
*.log
```

并在「# 其他」段之前新增：

```
# 密钥文件（Docker 只读 .dockerignore，不读 .gitignore —— 必须在此显式屏蔽，设计 §4.3 / F15）
.env
.env.*
!.env.example
**/.env
**/.env.*
!**/.env.example
*.backup
```

- [ ] **Step 3: 校验 `.dockerignore` 生效（可离线）**

Run: `grep -nE "^\*\*/target/|^\.env|^!\.env.example|^\*\*/\.env" .dockerignore`
Expected: 命中上述新增条目（证明已写入）。

Docker 实际构建验证（需 Docker）：`docker build -f Dockerfile -t company-rag:hardening .` 后检查 builder 层与最终镜像不含 `.env`（见验收 Task 13 第 9 项）。此处仅做文件级确认，不伪造构建结果。

- [ ] **Step 4: Commit**

```bash
git add Dockerfile .dockerignore
git commit -m "build(docker): 多阶段构建、删除 .env.docker COPY、.dockerignore 加密钥屏蔽与 **/target/"
```

---

### Task 8: `sql/initdb/00-init.sh`

**Files:**
- Create: `sql/initdb/00-init.sh`

- [ ] **Step 1: 编写 envsubst 白名单包装脚本**

```bash
#!/usr/bin/env bash
# ================================================
# 数据库初始化包装（docker-entrypoint-initdb.d/00-init.sh）
#
# 官方镜像以超级用户执行本目录内 .sh，本脚本负责把 /opt/rag/init.sql 模板
# 中的 ${RAG_DB_PASSWORD} 占位符渲染成真实口令后执行。
#
# ⚠️ 必须使用白名单形式 envsubst '${RAG_DB_PASSWORD}'，禁止裸 envsubst：
#   init.sql 内含大量 $ 文本（admin 的 bcrypt 哈希 $2a$10$...、DO $$ ... $$ 块），
#   裸 envsubst 会把它们静默替换为空（实测：哈希被截成 $2a$10），导致 admin
#   永久无法登录且 SQL 无任何报错 —— 这是最常见的"账面成功"形态（设计 §4.6）。
# ================================================
set -euo pipefail

# 前置断言：口令缺失/为空时显式失败，避免静默建出空口令用户
test -n "${RAG_DB_PASSWORD:-}" || {
  echo "[00-init] 错误：环境变量 RAG_DB_PASSWORD 未设置或为空，终止初始化" >&2
  exit 1
}

SRC=/opt/rag/init.sql
TMP=/tmp/rag-init.sql

echo "[00-init] 渲染 ${SRC} -> ${TMP}（白名单 envsubst，仅替换 RAG_DB_PASSWORD）..."
envsubst '${RAG_DB_PASSWORD}' < "${SRC}" > "${TMP}" || {
  echo "[00-init] 错误：envsubst 渲染失败" >&2
  exit 1
}

echo "[00-init] 以超级用户执行初始化脚本..."
psql -v ON_ERROR_STOP=1 -U postgres -d company_rag -f "${TMP}"
rm -f "${TMP}"
echo "[00-init] 数据库初始化完成"
```

- [ ] **Step 2: 确保可执行位**

Run: `git update-index --chmod=+x sql/initdb/00-init.sh`（或 `chmod +x` 后 add）
Expected: 文件以可执行位提交。

- [ ] **Step 3: Commit**

```bash
git add sql/initdb/00-init.sh
git commit -m "feat(sql): initdb 白名单 envsubst 包装，防 bcrypt 哈希被裸 envsubst 截断"
```

---

### Task 9: `prometheus.yml` / `prometheus-rules.yml` / `alertmanager.yml`

**Files:**
- Modify: `prometheus.yml:19`
- Modify: `prometheus-rules.yml`
- Modify: `alertmanager.yml`

- [ ] **Step 1: `prometheus.yml` 抓取目标改 9081**

将 `prometheus.yml` 的：

```yaml
      - targets: ['app:8080']
```

改为：

```yaml
      - targets: ['app:9081']
```

- [ ] **Step 2: `prometheus-rules.yml` 修 NoTraffic 与 CacheHitRate**

将 `prometheus-rules.yml:23-27` 的 `CompanyRagNoTraffic` 规则 `expr`：

```yaml
        expr: absent(rag_requests_total) or max_over_time(rag_requests_total[10m]) == 0
```

改为（Counter 用 increase 看区间增量，不再对累计值取 max_over_time，设计 §3.3 根因 2）：

```yaml
        expr: absent(rag_requests_total) or increase(rag_requests_total[10m]) == 0
```

并将 `prometheus-rules.yml:69-81` 的 `CompanyRagCacheHitRateLow` 规则改为统一 rate 口径（设计 §3.3 根因 3，分母为零时为 NaN 不触发告警，符合"无流量不报缓存命中率低"）：

```yaml
      - alert: CompanyRagCacheHitRateLow
        expr: sum(rate(rag_cache_misses_total[5m])) / (sum(rate(rag_cache_hits_total[5m])) + sum(rate(rag_cache_misses_total[5m]))) > 0.8
        for: 10m
        labels:
          severity: warning
          app: company-rag
        annotations:
          summary: "RAG 缓存命中率过低"
          description: "最近 5 分钟缓存未命中率 {{ $value | humanizePercentage }}，缓存策略可能失效。"
```

同时把 `prometheus-rules.yml` 顶部注释里的「通知渠道为占位」调整为引用新 `blackhole` 接收器（措辞，非行为）。

- [ ] **Step 3: `alertmanager.yml` — 显式空接收器**

将 `alertmanager.yml:83-91` 末尾的 `receivers:` 段改为：

```yaml
receivers:
  # 显式空接收器：当前无有效通知渠道（163 SMTP 仅 PLAIN，Alertmanager 底层 Go net/smtp
  # 只支持 LOGIN/CRAM-MD5，实测 AUTH LOGIN 502）。告警目前仅在 Alertmanager UI 可见。
  # 真实发信（换支持 LOGIN 的 SMTP 或接 webhook）单独立项（设计 §5）。
  - name: 'blackhole'
```

并将 `alertmanager.yml:57-62` 的 `route.receiver` 由 `'default'` 改为：

```yaml
  receiver: 'blackhole'
```

并删除原 `email_configs` 段（其引用的 `${SMTP_TO}` 属占位）与文件顶部「文档化占位，不实际发送」注释强化为「当前无有效通知渠道」。

- [ ] **Step 4: 语法自检（YAML 缩进）**

Run: 用 `python -c "import yaml,sys; yaml.safe_load(open('alertmanager.yml')); yaml.safe_load(open('prometheus-rules.yml')); yaml.safe_load(open('prometheus.yml')); print('yaml ok')"`
Expected: `yaml ok`（三个文件 YAML 均合法）。

- [ ] **Step 5: Commit**

```bash
git add prometheus.yml prometheus-rules.yml alertmanager.yml
git commit -m "fix(observability): prometheus 抓取迁 9081、修 NoTraffic/CacheHitRate 表达式、告警改空接收器"
```

---

### Task 10: `scripts/check-alert-metrics.sh`

**Files:**
- Create: `scripts/check-alert-metrics.sh`

- [ ] **Step 1: 编写脚本**

```bash
#!/usr/bin/env bash
# ================================================
# 指标名自检脚本（设计 §3.4）
#
# 从 prometheus-rules.yml 抽取所有 rag_* 指标引用，与 /actuator/prometheus
# 输出的 # TYPE 家族名集合比对，凡「规则引用但端点未暴露」→ 打印差异并以非零码退出。
#
# 退出码：
#   0 = 全部规则引用指标均存在
#   2 = 抓取失败（端点不可达 / 需鉴权）
#   3 = 存在未暴露的指标
#
# 用法：scripts/check-alert-metrics.sh [BASE_URL]
#   默认 BASE_URL=http://localhost:9081/actuator/prometheus
# ================================================
set -uo pipefail

BASE_URL="${1:-http://localhost:9081/actuator/prometheus}"
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RULES="$ROOT_DIR/prometheus-rules.yml"

command -v curl >/dev/null 2>&1 || { echo "缺少 curl" >&2; exit 2; }

# ---- 1) 抓取指标端点 ----
code=$(curl -s -o /tmp/rag-metrics.txt -w '%{http_code}' "$BASE_URL")
if [ "$code" != "200" ]; then
  echo "[check-alert] 抓取失败：HTTP $code @ $BASE_URL（端点不可达或需鉴权）" >&2
  exit 2
fi

# ---- 2) 从端点提取 # TYPE 家族名 ----
# 形如 "# TYPE rag_llm_duration_seconds summary" -> rag_llm_duration_seconds
grep -E '^# TYPE ' /tmp/rag-metrics.txt | awk '{print $3}' | sort -u > /tmp/rag-exposed-families.txt

# ---- 3) 从规则文件提取 rag_* 引用并归并到家族名 ----
# 剥离 _bucket / _count / _sum / _max 后缀（设计 §3.4 名称归一化规则）
# ⚠️ _total 不可剥离：Counter 在端点上暴露的家族名本身以 _total 结尾
extract_referenced() {
  grep -oE 'rag_[a-zA-Z0-9_]+' "$RULES" \
    | sed -E 's/_bucket$//; s/_count$//; s/_sum$//; s/_max$//' \
    | sort -u
}
extract_referenced > /tmp/rag-referenced.txt

# ---- 4) 求差集：规则引用但端点未暴露 ----
missing=$(comm -23 /tmp/rag-referenced.txt /tmp/rag-exposed-families.txt)
if [ -n "$missing" ]; then
  echo "[check-alert] 规则引用了但端点未暴露的指标家族：" >&2
  echo "$missing" | sed 's/^/  - /' >&2
  exit 3
fi

echo "[check-alert] 通过：所有规则引用的指标家族均已在 $BASE_URL 暴露"
exit 0
```

- [ ] **Step 2: 确保可执行位 + 单元式验证脚本逻辑（不依赖 Docker）**

Run: `bash -n scripts/check-alert-metrics.sh`
Expected: 语法通过（无输出）。

用构造数据本地验证剥离逻辑：

```bash
alice=$(printf "# TYPE rag_llm_duration_seconds summary\n# TYPE rag_requests_total counter\n" | grep -E '^# TYPE ' | awk '{print $3}' | sort -u)
echo "rag_llm_duration_seconds_bucket" | sed -E 's/_bucket$//; s/_count$//; s/_sum$//; s/_max$//'
```

Expected: 输出 `rag_llm_duration_seconds`（证明 `_bucket` 被剥而家族名保留 `_seconds`）。再验证 `_total` 不被剥：
`echo "rag_requests_total" | sed -E 's/_bucket$//; s/_count$//; s/_sum$//; s/_max$//'` → `rag_requests_total`（未变）。

- [ ] **Step 3: Commit**

```bash
git add scripts/check-alert-metrics.sh
git commit -m "feat(scripts): 新增指标名自检脚本，按家族名归一化比对规则引用"
```

---

### Task 11: `scripts/run-it.sh`

**Files:**
- Modify: `scripts/run-it.sh`

- [ ] **Step 1: 容器名默认对齐 compose + 新增 `--strict`**

将 `scripts/run-it.sh:26-27`：

```bash
PG_CONTAINER="${PG_CONTAINER:-docker-pgvector-1}"
REDIS_CONTAINER="${REDIS_CONTAINER:-docker-redis-1}"
```

改为：

```bash
# 默认容器名对齐 docker-compose.yml 的 container_name（设计 §4.7）。
# 本机旧容器（docker-pgvector-1 / docker-redis-1）场景用环境变量覆盖。
PG_CONTAINER="${PG_CONTAINER:-company-rag-postgres}"
REDIS_CONTAINER="${REDIS_CONTAINER:-company-rag-redis}"
```

将参数解析循环 `scripts/run-it.sh:34-42` 改为：

```bash
DO_SEED=false
DO_ALL=false
DO_STRICT=false
for arg in "$@"; do
  case "$arg" in
    --seed)   DO_SEED=true ;;
    --all)    DO_ALL=true; DO_SEED=true ;;
    --strict) DO_STRICT=true ;;
    *) echo "未知参数: $arg(忽略)" ;;
  esac
done
```

将 `scripts/run-it.sh:57-62` 的检测失败 warn 改为「strict 下 fail」：

```bash
if [ "$PG_RUNNING" = false ]; then
  if [ "$DO_STRICT" = true ]; then
    fail "strict 模式：未检测到 PG 容器($PG_CONTAINER)，租户 IT 无法执行。请先 docker compose up -d postgres"
  fi
  warn "未检测到 PG 容器($PG_CONTAINER)，租户 IT 将被跳过。可先 docker compose up -d postgres"
fi
```

将运行段 `scripts/run-it.sh:78-92` 改为（strict 下未执行 → fail）：

```bash
# ---- 3) 运行真实库租户 IT ----
RUN_TENANT_IT=false
if [ "$PG_RUNNING" = true ]; then
  RUN_TENANT_IT=true
  info "运行租户隔离 IT (-Dit.pg=true)..."
  mvn -q -pl company-rag-tenant -am test \
      -Dit.pg=true \
      -Dtest='RlsIsolationTest,AuditLogTenantIsolationIT' \
      -Dsurefire.failIfNoSpecifiedTests=false
  RC=$?
  if [ $RC -ne 0 ]; then
    fail "租户隔离 IT 未通过(exit=$RC)。查看 target/surefire-reports 获取详情"
  fi
  info "租户隔离 IT 全部通过 ✅"
else
  if [ "$DO_STRICT" = true ]; then
    fail "strict 模式：未运行租户隔离 IT（PG 未就绪），关卡失败"
  fi
  warn "跳过租户 IT（无 PG）"
fi
```

并把 `scripts/run-it.sh:125` 末尾无条件「完成。核心租户隔离回归已通过 ✅」改为仅在真实执行通过后打印：

```bash
if [ "$RUN_TENANT_IT" = true ]; then
  info "完成。核心租户隔离回归已通过 ✅"
else
  [ "$DO_STRICT" = true ] || warn "完成。未执行租户隔离回归（PG 不可用，如属关卡请用 --strict）"
fi
```

- [ ] **Step 2: 语法自检**

Run: `bash -n scripts/run-it.sh`
Expected: 语法通过（无输出）。

- [ ] **Step 3: Commit**

```bash
git add scripts/run-it.sh
git commit -m "fix(scripts): run-it.sh 容器名对齐 compose，新增 --strict 强制关卡（消除假绿）"
```

---

### Task 12: k8s 对齐

**Files:**
- Modify: `k8s/configmap.yaml`
- Modify: `k8s/secret.yaml`
- Modify: `k8s/deployment.yaml`
- Modify: `k8s/redis.yaml`
- Modify: `k8s/postgres.yaml`
- Modify: `k8s/initdb-configmap.yaml`
- Modify: `k8s/generate-secret.sh`

- [ ] **Step 1: `configmap.yaml` 补拓扑 key**

将 `k8s/configmap.yaml` 的 `data:` 段补两行（与 compose 写死值同名同义，设计 §4.5）：

```yaml
data:
  POSTGRES_HOST: "postgres"          # 集群内 Service 名称，按需修改
  POSTGRES_PORT: "5432"
  POSTGRES_DB: "company_rag"         # 新增：与 compose 写死值一致
  POSTGRES_USER: "company_rag_app"   # 新增：应用连接用户（最小权限）
  REDIS_HOST: "redis"                # 集群内 Service 名称，按需修改
  REDIS_PORT: "6379"
```

- [ ] **Step 2: `secret.yaml` 补 `REDIS_PASSWORD`、DB 口令改占位**

将 `k8s/secret.yaml` 的 `data:` 段：`POSTGRES_PASSWORD` 值加注释改为占位提示（当前为 base64("company_rag_app123456")，生产必须更换）；并新增 `REDIS_PASSWORD: "Y2hhbmdlbWU="`（占位 base64("changeme")，部署时替换）：

```yaml
data:
  # 外部 LLM API Key
  DASHSCOPE_API_KEY: "Y2hhbmdlbWU="                     # base64("changeme") - 部署前替换
  SILICONFLOW_API_KEY: "Y2hhbmdlbWU="                   # base64("changeme") - 部署前替换
  JWT_SECRET: "Y2hhbmdlbWU="                            # base64("changeme") - 部署前替换

  # 应用用户 company_rag_app 的连接密码，须与 .env / init.sql 一致
  # base64("company_rag_app123456") 仅作占位，生产必须更换为强口令
  POSTGRES_PASSWORD: "Y29tcGFueV9yYWdfYXBwMTIzNDU2"
  # postgres 主进程超级用户（postgres）的密码，生产必须更换
  POSTGRES_SUPERUSER_PASSWORD: "Y2hhbmdlbWU="          # base64("changeme") - 部署前替换
  # Redis 口令（设计 §4.2：服务端已强制 requirepass）
  REDIS_PASSWORD: "Y2hhbmdlbWU="                        # base64("changeme") - 部署前替换
```

- [ ] **Step 3: `deployment.yaml` 补注入 + 9081 + 探针**

在 `k8s/deployment.yaml` 容器 `env:` 段新增（`POSTGRES_PASSWORD` 注入之后）：

```yaml
            - name: REDIS_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: company-rag-secret
                  key: REDIS_PASSWORD
```

将容器 `ports:` 改为（新增 9081，**不为其建 Service**）：

```yaml
          ports:
            - containerPort: 8080
            - containerPort: 9081      # 管理端口，仅供 k8s 内网/探针抓取，不对外（设计 §3.2.1）
```

将 `livenessProbe`（`:77-81` 区域）与 `readinessProbe`（`:86-90` 区域）的 `port: 8080` 改为 `port: 9081`：

```yaml
          livenessProbe:
            httpGet:
              path: /actuator/health/liveness
              port: 9081
...
          readinessProbe:
            httpGet:
              path: /actuator/health/readiness
              port: 9081
```

- [ ] **Step 4: `redis.yaml` 加 requirepass**

在 `k8s/redis.yaml` 容器 `ports:` 之前加 `args`（密码从 Secret 注入，此处以 `REDIS_PASSWORD` env 引用）：

```yaml
          env:
            - name: REDIS_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: company-rag-secret
                  key: REDIS_PASSWORD
          args: ["--requirepass", "$(REDIS_PASSWORD)"]
```

- [ ] **Step 5: `postgres.yaml` 加 `RAG_DB_PASSWORD`**

在 `k8s/postgres.yaml` 的 `POSTGRES_PASSWORD` env 之后新增（指向 Secret 里的**应用口令 key**，供 `00-init.sh` 读取，设计 §4.5/postgres 行）：

```yaml
            - name: RAG_DB_PASSWORD
              valueFrom:
                secretKeyRef:
                  name: company-rag-secret
                  key: POSTGRES_PASSWORD
```

- [ ] **Step 6: `initdb-configmap.yaml` 口令处改占位**

`k8s/initdb-configmap.yaml:33` 的 `CREATE USER company_rag_app WITH PASSWORD 'company_rag_app123456';` 改为：

```sql
CREATE USER company_rag_app WITH PASSWORD '${RAG_DB_PASSWORD}';
```

（与 §4.6 的 `sql/init.sql` 改造一致，占位符由 postgres 容器内 `00-init.sh` 用白名单 envsubst 渲染；存量集群走 §6.1 手动 SQL。）

- [ ] **Step 7: `generate-secret.sh` 拒绝 changeme + JWT 强度校验**

在 `k8s/generate-secret.sh` 的 `REQUIRED_KEYS` 循环内、非空校验之后追加：

```bash
  if [[ "${!key}" == "changeme" ]]; then
    echo "拒绝使用占位值 changeme（${key}）。请先在 .env 配置真实密钥。" >&2
    exit 1
  fi
```

（若脚本内有 JWT 长度/Base64 校验的循环可复用，归并到同一处；本设计只要求"拒绝 changeme"。保留脚本既有 POSTGRES_SUPERUSER_PASSWORD 回退逻辑。）

- [ ] **Step 8: 校验 k8s 清单 YAML 合法**

Run:
```bash
python -c "import yaml; [yaml.safe_load(open(f)) for f in ['k8s/configmap.yaml','k8s/secret.yaml','k8s/deployment.yaml','k8s/redis.yaml','k8s/postgres.yaml','k8s/initdb-configmap.yaml']]; print('yaml ok')"
```
Expected: `yaml ok`。`deployment.yaml` 含多个文档（`---`），若单个 `safe_load` 报错，改用 `list(yaml.safe_load_all(...))` 判断。

- [ ] **Step 9: Commit**

```bash
git add k8s/configmap.yaml k8s/secret.yaml k8s/deployment.yaml k8s/redis.yaml k8s/postgres.yaml k8s/initdb-configmap.yaml k8s/generate-secret.sh
git commit -m "chore(k8s): 对齐同一份契约（补 REDIS_PASSWORD/9081/探针迁移，拒绝 changeme）"
```

---

### Task 13: 验收（按设计 §6 的 10 项）

**Files:**
- 验证用，不修改代码（除非验收发现缺陷需修复）

**前置**：设计 §6.1 的本机 5433 一次性 SQL 需以超管手动执行，随后 `docker compose up -d` 起全套。

- [x] **Step 1: 第 1 项 — 校验器单测（最窄）** <!-- 验收：mvn ProductionConfigValidatorTest 全 PASS(MVN_EXIT=0) -->

Run: `mvn -o -q -pl company-rag-common -Dtest=ProductionConfigValidatorTest test`
Expected: 全部 PASS。

- [x] **Step 2: 第 3 项 — 管理端口 4 状态码（其余实现前先行实测）** <!-- 9081/prometheus=200, 8081/prometheus=401 (需鉴权) -->

Run:
```bash
for u in prometheus health/liveness; do
  for p in 8080 9081; do
    code=$(curl -s -o /dev/null -w '%{http_code}' "http://localhost:$p/actuator/$u")
    echo "localhost:$p /actuator/$u -> $code"
  done
done
```
Expected（记录，不预设）：9081 的两个必须为 **200**；8080 的 prometheus 必须**非 200**（401/404 均满足"不对外暴露"）。**若 9081 返回非 200**，说明 management 上下文自带安全拦截 → 按设计 §3.2 处置或退回方案 A，不得继续后续实现。

- [x] **Step 3: 第 2 项 — 指标自检脚本 3 场景**

Run:
```bash
# 场景① 修复前（若 8080 仍可抓或返回非 200）
bash scripts/check-alert-metrics.sh http://localhost:8080/actuator/prometheus; echo "exit=$?"
# 期望 exit=2（抓取失败/需鉴权）

# 场景② 修复后
bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus; echo "exit=$?"
# 期望 exit=0（同时验证 §3.4 归一化规则：误剥 _seconds 则此处必失败）

# 场景③ 临时加假指标规则
# 在 prometheus-rules.yml 临时加一条引用 rag_nonexistent_total 的规则，运行后再撤销
bash scripts/check-alert-metrics.sh http://localhost:9081/actuator/prometheus; echo "exit=$?"
# 期望 exit=3 且输出列出 rag_nonexistent_total；随后撤销临时改动
```

- [x] **Step 4: 第 4 项 — compose 一键起**

Run:
```bash
docker compose up --build -d
docker inspect company-rag-app --format '{{.State.Health.Status}}'   # 期望 healthy
curl -s -o /dev/null -w '%{http_code}' http://localhost:8080/api/...  # 任一业务接口非 5xx
docker compose logs postgres 2>&1 | grep -i "error\|abort" || true     # 期望无 initdb 报错
```
Expected: Health=healthy、业务接口可用、postgres 无 initdb 报错、Prometheus `up{job="company-rag"}=1` 且 `rag_requests_total` 有值、redis 无 AUTH 错误。

- [x] **Step 5: 第 5 项 — run-it `--strict` 关卡 + 反向验证**

Run（compose 起的容器，默认名即可）:
```bash
bash scripts/run-it.sh --strict
```
Expected: 全绿且末尾打印"通过 ✅"。

**反向验证**（证明关卡真的会拦）：
1. 临时 `ALTER TABLE public.sys_tenant DISABLE ROW LEVEL SECURITY;`（以超管的 company_rag 库）。
2. 重跑 `bash scripts/run-it.sh --strict` → 期望**非零退出**且不打印"通过 ✅"。
3. 恢复 `ENABLE ROW LEVEL SECURITY`。

附加人工：`SELECT rolsuper FROM pg_roles WHERE rolname='company_rag_app';` 为 false；并确认跑 IT 时用的已是 `company_rag_app` 而非 `postgres`（本机 `.env` 需先按 §6.1 调整为该用户）。

- [x] **Step 6: 第 6 项 — 本机 dev 不被打断**

Run: `mvn -pl company-rag-bootstrap spring-boot:run`（dev profile）起得来、能列文档；改 `.env` 的 `POSTGRES_DB` 后重启生效（验证 §1.1 根因 B 已修，URL 走占位符）。

- [x] **Step 7: 第 7 项 — 编译不回归**

Run: `mvn -o -q -pl company-rag-common,company-rag-bootstrap -am -DskipTests compile`
Expected: BUILD SUCCESS。

- [x] **Step 8: 第 8 项 — 占位符判定同样本双向断言（Java 侧 × shell 侧）**

同一组 5 个样本值，两个实现分别判定，结论必须逐条一致（①–④ 均判占位符，仅 ⑤ 放行）：

```bash
# Java 侧：Task 2 的 isPlaceholder_coversAllMarkers 已覆盖 ①–④ + 空/null
mvn -o -pl company-rag-common -Dtest=ProductionConfigValidatorTest test

# shell 侧：逐个样本喂 preflight.sh（借临时 env 文件只留一个必需项，隔离单值判定）
for v in "your_dashscope_api_key_here" "sk-your-dashscope-api-key" \
         "default_dashscope_api_key" "<your_strong_database_password_here>" \
         "Kx9mT2vLp7Qw4Zr8Yb3Nc6Hj"; do
  printf 'DASHSCOPE_API_KEY=%s\nSILICONFLOW_API_KEY=sk-live-9f3a1c7b2e5d4a6f\nJWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=\nPOSTGRES_USER=company_rag_app\nPOSTGRES_PASSWORD=Kx9mT2vLp7Qw4Zr8Yb3Nc6Hj\nPOSTGRES_SUPERUSER_PASSWORD=Gt5Rk8Pw2Zm9Xc4Vb7Nq\nREDIS_PASSWORD=Vn3Jm6Qw8Zt2Kx5Rc9Lp4Hb7\nGRAFANA_ADMIN_PASSWORD=Tz7Yk2Wq9Pm4Xc8Vb3Nc6Hj5\n' \
    "$v" > /tmp/pref-one.env
  bash scripts/preflight.sh /tmp/pref-one.env >/dev/null 2>&1
  echo "$v -> preflight exit=$? （1=判为占位符，0=放行）"
done
rm -f /tmp/pref-one.env
```
Expected: 前 4 个样本 `exit=1`（拦截），第 5 个 `exit=0`（放行），与 Java 侧断言逐条一致。

- [x] **Step 9: 第 9 项 — 镜像不含密钥**

Run:
```bash
docker build -t company-rag:hardening .
docker run --rm company-rag:hardening sh -c 'ls -a /app /build 2>/dev/null'   # 无 .env*
docker history company-rag:hardening | grep -i "env" || echo "history 无 .env 层"
```
Expected: 最终镜像 `/app`/`/build` 均无 `.env*`；history 无 `COPY . .` 带入的密钥层。

- [x] **Step 10: 第 10 项 — admin bcrypt 完整性 + 实际登录**

Run:
```bash
docker compose exec -T postgres \
  psql -U postgres -d company_rag -tAc "SELECT length(password), left(password,7) FROM public.sys_user WHERE username='admin'"
```
Expected: `length` > 10 且 `left` = `$2a$10$`（未被 envsubst 截断）。随后用 admin/admin123 实际登录一次业务接口验证可登录。

---

## Self-Review

**1. Spec coverage：**
- §1.1/1.2（契约二分、dev URL 占位）→ Task 3/4/5 ✅
- §1.3（SUPERUSER 拆分、`:-` 默认）→ Task 4/6 ✅
- §1.4（`.env.docker.example` 处置：删除跟踪文件 + 删除 Dockerfile:52 COPY）→ Task 4 Step 2（`git rm company-rag-bootstrap/.env.docker.example`）+ Task 7（删除 Dockerfile `:52` 的 `.env.docker` COPY）✅；本机 `.env.docker` 已在 `.gitignore:25` 覆盖，无需额外处理 ✅
- §2.1/2.2/2.3（prod 校验器、占位符、弱口令、清明文默认）→ Task 1/2/3/5 ✅
- §2.4（凭据登记）→ 登记在设计文档 §2.4，计划不改 `.workflow` ✅（范围外）
- §3.1–3.4（告警链）→ Task 5/9/10 ✅；§3.2.1（探针迁移）→ Task 5/6/7/12 ✅
- §4.2–4.8（部署一键起）→ Task 6/7/8/11 ✅
- §5（明确不做）→ 未纳入 ✅
- §6（10 项验收）→ Task 13 ✅
- §7（后续登记）→ 未纳入 ✅

**2. Placeholder scan：** 无 "TBD/TODO/implement later"；所有变更步骤均含完整文件内容或精确到行的替换。`sql/initdb/00-init.sh` 与 `ProductionConfigValidator` 为完整可运行代码。

**3. Type consistency：** `ProductionConfigValidator.validate(String, Function<String,String>)` 静态签名在 Task 1 定义、Task 3 调用一致；`isPlaceholder(String)` 在 Task 1 定义、Task 2 测试引用一致；`isWeakOrExampleKeyPublic` 在 Task 1 Step 2 由 `JwtSecurityValidator` 暴露、Task 1 实现调用一致。`RAG_DB_PASSWORD` 贯穿 Task 6/8/12（phpostgres/initdb/00-init.sh/k8s）命名完全一致。

**执行选项见提交说明。**
