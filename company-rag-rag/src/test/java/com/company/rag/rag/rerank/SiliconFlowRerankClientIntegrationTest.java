package com.company.rag.rag.rerank;

import com.company.rag.rag.config.RerankConfigProperties;
import com.company.rag.rag.model.RerankResponse;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 硅基流动 Rerank 真机集成测试：打真实外网 API，验证请求体契约与响应反序列化。
 *
 * <p><b>为什么不再用 {@code @SpringBootTest} / {@code @IntegrationTest}</b>：本模块
 * （company-rag-rag）内没有任何 {@code @SpringBootConfiguration}，启动容器必然抛
 * {@code IllegalStateException: Unable to find a @SpringBootConfiguration ...}，
 * 于是 {@code -Pintegration-test} 整模块放开时恒定断构建（历史缺陷，引入自 {@code be06da60}，
 * 因默认 {@code excludedGroups=integration-test} 长期不被执行而不可见）。
 * 被测对象本身只是一个由 {@link RerankConfigProperties} 构造的 {@code RestClient}，
 * 不需要 Spring 容器，故直接 new —— 既修掉容器缺陷，也不为此在生产模块开放新的装配面。
 *
 * <p><b>凭证守卫</b>：类级 {@link EnabledIfEnvironmentVariable} 让「未配置
 * {@code SILICONFLOW_API_KEY}」时整类<b>跳过</b>而不是失败。条件在创建测试实例之前求值，
 * 因此无凭证环境下不会发起任何网络调用。标签仍保留 {@code integration-test}，
 * 使默认 {@code mvn test} 照旧排除本类。
 *
 * <p><b>延迟断言只在真机有意义</b>：{@code latency < 5000ms} 是「外网链路通不通」的粗筛，
 * 不是性能 SLA，也不代表本地/CI 的可达性 —— 它随凭证守卫一起被跳过，
 * 因此绝不可把它当成通过与否的性能结论。
 */
@Tag("integration-test")
@EnabledIfEnvironmentVariable(
        named = SiliconFlowRerankClientIntegrationTest.API_KEY_ENV,
        matches = "(?!^default_siliconflow_api_key$).+",
        disabledReason = "未配置真实 SILICONFLOW_API_KEY，跳过真机 rerank 测试（跳过不等于通过）")
class SiliconFlowRerankClientIntegrationTest {

    /** 与 {@code application-dev.yml} 的 {@code spring.ai.openai.rerank.api-key} 占位符同名 */
    static final String API_KEY_ENV = "SILICONFLOW_API_KEY";

    private static final String BASE_URL = "https://api.siliconflow.cn";
    private static final String MODEL = "BAAI/bge-reranker-v2-m3";

    private final RerankModel rerankModel = buildRealClient();

    /**
     * 按 {@code application-dev.yml} 的同名配置手工装配真机客户端。
     * 刻意不复用 yml：本测试只验证对外 HTTP 契约，读一份写死的端点比拉整套容器更可控。
     */
    private static RerankModel buildRealClient() {
        RerankConfigProperties config = new RerankConfigProperties();
        config.setApiKey(System.getenv(API_KEY_ENV));
        config.setBaseUrl(BASE_URL);
        RerankConfigProperties.Options options = new RerankConfigProperties.Options();
        options.setModel(MODEL);
        config.setOptions(options);
        return new SiliconFlowRerankClient(config);
    }

    @Test
    void testRerank_withRealApi() {
        // Given
        String query = "什么是微服务架构？";
        List<String> documents = List.of(
            "微服务是一种架构风格，将单一应用程序划分为一组小的服务",
            "单体架构是传统的软件架构风格，所有功能打包在一起",
            "容器技术促进了微服务的发展，Docker 和 Kubernetes 成为标配",
            "数据库设计需要考虑数据一致性和可用性"
        );
        int topN = 3;

        // When
        long startTime = System.currentTimeMillis();
        RerankResponse response = rerankModel.rerank(query, documents, topN);
        long latency = System.currentTimeMillis() - startTime;

        // Then
        assertThat(response.results()).hasSize(topN);
        assertThat(response.results().get(0).relevanceScore()).isBetween(0.0, 1.0);
        // 真机链路粗筛，非性能 SLA（见类注释）
        assertThat(latency).isLessThan(5000);

        System.out.println("集成测试通过 | 响应时间=" + latency + "ms");
    }

    @Test
    void testRerank_emptyDocuments() {
        // Given
        String query = "测试查询";
        List<String> documents = List.of();
        int topN = 3;

        // When
        RerankResponse response = rerankModel.rerank(query, documents, topN);

        // Then
        assertThat(response.results()).isEmpty();
    }

    @Test
    void testRerank_singleDocument() {
        // Given
        String query = "测试";
        List<String> documents = List.of("单个文档内容");
        int topN = 1;

        // When
        RerankResponse response = rerankModel.rerank(query, documents, topN);

        // Then
        assertThat(response.results()).hasSize(1);
        assertThat(response.results().get(0).relevanceScore()).isBetween(0.0, 1.0);
    }

    @Test
    void testRerank_performance() {
        // Given
        String query = "Spring Boot 如何配置多数据源？";
        List<String> documents = List.of(
            "Spring Boot 支持多数据源配置，通过@Configuration 类定义多个 DataSource Bean",
            "MyBatis-Plus 是一个优秀的 MyBatis 增强工具，提供了通用 Mapper 和 PageHelper",
            "PostgreSQL 是一个强大的开源关系型数据库，支持 JSONB 和全文检索",
            "Redis 是一个高性能的键值存储系统，常用于缓存和会话管理",
            "Docker 容器技术简化了应用部署，提供了环境一致性"
        );
        int topN = 3;

        // When: 执行 10 次，计算 P95
        List<Long> latencies = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            long start = System.currentTimeMillis();
            rerankModel.rerank(query, documents, topN);
            latencies.add(System.currentTimeMillis() - start);
        }

        // Then
        Collections.sort(latencies);
        long p95 = latencies.get((int) (latencies.size() * 0.95));
        long avg = (long) latencies.stream().mapToLong(Long::longValue).average().orElse(0);

        // 真机链路粗筛，非性能 SLA（见类注释）
        assertThat(p95).isLessThan(5000);
        assertThat(avg).isLessThan(5000);

        System.out.println("性能测试结果：P95=" + p95 + "ms, 平均=" + avg + "ms");
    }
}
