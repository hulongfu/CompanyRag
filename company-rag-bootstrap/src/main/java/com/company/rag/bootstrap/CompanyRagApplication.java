package com.company.rag.bootstrap;

import com.company.rag.common.config.ProductionConfigValidator;
import com.company.rag.tenant.model.Tenant;
import com.company.rag.tenant.service.TenantService;
import io.github.cdimascio.dotenv.Dotenv;
import lombok.extern.slf4j.Slf4j;
import org.apache.ibatis.annotations.Mapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.function.context.config.ContextFunctionCatalogAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.List;

/**
 * CompanyRag 企业知识库 RAG 系统启动类
 * <p>
 * 排除 ContextFunctionCatalogAutoConfiguration 以解决 Spring Cloud Function
 * 与 Spring Boot 3.4.4 的兼容性问题
 */
@Slf4j
@SpringBootApplication(exclude = {
        ContextFunctionCatalogAutoConfiguration.class,
        org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration.class,
        org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration.class
})
@ComponentScan(basePackages = "com.company.rag")
@MapperScan({"com.company.rag.tenant.mapper", "com.company.rag.document.mapper", "com.company.rag.rag.mapper", "com.company.rag.rag.eval.answer", "com.company.rag.agent.approve"})
@MapperScan(basePackages = "com.company.rag.document.pipeline", annotationClass = Mapper.class)
@EnableAsync  // 启用异步方法支持（用于下载工具的异步清理）
@EnableScheduling  // 启用定时调度（MCP 健康探活与失败重连）
public class CompanyRagApplication {

    public static void main(String[] args) {
        // 加载 .env 文件到系统环境变量，使 Spring Boot 可以通过 ${VAR} 语法读取
        Dotenv dotenv = Dotenv.load();
        dotenv.entries().forEach(entry -> 
            System.setProperty(entry.getKey(), entry.getValue())
        );
        log.info(".env 文件加载完成，共加载 {} 个环境变量", dotenv.entries().size());
        
        // 生产环境安全检查：验证关键环境变量是否已配置
        validateProductionEnvironment();
        
        SpringApplication.run(CompanyRagApplication.class, args);
    }

    /**
     * 生产环境安全检查（委托给 ProductionConfigValidator，见 company-rag-common/config）。
     * 保持调用时机不变：在 SpringApplication.run 之前执行，可覆盖 java -jar 路径。
     */
    private static void validateProductionEnvironment() {
        log.info("开始生产环境安全检查...");
        ProductionConfigValidator.validate(resolveActiveProfile(), System::getProperty);
        log.info("生产环境安全检查完成");
    }

    /**
     * 解析当前激活的 Spring Profile
     * <p>
     * validateProductionEnvironment() 在 SpringApplication.run 之前执行，Environment 尚未就绪，
     * 因此需手动读取 spring.profiles.active（JVM 参数优先，回退到 SPRING_PROFILES_ACTIVE 环境变量）。
     * .env 已通过 Dotenv 加载为 System properties，故此处直接用 getProperty 即可覆盖两种来源。
     */
    private static String resolveActiveProfile() {
        // 优先读 JVM 参数 -Dspring.profiles.active；否则回退 .env/环境变量注入的 SPRING_PROFILES_ACTIVE
        String profile = System.getProperty("spring.profiles.active");
        if (profile == null || profile.trim().isEmpty()) {
            profile = System.getProperty("SPRING_PROFILES_ACTIVE");
        }
        return profile;
    }

    /**
     * 启动时自动为未初始化 Schema 的租户创建 Schema
     */
    @Bean
    public ApplicationRunner tenantSchemaInitializer(TenantService tenantService) {
        return args -> {
            log.info("开始检查并初始化租户 Schema...");
            
            try {
                List<Tenant> tenants = tenantService.getAllTenants();
                int initializedCount = 0;
                
                for (Tenant tenant : tenants) {
                    // 如果租户没有 schemaName，说明还未初始化
                    if (tenant.getSchemaName() == null || tenant.getSchemaName().isEmpty()) {
                        log.info("检测到未初始化 Schema 的租户：{} ({}), 开始初始化...", 
                            tenant.getTenantName(), tenant.getTenantCode());
                        
                        try {
                            tenantService.createTenantSchema(tenant);
                            log.info("租户 [{}] Schema 初始化成功", tenant.getTenantCode());
                            initializedCount++;
                        } catch (Exception e) {
                            log.error("租户 [{}] Schema 初始化失败：{}", tenant.getTenantCode(), e.getMessage(), e);
                        }
                    }
                }
                
                if (initializedCount > 0) {
                    log.info("本次启动共初始化 {} 个租户的 Schema", initializedCount);
                } else {
                    log.info("所有租户 Schema 已初始化完成");
                }
                
            } catch (Exception e) {
                log.error("检查租户 Schema 状态时发生错误", e);
            }
            
            log.info("租户 Schema 检查完成");
        };
    }
}
