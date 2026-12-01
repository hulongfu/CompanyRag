package com.company.rag.document;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.TableField;
import com.company.rag.document.entity.Document;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 守设计 §2.2 字段所有权：{@code publish_status} 只能由 DocumentPublishService 写。
 *
 * <p>主防线是 {@code Document.publishStatus} 上的 {@code @TableField(updateStrategy = NEVER)}——
 * 它让 updateById(整实体) 无法写该列（ChunkStep/VectorizeStep 正是这种写法，纯文本扫描拦不住）。
 * 本测试是兜底：扫描 Java 源码里的赋值点，并断言注解未被删除。</p>
 *
 * <p><b>新增写入口的纪律</b>：如确需新增，必须同时改本测试的白名单，并在 spec §2.2 所有权表登记。</p>
 */
class PublishStatusOwnershipTest {

    /** 允许出现赋值点的文件（唯一写入口）。 */
    private static final Set<String> ALLOWED_FILES = Set.of("DocumentPublishServiceImpl.java");

    /**
     * §2.2 已登记的只读装配例外：DocumentStatusVO 是下行视图，此处赋值不经过任何 Mapper，
     * 不触碰 rag_document.publish_status；主防线 @TableField(updateStrategy = NEVER) 由另一用例守卫。
     *
     * <p>语句级白名单（不是文件级）：该文件新增的任何其他 setPublishStatus 仍会被判违规，
     * 且下方用例断言该语句必须仍存在于生产代码，防止「删掉装配顺便让守卫假绿」。</p>
     */
    private static final Set<String> READ_ONLY_VO_ASSIGNMENTS = Set.of(
            "vo.setPublishStatus(doc.getPublishStatus());");

    /** 只匹配真正的赋值写法（带括号/引号），避免被 DDL 列名与 Javadoc 里的裸词误伤。 */
    private static final List<String> WRITE_PATTERNS = List.of(
            ".set(\"publish_status\"",
            "setPublishStatus(");

    /** 需要剪枝的目录：构建产物与依赖目录既慢又会带来假命中。 */
    private static final Set<String> PRUNED_DIRS = Set.of("target", ".git", "node_modules", ".idea");

    @Test
    void publishStatusWritesAreConfinedToPublishService() throws IOException {
        List<String> violations = new ArrayList<>();
        for (Path file : javaSources()) {
            String name = file.getFileName().toString();
            if (ALLOWED_FILES.contains(name)) {
                continue;
            }
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (isViolation(line)) {
                    violations.add(file + " -> " + line.trim());
                }
            }
        }
        assertThat(violations)
                .as("publish_status 只能由 DocumentPublishService 写（§2.2 所有权）")
                .isEmpty();
    }

    @Test
    void voAssignmentExceptionMustNotWeakenEntityWriteDetection() throws IOException {
        // 1. 白名单语句必须仍在生产代码里：否则等于删掉 VO 装配还让守卫假绿
        Path service = javaSources().stream()
                .filter(p -> p.getFileName().toString().equals("DocumentPipelineServiceImpl.java"))
                .findFirst().orElseThrow();
        assertThat(Files.readAllLines(service, StandardCharsets.UTF_8).stream().map(String::trim))
                .as("§2.2 登记的 VO 只读装配语句必须仍存在")
                .contains("vo.setPublishStatus(doc.getPublishStatus());");

        // 2. 放宽必须是点状的：任何真实写库写法仍要被拦住
        assertThat(isViolation("doc.setPublishStatus(\"PUBLISHED\");")).isTrue();
        assertThat(isViolation("document.setPublishStatus(target);")).isTrue();
        assertThat(isViolation("wrapper.set(\"publish_status\", PUBLISHED);")).isTrue();
        assertThat(isViolation("vo.setPublishStatus(doc.getPublishStatus());")).isFalse();
        assertThat(isViolation("vo.setPublishStatus(\"PUBLISHED\");")).isTrue();
    }

    /** 单行判定；抽出为纯函数以便直接断言「放宽后仍能拦住实体写库」。 */
    private static boolean isViolation(String line) {
        String trimmed = line.trim();
        if (READ_ONLY_VO_ASSIGNMENTS.contains(trimmed)) {
            return false;
        }
        return WRITE_PATTERNS.stream().anyMatch(trimmed::contains);
    }

    @Test
    void publishStatusFieldMustNeverBeUpdatedByWholeEntity() throws Exception {
        Field field = Document.class.getDeclaredField("publishStatus");
        TableField annotation = field.getAnnotation(TableField.class);
        assertThat(annotation)
                .as("缺 @TableField 则 updateById(整实体) 会静默覆写权威发布态")
                .isNotNull();
        assertThat(annotation.updateStrategy())
                .as("updateStrategy 必须是 NEVER")
                .isEqualTo(FieldStrategy.NEVER);
    }

    /** 从仓库根遍历 .java 源码（测试所在模块的上一级），跳过构建产物。 */
    private List<Path> javaSources() throws IOException {
        Path root = Paths.get("..").toAbsolutePath().normalize();
        List<Path> result = new ArrayList<>();
        Files.walkFileTree(root, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                String name = dir.getFileName() == null ? "" : dir.getFileName().toString();
                return PRUNED_DIRS.contains(name) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                String name = file.getFileName().toString();
                // 只扫生产代码：测试里的 setPublishStatus 是构造桩数据，不是业务写路径
                if (name.endsWith(".java") && file.toString().replace('\\', '/').contains("/src/main/java/")) {
                    result.add(file);
                }
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                // 符号链接/权限问题不得让所有权守卫变成不稳定测试
                return FileVisitResult.CONTINUE;
            }
        });
        if (result.isEmpty()) {
            throw new UncheckedIOException(new IOException(
                    "未扫到任何源码，扫描根路径可能已失效: " + root));
        }
        return result;
    }
}
