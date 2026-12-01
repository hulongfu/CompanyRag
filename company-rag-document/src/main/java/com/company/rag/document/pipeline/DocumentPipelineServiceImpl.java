package com.company.rag.document.pipeline;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.company.rag.document.entity.Document;
import com.company.rag.document.mapper.DocumentMapper;
import com.company.rag.document.service.DocumentPublishService;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.tenant.context.TenantContextSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 文档管道服务实现。
 *
 * <p>上传入口改为：落盘临时文件 → 建文档记录 → 写 PENDING 状态 → 提交异步管道 → 返回 taskId，
 * 不再同步解析，请求线程立即返回。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DocumentPipelineServiceImpl implements DocumentPipelineService {

    private final DocumentMapper documentMapper;
    private final DocumentPipelineStateMapper stateMapper;
    private final AsyncDocumentPipelineExecutor executor;
    /** 后置段执行（processPostFlow）。注入接口而非模板类，与 executor 保持同一来源 */
    private final DocumentPipelineProcessor processor;
    /** 发布态唯一写入口（retryStep 分流时要按失败步骤回写发布态） */
    private final DocumentPublishService publishService;

    @Value("${document.pipeline.file-temp-dir:./data/uploads}")
    private String fileTempDir;

    @Override
    public UUID submitUpload(MultipartFile file, Long tenantId) {
        UUID taskId = UUID.randomUUID();

        // 1. 落盘临时文件（失败即抛，由 Controller 全局异常处理转统一错误码）
        Path tempFile;
        try {
            Path dir = Paths.get(fileTempDir);
            Files.createDirectories(dir);
            String suffix = suffixOf(file.getOriginalFilename());
            tempFile = Files.createTempFile(dir, "upl-", suffix);
            file.transferTo(tempFile.toFile());
        } catch (IOException e) {
            throw new IllegalStateException("上传文件落盘失败：" + e.getMessage(), e);
        }

        // 2. 建文档记录（PENDING）
        Document doc = new Document();
        doc.setTenantId(tenantId);
        doc.setFileName(file.getOriginalFilename());
        doc.setFileSize(file.getSize());
        doc.setStatus(0); // 待处理
        doc.setFilePath(tempFile.toAbsolutePath().toString());
        String originalName = file.getOriginalFilename();
        if (originalName != null && originalName.contains(".")) {
            doc.setFileType(originalName.substring(originalName.lastIndexOf(".") + 1).toLowerCase());
        }
        documentMapper.insert(doc);

        // 3. 写 PENDING 状态
        // step 记为首个待执行步骤名（与 ParseStepFileRef.name() 一致，列 NOT NULL 不可为 null）
        DocumentPipelineState state = new DocumentPipelineState();
        state.setTaskId(taskId);
        state.setDocumentId(doc.getId());
        state.setTenantId(tenantId);
        state.setStep("PARSE");
        state.setStatus(PipelineStatus.PENDING.name());
        state.setRetryCount(0);
        state.setCreateTime(LocalDateTime.now());
        state.setUpdateTime(LocalDateTime.now());
        stateMapper.insert(state);

        // 4. 构造任务并提交（快照捕获请求线程租户上下文）
        TenantContextSnapshot snapshot = TenantContextSnapshot.captureNow();
        String schema = snapshot.getSchema() != null ? snapshot.getSchema() : TenantContext.getSchema();
        PipelineTask task = PipelineTask.builder()
                .taskId(taskId)
                .documentId(doc.getId())
                .tenantId(tenantId)
                .expectedSchema(schema)
                .fileRef(tempFile.toAbsolutePath().toString())
                .fileName(doc.getFileName())
                .tenantSnapshot(snapshot)
                .build();
        executor.submit(task);

        log.info("文档管道任务已提交 | taskId={} | documentId={} | schema={}", taskId, doc.getId(), schema);
        return taskId;
    }

    @Override
    public PipelineStatusVO getStatus(UUID taskId, Long tenantId) {
        DocumentPipelineState state = stateMapper.selectOne(
                new LambdaQueryWrapper<DocumentPipelineState>()
                        .eq(DocumentPipelineState::getTaskId, taskId)
                        .eq(DocumentPipelineState::getTenantId, tenantId));
        if (state == null) {
            return null; // 非本租户任务或不存在：不泄露他租户信息
        }
        PipelineStatusVO vo = new PipelineStatusVO();
        vo.setStatus(state.getStatus());
        vo.setStep(state.getStep());
        vo.setErrorStep(state.getErrorStep());
        vo.setErrorMsg(state.getErrorMsg());
        vo.setRetryCount(state.getRetryCount());
        return vo;
    }

    @Override
    public List<DocumentStatusVO> listStatuses(Long tenantId) {
        // 字符串列名 QueryWrapper：避开 LambdaQueryWrapper 在纯 Mockito 单测下的 lambda 缓存依赖
        List<Document> docs = documentMapper.selectList(
                new QueryWrapper<Document>()
                        .eq("tenant_id", tenantId)
                        .orderByDesc("create_time"));
        return assembleStatuses(docs, tenantId);
    }

    /** 文档 → 状态视图装配：listStatuses 与分页接口共用，避免两套口径漂移。 */
    private List<DocumentStatusVO> assembleStatuses(List<Document> docs, Long tenantId) {
        // 空集合守卫：MP 3.5.9 的 in(empty) 会生成 IN ()，PostgreSQL 直接语法错误
        if (docs == null || docs.isEmpty()) {
            return Collections.emptyList();
        }
        List<Long> docIds = docs.stream().map(Document::getId).toList();
        List<DocumentPipelineState> states = stateMapper.selectList(
                new QueryWrapper<DocumentPipelineState>()
                        .eq("tenant_id", tenantId)
                        .in("document_id", docIds));
        // 表上无 document_id 唯一约束：多条时取 create_time 最大的一条
        Map<Long, DocumentPipelineState> byDoc = states.stream().collect(Collectors.toMap(
                DocumentPipelineState::getDocumentId, Function.identity(),
                (a, b) -> {
                    LocalDateTime ta = a.getCreateTime();
                    LocalDateTime tb = b.getCreateTime();
                    return (ta != null && (tb == null || !ta.isBefore(tb))) ? a : b;
                }));
        return docs.stream().map(doc -> {
            DocumentStatusVO vo = new DocumentStatusVO();
            vo.setId(doc.getId());
            vo.setFileName(doc.getFileName());
            vo.setFileType(doc.getFileType());
            vo.setFileSize(doc.getFileSize());
            vo.setChunkCount(doc.getChunkCount());
            vo.setPublishStatus(doc.getPublishStatus());
            vo.setCreateTime(doc.getCreateTime());
            vo.setUpdateTime(doc.getUpdateTime());
            // 审批拒绝/过期由 publishStatus 表达终态；ETL 粗粒度 status 同步回落，避免调试误导
            boolean approvalTerminal = "REJECTED".equals(doc.getPublishStatus())
                    || "EXPIRED".equals(doc.getPublishStatus());
            vo.setStatus(approvalTerminal ? -1 : doc.getStatus());
            DocumentPipelineState st = byDoc.get(doc.getId());
            if (st != null) {
                vo.setTaskId(st.getTaskId());
                vo.setPipelineStatus(st.getStatus());
                vo.setStep(st.getStep());
                vo.setErrorStep(st.getErrorStep());
                vo.setErrorMsg(st.getErrorMsg());
                vo.setRetryCount(st.getRetryCount());
            }
            return vo;
        }).toList();
    }

    @Override
    public DocumentPageVO pageStatuses(Long tenantId, int page, int size,
                                       String keyword, String pipelineStatus, String publishStatus) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(size, 1), 200);
        int offset = (safePage - 1) * safeSize;

        // 管道状态在 state 表，先按状态筛出文档 ID（distinct 防表上重复记录放大分页）
        List<Long> pipelineMatchedIds = null;
        if (pipelineStatus != null && !pipelineStatus.isBlank()) {
            pipelineMatchedIds = stateMapper.selectList(
                            new QueryWrapper<DocumentPipelineState>()
                                    .eq("tenant_id", tenantId)
                                    .eq("status", pipelineStatus.trim()))
                    .stream()
                    .map(DocumentPipelineState::getDocumentId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            if (pipelineMatchedIds.isEmpty()) {
                return new DocumentPageVO(Collections.emptyList(), 0, safePage, safeSize);
            }
        }

        Long total = documentMapper.selectCount(
                buildDocumentQuery(tenantId, keyword, publishStatus, pipelineMatchedIds));
        if (total == null || total == 0L) {
            return new DocumentPageVO(Collections.emptyList(), 0, safePage, safeSize);
        }

        // 项目未注册 PaginationInnerInterceptor，必须手写 LIMIT/OFFSET；
        // safePage/safeSize 已收敛为 int，无 SQL 注入面
        List<Document> docs = documentMapper.selectList(
                buildDocumentQuery(tenantId, keyword, publishStatus, pipelineMatchedIds)
                        .orderByDesc("create_time")
                        .last("LIMIT " + safeSize + " OFFSET " + offset));
        return new DocumentPageVO(assembleStatuses(docs, tenantId), total, safePage, safeSize);
    }

    /** count 与列表共用同一 WHERE 基，否则分页总数与记录对不上。 */
    private QueryWrapper<Document> buildDocumentQuery(Long tenantId, String keyword,
                                                      String publishStatus, List<Long> pipelineMatchedIds) {
        QueryWrapper<Document> q = new QueryWrapper<Document>().eq("tenant_id", tenantId);
        if (keyword != null && !keyword.isBlank()) q.like("file_name", keyword.trim());
        if (publishStatus != null && !publishStatus.isBlank()) q.eq("publish_status", publishStatus.trim());
        if (pipelineMatchedIds != null) q.in("id", pipelineMatchedIds);
        return q;
    }

    @Override
    public void retryStep(UUID taskId, Long tenantId) {
        DocumentPipelineState state = stateMapper.selectOne(
                new LambdaQueryWrapper<DocumentPipelineState>()
                        .eq(DocumentPipelineState::getTaskId, taskId)
                        .eq(DocumentPipelineState::getTenantId, tenantId));
        if (state == null) {
            throw new IllegalStateException("任务不存在或不属于当前租户");
        }
        if (!PipelineStatus.FAILED.name().equals(state.getStatus())) {
            throw new IllegalStateException("仅 FAILED 状态可补跑，当前状态=" + state.getStatus());
        }

        // 生效阶段失败（审批通过 → 向量化失败）：只重放后置段，绝不能重放前置段。
        // 重放前置段会再发一次 DocumentChunkReadyEvent，给已审批通过的文档重复建审批单，并把发布态倒流（§8.3 R9）。
        if ("VECTORIZE".equals(state.getErrorStep())
                && DocumentPublishService.PUBLISHING.equals(publishService.currentPublishStatus(
                        state.getDocumentId(), tenantId))) {
            log.info("生效失败补跑：仅重放后置段 | taskId={} | documentId={}", taskId, state.getDocumentId());
            // state 仍为 FAILED，resumeVectorize 的准入不含 FAILED → 先清错误信息并回到 VECTORIZING 语义由后置段自身推进
            state.setErrorStep(null);
            state.setErrorMsg(null);
            state.setStatus(PipelineStatus.VECTORIZING.name());
            // 人工补跑视为重新给一轮自愈额度；同时状态已离开 FAILED，自愈收敛器的 CAS 自然让路
            state.setRetryCount(0);
            state.setUpdateTime(LocalDateTime.now());
            // updateById 会跳过 null 字段，error_* 必须用 UpdateWrapper 显式写 null，否则补跑后仍残留上轮错误
            stateMapper.updateById(state);
            stateMapper.update(null, clearErrors(taskId));
            submitVectorize(taskId, tenantId);
            return;
        }

        // 全流程重放前必须断言发布态：防止给已审批/已上架的文档重放前置段
        String publishStatus = publishService.currentPublishStatus(state.getDocumentId(), tenantId);
        if (!DocumentPublishService.NONE.equals(publishStatus)
                && !DocumentPublishService.REJECTED.equals(publishStatus)) {
            throw new IllegalStateException("当前发布态不允许全流程重放，请走后置段补跑: publish_status=" + publishStatus);
        }

        // 重建任务：fileRef 取文档落盘路径，快照在请求线程捕获
        Document doc = documentMapper.selectById(state.getDocumentId());
        String fileRef = doc != null ? doc.getFilePath() : null;
        TenantContextSnapshot snapshot = TenantContextSnapshot.captureNow();
        String schema = snapshot.getSchema() != null ? snapshot.getSchema() : TenantContext.getSchema();

        // 更新为 PENDING 交由模板重放
        state.setStatus(PipelineStatus.PENDING.name());
        state.setErrorStep(null);
        state.setErrorMsg(null);
        state.setUpdateTime(LocalDateTime.now());
        stateMapper.updateById(state);
        stateMapper.update(null, clearErrors(taskId));

        PipelineTask task = PipelineTask.builder()
                .taskId(taskId)
                .documentId(state.getDocumentId())
                .tenantId(tenantId)
                .expectedSchema(schema)
                .fileRef(fileRef)
                .fileName(null)
                .tenantSnapshot(snapshot)
                .build();
        executor.submit(task);
        log.info("文档管道任务补跑已提交 | taskId={} | documentId={}", taskId, state.getDocumentId());
    }

    @Override
    public PipelineStatus resumeVectorize(UUID taskId, Long tenantId) {
        DocumentPipelineState state = stateMapper.selectOne(
                new LambdaQueryWrapper<DocumentPipelineState>()
                        .eq(DocumentPipelineState::getTaskId, taskId)
                        .eq(DocumentPipelineState::getTenantId, tenantId));
        if (state == null) {
            throw new IllegalStateException("管道任务不存在或不属于当前租户: " + taskId);
        }
        // 准入判据只有 state.status：投递发生在 approve 事务内，pipeline 线程可能先于事务提交开跑，
        // 此时 markPublishing 尚不可见，校验 publish_status 会必然误失败（§4.3 R13）
        if (!PipelineStatus.PENDING_APPROVAL.name().equals(state.getStatus())
                && !PipelineStatus.VECTORIZING.name().equals(state.getStatus())) {
            throw new IllegalStateException("仅待审批/向量化中的任务可续跑后置段，当前状态=" + state.getStatus());
        }
        Document doc = documentMapper.selectById(state.getDocumentId());
        if (doc == null) {
            throw new IllegalStateException("文档不存在，无法续跑后置段: " + state.getDocumentId());
        }
        TenantContextSnapshot snapshot = TenantContextSnapshot.captureNow();
        String schema = snapshot.getSchema() != null ? snapshot.getSchema() : TenantContext.getSchema();
        PipelineTask task = PipelineTask.builder()
                .taskId(taskId)
                .documentId(state.getDocumentId())
                .tenantId(tenantId)
                .expectedSchema(schema)
                .fileRef(doc.getFilePath())
                .fileName(doc.getFileName())
                .tenantSnapshot(snapshot)
                .build();
        return processor.processPostFlow(task);
    }

    @Override
    public void submitVectorize(UUID taskId, Long tenantId) {
        // 快照必须在调用线程捕获（此时租户上下文有效），worker 线程内再 apply
        TenantContextSnapshot snapshot = TenantContextSnapshot.captureNow();
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            executor.submitPostFlow(taskId, tenantId, snapshot);   // 无事务：直接投递
            return;
        }
        // 必须在 approve 事务提交后投递：事务内投递会让 pipeline 线程读到未提交的发布态，
        // 重则 pipeline 先提交 PUBLISHED、approve 随后提交 PUBLISHING，把状态永久覆盖回「生效中」（§4.5 R13）
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                executor.submitPostFlow(taskId, tenantId, snapshot);   // 拒绝异常原样上抛 → R10 不回滚，交启动补偿 R14
            }
        });
    }

    @Override
    public UUID findTaskIdByDocumentId(Long documentId, Long tenantId) {
        List<DocumentPipelineState> list = stateMapper.selectList(
                new LambdaQueryWrapper<DocumentPipelineState>()
                        .eq(DocumentPipelineState::getDocumentId, documentId)
                        .eq(DocumentPipelineState::getTenantId, tenantId)
                        .orderByDesc(DocumentPipelineState::getCreateTime));
        return list.isEmpty() ? null : list.get(0).getTaskId();
    }

    @Override
    public void prepareForResubmit(UUID taskId, Long tenantId) {
        DocumentPipelineState state = stateMapper.selectOne(
                new LambdaQueryWrapper<DocumentPipelineState>()
                        .eq(DocumentPipelineState::getTaskId, taskId)
                        .eq(DocumentPipelineState::getTenantId, tenantId));
        // state 缺失只可能出现在管道功能上线前的历史文档：送审不依赖 state，静默跳过
        if (state == null) {
            return;
        }
        PipelineStatus current = PipelineStatus.valueOf(state.getStatus());
        // 只复位终态：非终态属首轮在途或补偿管辖范围，改写会干扰悬空判断
        if (!current.isTerminal()) {
            return;
        }
        state.setStatus(PipelineStatus.PENDING_APPROVAL.name());
        state.setErrorStep(null);
        state.setErrorMsg(null);
        state.setUpdateTime(LocalDateTime.now());
        stateMapper.updateById(state);
        stateMapper.update(null, clearErrors(taskId));
        log.info("重新送审复位管道状态 | taskId={} | documentId={} | {} -> PENDING_APPROVAL",
                taskId, state.getDocumentId(), current);
    }

    /**
     * 清空 error_step / error_msg。
     *
     * <p>updateById 默认跳过 null 字段，直接 setErrorStep(null) 不会写库，
     * 必须用 UpdateWrapper 的 set 显式置空，否则复位/补跑后仍残留上一轮错误。</p>
     *
     * <p>用列名字符串而非 Lambda：LambdaUpdateWrapper 依赖 TableInfo 的 lambda 缓存，
     * 纯 Mockito 单测（不启动 MyBatis）里未注册会抛 "can not find lambda cache"。</p>
     */
    private UpdateWrapper<DocumentPipelineState> clearErrors(UUID taskId) {
        return new UpdateWrapper<DocumentPipelineState>()
                .eq("task_id", taskId)
                .set("error_step", null)
                .set("error_msg", null);
    }

    private String suffixOf(String fileName) {
        if (fileName != null) {
            int dot = fileName.lastIndexOf('.');
            if (dot >= 0) {
                return fileName.substring(dot); // 含点，如 ".txt"
            }
        }
        return "";
    }
}