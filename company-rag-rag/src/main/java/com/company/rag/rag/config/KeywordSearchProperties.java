package com.company.rag.rag.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 中文关键词召回配置（spec 2026-10-15 §3.5）。
 *
 * <p>与 {@code EvalProperties} 同范式：@Data + @Component + @ConfigurationProperties，
 * 字段名与 {@code rag.keyword.*} 中划线键 relaxed 对齐，缺省值写在字段初始值上。</p>
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.keyword")
public class KeywordSearchProperties {

    /**
     * 中文关键词召回总开关。
     * 关闭时全文路只走原 to_tsquery 路径、模糊路走原整串 similarity SQL —— 行为回退到本次修复前。
     */
    private boolean enabled = true;

    /** 参与召回的关键词数量上限，限制 ILIKE 的 OR 分支数以兜住顺序扫描成本。 */
    private int maxTerms = 8;

    /** 模糊路 word_similarity 下限。真机实测：term 化后 0.3 为有效区分带，整句喂则近乎全灭。 */
    private double fuzzyThreshold = 0.3;
}
