package com.company.rag.workflow.service;

import com.company.rag.common.event.WorkflowDefinitionChangedEvent;
import com.company.rag.common.event.WorkflowDefinitionChangedEvent.ChangeType;
import com.company.rag.common.exception.BizException;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.ApproverGroupMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.dsl.DslConfigKeys;
import com.company.rag.workflow.dsl.GraphSpec;
import com.company.rag.workflow.dsl.GraphSpecValidator;
import com.company.rag.workflow.dsl.NodeSpec;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 租户自建工作流定义（workflow_definition）的<b>唯一写入口</b>：CRUD + 启停 + 保存期校验 + 变更后发事件。
 *
 * <p>三条不可让的语义：</p>
 * <ol>
 *   <li><b>graphId 撞内置图保存期拒绝</b>：{@link WorkflowGraphRegistry} 的取定义顺序是
 *       「内置 defs（全局命名空间）→ 租户级 def」，撞名的租户定义永远读不到，静默落库等于
 *       给租户一个永远不生效的假开关，必须在保存期就拒绝。</li>
 *   <li><b>变更事件只在事务提交后发</b>：回滚了还通知失效 = 幽灵失效，会把正在跑的实例的图缓存
 *       凭空清掉（甚至让 rag 侧 ReactAgent 实例白白重建）。</li>
 *   <li><b>事件自带 tenantId</b>：监听方（rag 侧失效 ReactAgent）可能在非请求线程执行，
 *       拿不到 {@link TenantContext}（ThreadLocal），租户只能随事件传递。</li>
 * </ol>
 *
 * <p><b>租户隔离</b>：靠 PostgreSQL RLS（{@code sql/migrations/V7__workflow_definition.sql} 的
 * policy），因此所有 SQL 都不写 {@code tenant_id} 条件也无法越权。但<b>写路径仍显式落
 * tenant_id 列</b>：RLS 的 {@code WITH CHECK (tenant_id = current_tenant_id())} 依赖该列有值，
 * 不写就是插入被 policy 拒绝（而不是「少一列」）。生产环境该结构变更需 DBA 以 superuser 手动执行
 * V7（Flyway 已 exclude），否则本服务的每次读写都会 relation does not exist。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class WorkflowDefinitionService {

    private static final String STATUS_ENABLED = "ENABLED";
    private static final String STATUS_DISABLED = "DISABLED";

    /** 分页 size 上限：DSL 体积（spec_json）大，不给前端一次拉全量的机会 */
    private static final int MAX_PAGE_SIZE = 100;

    private final WorkflowDefinitionMapper definitionMapper;
    private final GraphSpecValidator validator;
    private final WorkflowGraphRegistry registry;
    private final ApplicationEventPublisher publisher;
    private final ObjectMapper objectMapper;
    private final ApproverGroupMapper groupMapper;

    /**
     * 新建定义：校验链的顺序即语义优先级（先租户、再必填、再 schema、再撞名、最后 DSL 结构），
     * 越靠前的错误越能一次告诉调用方「该改哪里」，不要把最贵的 DSL 校验放在最前。
     */
    @Transactional
    public WorkflowDefinition create(WorkflowDefinition dto) {
        Long tenantId = requireTenantId();
        String graphId = dto.getGraphId();

        requireNonBlank(graphId, "graphId 不能为空：它是 LLM 选择与调用工作流的唯一标识");
        requireNonBlank(dto.getName(), "name 不能为空：它是 LLM 展示给用户的工作流名称");
        // description / input_schema 是设计 §4.2 里「工作流对 LLM 可见」的唯一依据：
        // description 进工具描述、input_schema 直接作为工具 parameters。留空会让 LLM 只能盲猜，
        // 选错流程或造不出入参，比保存失败更难排查，因此必须在这里挡住。
        requireNonBlank(dto.getDescription(),
                "description 不能为空：LLM 依赖它判断何时选用本工作流");
        requireNonBlank(dto.getInputSchema(),
                "input_schema 不能为空：LLM 依赖它生成本工作流的调用参数");
        validateJsonSchema(dto.getInputSchema());

        // 撞内置名检查必须在租户内查重之前：内置 defs 优先级更高，撞名定义落库后永远不生效
        if (registry.hasDef(graphId)) {
            throw new BizException(409, "graphId 与内置工作流冲突: " + graphId);
        }
        if (definitionMapper.selectByGraphId(graphId) != null) {
            // graph_id 上有租户内唯一索引，这里提前查是为了回可读文案而非裸的约束冲突
            throw new BizException(409, "graphId 已存在: " + graphId);
        }
        validateSpec(dto.getSpecJson());
        // 分组 id 存在性校验单独一步：校验器保持零 DB 依赖（spec §4.2）
        validateApproverGroupsExist(dto.getSpecJson());

        WorkflowDefinition entity = new WorkflowDefinition();
        entity.setTenantId(tenantId);
        entity.setGraphId(graphId);
        entity.setName(dto.getName());
        entity.setDescription(dto.getDescription());
        entity.setInputSchema(dto.getInputSchema());
        entity.setSpecJson(dto.getSpecJson());
        // 新建默认停用：未经人工确认的定义不直接暴露给本租户的 LLM（避免半成品被自动调用）
        entity.setStatus(dto.getStatus() == null || dto.getStatus().isBlank()
                ? STATUS_DISABLED : normalizeStatus(dto.getStatus()));
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        definitionMapper.insert(entity);
        publishAfterCommit(tenantId, graphId, ChangeType.CREATED);
        log.info("[workflow-def] 创建工作流定义 | tenantId={} | graphId={} | status={}",
                tenantId, graphId, entity.getStatus());
        return entity;
    }

    /**
     * 更新定义内容。<b>graphId 不可变</b>：入参 graphId 一律忽略、沿用已存在实体的值。
     *
     * <p>理由：graphId 参与运行实例的 threadId（{@code wf:{tenantId}:{instanceId}} 关联的图键）与
     * 图编译缓存键，允许改等于把一批在跑的实例悄悄指向另一张图，checkpoint 与节点 id 都对不上。</p>
     */
    @Transactional
    public WorkflowDefinition update(Long id, WorkflowDefinition dto) {
        Long tenantId = requireTenantId();
        WorkflowDefinition existing = definitionMapper.selectById(id);
        if (existing == null) {
            throw new BizException(404, "工作流定义不存在: " + id);
        }

        requireNonBlank(dto.getName(), "name 不能为空：它是 LLM 展示给用户的工作流名称");
        requireNonBlank(dto.getDescription(),
                "description 不能为空：LLM 依赖它判断何时选用本工作流");
        requireNonBlank(dto.getInputSchema(),
                "input_schema 不能为空：LLM 依赖它生成本工作流的调用参数");
        validateJsonSchema(dto.getInputSchema());
        validateSpec(dto.getSpecJson());
        // 分组 id 存在性校验单独一步：校验器保持零 DB 依赖（spec §4.2）
        validateApproverGroupsExist(dto.getSpecJson());

        String graphId = existing.getGraphId();
        existing.setName(dto.getName());
        existing.setDescription(dto.getDescription());
        existing.setInputSchema(dto.getInputSchema());
        existing.setSpecJson(dto.getSpecJson());
        if (dto.getStatus() != null && !dto.getStatus().isBlank()) {
            existing.setStatus(normalizeStatus(dto.getStatus()));
        }
        existing.setUpdatedAt(LocalDateTime.now());

        definitionMapper.updateById(existing);
        publishAfterCommit(tenantId, graphId, ChangeType.UPDATED);
        log.info("[workflow-def] 更新工作流定义 | tenantId={} | graphId={} | id={}", tenantId, graphId, id);
        return existing;
    }

    /** 启停翻转：DISABLED 的定义不会被 DynamicGraphDefSource 加载，等同对 LLM 隐藏（不删数据，可回退） */
    @Transactional
    public WorkflowDefinition toggle(Long id) {
        Long tenantId = requireTenantId();
        WorkflowDefinition existing = definitionMapper.selectById(id);
        if (existing == null) {
            throw new BizException(404, "工作流定义不存在: " + id);
        }
        String status = STATUS_ENABLED.equals(existing.getStatus()) ? STATUS_DISABLED : STATUS_ENABLED;
        existing.setStatus(status);
        existing.setUpdatedAt(LocalDateTime.now());

        definitionMapper.updateById(existing);
        publishAfterCommit(tenantId, existing.getGraphId(), ChangeType.TOGGLED);
        log.info("[workflow-def] 启停工作流定义 | tenantId={} | graphId={} | status={}",
                tenantId, existing.getGraphId(), status);
        return existing;
    }

    @Transactional
    public void delete(Long id) {
        Long tenantId = requireTenantId();
        WorkflowDefinition existing = definitionMapper.selectById(id);
        if (existing == null) {
            throw new BizException(404, "工作流定义不存在: " + id);
        }
        definitionMapper.deleteById(id);
        publishAfterCommit(tenantId, existing.getGraphId(), ChangeType.DELETED);
        log.info("[workflow-def] 删除工作流定义 | tenantId={} | graphId={} | id={}",
                tenantId, existing.getGraphId(), id);
    }

    /** 只读：不加 @Transactional，避免只读接口占用连接与事务同步槽位 */
    public WorkflowDefinition getById(Long id) {
        return definitionMapper.selectById(id);
    }

    public WorkflowDefinition getByGraphId(String graphId) {
        return definitionMapper.selectByGraphId(graphId);
    }

    /**
     * 分页列表。工程<b>未注册 MyBatis-Plus 分页插件</b>，必须走 selectPageForTenant + countForTenant
     * 两条语句（插件缺失时 selectPage 会静默返回全量）。
     *
     * <p>返回结构对齐工程既有 IPage 约定的 {@code records/total/size/current}，前端无需适配新字段名。</p>
     */
    public Map<String, Object> list(int page, int pageSize) {
        int current = page <= 0 ? 1 : page;
        int size = Math.min(Math.max(pageSize, 1), MAX_PAGE_SIZE);
        // long 计算：Integer.MAX_VALUE 级页码用 int 相乘会溢出成负 offset（SQL 直接报错）
        long offsetLong = (long) (current - 1) * size;
        int offset = offsetLong > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) offsetLong;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", definitionMapper.selectPageForTenant(size, offset));
        result.put("total", definitionMapper.countForTenant());
        result.put("size", size);
        result.put("current", current);
        return result;
    }

    /**
     * 事务提交后再发事件。回滚路径不会触发 afterCommit，因此不存在「数据没落库但缓存已失效」的幽灵失效。
     * 无事务同步（如脚本/单测直调）时立即发布，保证事件不丢。
     */
    private void publishAfterCommit(Long tenantId, String graphId, ChangeType type) {
        WorkflowDefinitionChangedEvent event = new WorkflowDefinitionChangedEvent(this, tenantId, graphId, type);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publisher.publishEvent(event);
                }
            });
        } else {
            publisher.publishEvent(event);
        }
    }

    /**
     * 租户上下文缺失即拒绝：写路径没有租户兜底可用，落到 null tenant_id 会被 RLS WITH CHECK 拒绝。
     *
     * <p>写方法统一用它取 tenantId 随事件下发：RLS 已保证 selectById 只能取到本租户的行，
     * 故行上的 tenant_id 与上下文 tenantId 恒等，无需再回读实体。</p>
     */
    private static Long requireTenantId() {
        Long tenantId = TenantContext.getTenantId();
        if (tenantId == null) {
            throw new IllegalStateException(
                    "tenantId required for workflow definition write (WorkflowDefinitionService)");
        }
        return tenantId;
    }

    /**
     * 第一期只校验 JSON 结构合法性（能解析且根节点是 object）。
     * 严格 JSON Schema 语义校验（关键字合法性、类型收敛）留待后续，但「不是 object」必须先拒——
     * 非 object 根节点无法转成工具 parameters，LLM 侧会直接构造失败。
     */
    private void validateJsonSchema(String inputSchema) {
        boolean invalid;
        try {
            JsonNode node = objectMapper.readTree(inputSchema);
            invalid = !node.isObject();
        } catch (Exception e) {
            invalid = true;
        }
        if (invalid) {
            throw new BizException(400,
                    "input_schema 必须是合法的 JSON Object：LLM 依赖它生成本工作流的调用参数");
        }
    }

    private void validateSpec(String specJson) {
        List<String> errors = validator.validate(parseSpec(specJson));
        if (!errors.isEmpty()) {
            throw new BizException(400, "工作流定义校验失败：" + String.join("；", errors));
        }
    }

    /**
     * 校验 spec 内所有 interrupt 节点引用的 approverGroup 在本租户真实存在。
     *
     * <p>不放进 GraphSpecValidator 的理由：那会给纯结构校验器引入 DB 依赖。
     * 查不到即拒绝 —— RLS 下他租户分组与已删分组同样表现为查不到，两者都必须拒绝：
     * 静默放行会产出一个必然全员 403 的定义，且分组分支无 admin 兜底，单子直接卡死。</p>
     */
    private void validateApproverGroupsExist(String specJson) {
        GraphSpec spec = parseSpec(specJson);
        if (spec.nodes() == null) {
            return;
        }
        for (NodeSpec node : spec.nodes()) {
            if (node == null || !DslConfigKeys.TYPE_INTERRUPT.equals(node.type())
                    || node.config() == null) {
                continue;
            }
            Object raw = node.config().get(DslConfigKeys.CONFIG_APPROVER_GROUP);
            if (raw == null || String.valueOf(raw).isBlank()) {
                continue;   // 未配分组：走角色分支，由规则 3 负责「二者恰居其一」
            }
            long groupId;
            try {
                groupId = raw instanceof Number n ? n.longValue()
                        : Long.parseLong(String.valueOf(raw).trim());
            } catch (NumberFormatException e) {
                throw new BizException(400, "节点 " + node.id() + " 的 approverGroup 不是合法的分组 id：" + raw);
            }
            if (groupMapper.selectById(groupId) == null) {
                throw new BizException(400, "审批分组不存在：id=" + groupId + "（节点 " + node.id() + "）");
            }
        }
    }

    private GraphSpec parseSpec(String specJson) {
        if (specJson == null || specJson.isBlank()) {
            throw new BizException(400, "spec_json 不能为空");
        }
        try {
            return objectMapper.readValue(specJson, GraphSpec.class);
        } catch (Exception e) {
            throw new BizException(400, "spec_json 不是合法 JSON: " + e.getMessage());
        }
    }

    private static String normalizeStatus(String status) {
        return STATUS_ENABLED.equalsIgnoreCase(status.trim()) ? STATUS_ENABLED : STATUS_DISABLED;
    }

    private static void requireNonBlank(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new BizException(400, message);
        }
    }
}
