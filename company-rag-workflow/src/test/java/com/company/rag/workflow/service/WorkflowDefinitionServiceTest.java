package com.company.rag.workflow.service;

import com.company.rag.common.event.WorkflowDefinitionChangedEvent;
import com.company.rag.common.exception.BizException;
import com.company.rag.tenant.context.TenantContext;
import com.company.rag.workflow.domain.model.ApproverGroup;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import com.company.rag.workflow.domain.repository.ApproverGroupMapper;
import com.company.rag.workflow.domain.repository.WorkflowDefinitionMapper;
import com.company.rag.workflow.dsl.GraphSpecValidator;
import com.company.rag.workflow.dsl.WorkflowHttpClient;
import com.company.rag.workflow.dsl.WorkflowLlmClient;
import com.company.rag.workflow.dsl.handler.ConditionNodeHandler;
import com.company.rag.workflow.dsl.handler.EndNodeHandler;
import com.company.rag.workflow.dsl.handler.HttpNodeHandler;
import com.company.rag.workflow.dsl.handler.InterruptNodeHandler;
import com.company.rag.workflow.dsl.handler.LlmNodeHandler;
import com.company.rag.workflow.dsl.handler.SetVarNodeHandler;
import com.company.rag.workflow.dsl.handler.StartNodeHandler;
import com.company.rag.workflow.dsl.handler.TemplateNodeHandler;
import com.company.rag.workflow.engine.WorkflowGraphRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 关键点：graphId 撞内置图必须拒绝（否则租户定义永远不生效——内置 defs 优先于租户缓存）；
 * 事件必须在事务提交后才发（回滚了还通知失效 = 幽灵失效）；
 * 事件必须自带 tenantId（监听线程无 TenantContext）。
 */
class WorkflowDefinitionServiceTest {

    private WorkflowDefinitionMapper mapper;
    private WorkflowGraphRegistry registry;
    private ApplicationEventPublisher publisher;
    private ApproverGroupMapper groupMapper;
    private WorkflowDefinitionService service;

    @BeforeEach
    void setUp() {
        mapper = mock(WorkflowDefinitionMapper.class);
        registry = mock(WorkflowGraphRegistry.class);
        publisher = mock(ApplicationEventPublisher.class);
        groupMapper = mock(ApproverGroupMapper.class);
        service = new WorkflowDefinitionService(mapper,
                // knownTypes 取真实 handler SPI，避免测试用手写字符串集合与生产漂移
                new GraphSpecValidator(List.of(
                        new StartNodeHandler(), new EndNodeHandler(), new InterruptNodeHandler(),
                        new TemplateNodeHandler(), new SetVarNodeHandler(), new ConditionNodeHandler(),
                        new LlmNodeHandler(mock(WorkflowLlmClient.class)),
                        new HttpNodeHandler(mock(WorkflowHttpClient.class)))),
                registry, publisher, new ObjectMapper(), groupMapper);
        TenantContext.setTenantId(1L);
        TransactionSynchronizationManager.setActualTransactionActive(true);
        TransactionSynchronizationManager.initSynchronization();
    }

    @AfterEach
    void tearDown() {
        TenantContext.clear();
        TransactionSynchronizationManager.clearSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    /** 能通过 GraphSpecValidator 的最小 serial 图：start → llm → end */
    private static final String VALID_SPEC = """
            {"nodes":[{"id":"start_1","type":"start","name":"开始","config":{}},\
            {"id":"llm_1","type":"llm","name":"总结","config":{"userPrompt":"请总结：{{input.text}}"}},\
            {"id":"end_1","type":"end","name":"结束","config":{"outputVariable":"llm_1_output"}}],\
            "edges":[{"id":"e1","source":"start_1","target":"llm_1"},\
            {"id":"e2","source":"llm_1","target":"end_1"}]}""";

    private WorkflowDefinition validDto(String graphId) {
        WorkflowDefinition dto = new WorkflowDefinition();
        dto.setGraphId(graphId);
        dto.setName("总结流程");
        dto.setDescription("对输入文本做一次 LLM 总结，需要传入待总结文本时使用");
        dto.setInputSchema("{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}}}");
        dto.setSpecJson(VALID_SPEC);
        return dto;
    }

    private WorkflowDefinition existing(Long id, String graphId, String status) {
        WorkflowDefinition e = new WorkflowDefinition();
        e.setId(id);
        e.setTenantId(1L);
        e.setGraphId(graphId);
        e.setName("已存在流程");
        e.setDescription("已存在的描述");
        e.setInputSchema("{\"type\":\"object\"}");
        e.setSpecJson(VALID_SPEC);
        e.setStatus(status);
        e.setCreatedAt(LocalDateTime.now());
        e.setUpdatedAt(LocalDateTime.now());
        return e;
    }

    private static ApproverGroup group(Long id, String name) {
        ApproverGroup g = new ApproverGroup();
        g.setId(id);
        g.setTenantId(1L);
        g.setName(name);
        return g;
    }

    /** start → interrupt(approverGroup=groupId) → end */
    private WorkflowDefinition validDtoWithGroup(String graphId, String groupId) {
        WorkflowDefinition dto = validDto(graphId);
        dto.setSpecJson("""
                {"nodes":[{"id":"start_1","type":"start","name":"开始","config":{}},\
                {"id":"g1","type":"interrupt","name":"财务审批","config":{"approverGroup":%s}},\
                {"id":"end_1","type":"end","name":"结束","config":{"outputVariable":"g1_output"}}],\
                "edges":[{"id":"e1","source":"start_1","target":"g1"},\
                {"id":"e2","source":"g1","target":"end_1"}]}""".formatted(groupId));
        return dto;
    }

    /** 触发已注册的事务同步回调，模拟「事务真的提交了」 */
    private void fireAfterCommit() {
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);
    }

    @Test
    void createRejectsBuiltinGraphIdCollision() {
        // 内置 defs 是全局命名空间且查找优先于租户级 def：撞名的租户定义永远读不到
        when(registry.hasDef("demo-approval")).thenReturn(true);

        assertThatThrownBy(() -> service.create(validDto("demo-approval")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("内置")
                .hasMessageContaining("demo-approval");

        verify(mapper, never()).insert(any(WorkflowDefinition.class));
        verify(publisher, never()).publishEvent(any());
    }

    @Test
    void createRejectsInvalidSpecBeforeInsert() {
        WorkflowDefinition dto = validDto("wf-x");
        dto.setSpecJson("{\"nodes\":[],\"edges\":[]}");   // 无 start / 无 end

        assertThatThrownBy(() -> service.create(dto))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("校验失败");

        verify(mapper, never()).insert(any(WorkflowDefinition.class));
        verify(publisher, never()).publishEvent(any());
    }

    @Test
    void createPublishesEventAfterCommitWithTenantId() {
        WorkflowDefinition created = service.create(validDto("wf-x"));

        assertThat(created.getTenantId()).isEqualTo(1L);
        assertThat(created.getStatus()).isEqualTo("DISABLED");   // 新建默认停用，显式启用才暴露给 LLM
        verify(mapper).insert(any(WorkflowDefinition.class));
        // 未提交绝不能发事件：回滚后通知失效会打断正在跑的实例（幽灵失效）
        verify(publisher, never()).publishEvent(any());

        fireAfterCommit();

        ArgumentCaptor<WorkflowDefinitionChangedEvent> captor =
                ArgumentCaptor.forClass(WorkflowDefinitionChangedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getTenantId()).isEqualTo(1L);   // 监听线程无 TenantContext
        assertThat(captor.getValue().getGraphId()).isEqualTo("wf-x");
        assertThat(captor.getValue().getChangeType()).isEqualTo(WorkflowDefinitionChangedEvent.ChangeType.CREATED);
    }

    @Test
    void updateRejectsMissingAndKeepsGraphIdImmutable() {
        when(mapper.selectById(99L)).thenReturn(null);
        assertThatThrownBy(() -> service.update(99L, validDto("wf-x")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("99");

        WorkflowDefinition existing = existing(1L, "wf-old", "DISABLED");
        when(mapper.selectById(1L)).thenReturn(existing);
        WorkflowDefinition hacked = validDto("wf-hacked");   // 入参试图改 graphId

        service.update(1L, hacked);

        ArgumentCaptor<WorkflowDefinition> captor = ArgumentCaptor.forClass(WorkflowDefinition.class);
        verify(mapper).updateById(captor.capture());
        // graphId 参与运行实例 threadId，改了会让在跑的实例指向另一张图 → 必须沿用原值
        assertThat(captor.getValue().getGraphId()).isEqualTo("wf-old");
        assertThat(captor.getValue().getName()).isEqualTo("总结流程");
    }

    @Test
    void updateRejectsInvalidSpecAndPublishesUpdatedAfterCommit() {
        when(mapper.selectById(1L)).thenReturn(existing(1L, "wf-x", "DISABLED"));
        WorkflowDefinition broken = validDto("wf-x");
        broken.setSpecJson("{\"nodes\":[{\"id\":\"start_1\",\"type\":\"start\"}],\"edges\":[]}");

        assertThatThrownBy(() -> service.update(1L, broken))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("校验失败");
        verify(mapper, never()).updateById(any(WorkflowDefinition.class));

        service.update(1L, validDto("wf-x"));
        fireAfterCommit();

        ArgumentCaptor<WorkflowDefinitionChangedEvent> captor =
                ArgumentCaptor.forClass(WorkflowDefinitionChangedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getChangeType()).isEqualTo(WorkflowDefinitionChangedEvent.ChangeType.UPDATED);
        assertThat(captor.getValue().getGraphId()).isEqualTo("wf-x");
    }

    @Test
    void toggleFlipsStatusAndPublishesToggled() {
        WorkflowDefinition existing = existing(1L, "wf-x", "ENABLED");
        when(mapper.selectById(1L)).thenReturn(existing);

        WorkflowDefinition result = service.toggle(1L);

        ArgumentCaptor<WorkflowDefinition> captor = ArgumentCaptor.forClass(WorkflowDefinition.class);
        verify(mapper).updateById(captor.capture());
        assertThat(captor.getValue().getStatus()).isEqualTo("DISABLED");
        assertThat(result.getStatus()).isEqualTo("DISABLED");
        verify(publisher, never()).publishEvent(any());

        fireAfterCommit();

        ArgumentCaptor<WorkflowDefinitionChangedEvent> eventCaptor =
                ArgumentCaptor.forClass(WorkflowDefinitionChangedEvent.class);
        verify(publisher).publishEvent(eventCaptor.capture());
        assertThat(eventCaptor.getValue().getChangeType()).isEqualTo(WorkflowDefinitionChangedEvent.ChangeType.TOGGLED);
        assertThat(eventCaptor.getValue().getTenantId()).isEqualTo(1L);
    }

    @Test
    void deleteRemovesAndPublishesDeleted() {
        when(mapper.selectById(1L)).thenReturn(existing(1L, "wf-x", "ENABLED"));

        service.delete(1L);

        verify(mapper).deleteById(1L);
        verify(publisher, never()).publishEvent(any());

        fireAfterCommit();

        ArgumentCaptor<WorkflowDefinitionChangedEvent> captor =
                ArgumentCaptor.forClass(WorkflowDefinitionChangedEvent.class);
        verify(publisher).publishEvent(captor.capture());
        assertThat(captor.getValue().getChangeType()).isEqualTo(WorkflowDefinitionChangedEvent.ChangeType.DELETED);
        assertThat(captor.getValue().getGraphId()).isEqualTo("wf-x");
    }

    @Test
    void missingTenantContextRejected() {
        TenantContext.clear();

        assertThatThrownBy(() -> service.create(validDto("wf-x")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("WorkflowDefinitionService");

        verify(mapper, never()).insert(any(WorkflowDefinition.class));
    }

    @Test
    void createRejectsDuplicateGraphIdInTenant() {
        when(mapper.selectByGraphId("wf-x")).thenReturn(existing(7L, "wf-x", "ENABLED"));

        assertThatThrownBy(() -> service.create(validDto("wf-x")))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("wf-x");

        verify(mapper, never()).insert(any(WorkflowDefinition.class));
    }

    @Test
    void createRejectsBlankLlmFacingFields() {
        // description / input_schema 是 LLM 选流程与生成入参的唯一依据，缺失必须拒绝而非静默停用
        WorkflowDefinition noDesc = validDto("wf-x");
        noDesc.setDescription("   ");
        assertThatThrownBy(() -> service.create(noDesc))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("description");

        WorkflowDefinition badSchema = validDto("wf-x");
        badSchema.setInputSchema("{not json");
        assertThatThrownBy(() -> service.create(badSchema))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("input_schema");

        WorkflowDefinition arraySchema = validDto("wf-x");
        arraySchema.setInputSchema("[1,2]");
        assertThatThrownBy(() -> service.create(arraySchema))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("input_schema");

        verify(mapper, never()).insert(any(WorkflowDefinition.class));
    }

    @Test
    void listUsesManualPagingWithIPageKeys() {
        when(mapper.countForTenant()).thenReturn(3L);
        when(mapper.selectPageForTenant(anyInt(), anyInt())).thenReturn(List.of(existing(1L, "wf-x", "ENABLED")));

        Map<String, Object> page = service.list(0, 500);   // 越界入参必须被夹住

        verify(mapper).selectPageForTenant(100, 0);
        assertThat(page).containsOnlyKeys("records", "total", "size", "current");
        assertThat(page.get("total")).isEqualTo(3L);
        assertThat(page.get("size")).isEqualTo(100);
        assertThat(page.get("current")).isEqualTo(1);
    }

    @Test
    void readsDoNotWriteOrPublish() {
        when(mapper.selectById(1L)).thenReturn(existing(1L, "wf-x", "ENABLED"));
        when(mapper.selectByGraphId("wf-x")).thenReturn(existing(1L, "wf-x", "ENABLED"));

        assertThat(service.getById(1L).getGraphId()).isEqualTo("wf-x");
        assertThat(service.getByGraphId("wf-x").getGraphId()).isEqualTo("wf-x");

        verify(mapper, never()).insert(any(WorkflowDefinition.class));
        verify(mapper, never()).updateById(any(WorkflowDefinition.class));
        verify(publisher, never()).publishEvent(any());
    }

    /** 带合法 approverGroup 的定义必须能保存（规则 3 改写后的主路径） */
    @Test
    void createAcceptsInterruptNodeWithExistingApproverGroup() {
        when(groupMapper.selectById(7L)).thenReturn(group(7L, "财务组"));
        service.create(validDtoWithGroup("wf-group", "7"));
        verify(mapper).insert(any(WorkflowDefinition.class));
    }

    /** 分组已被删除后再保存：拒绝，不得静默落一个必然全员 403 的定义 */
    @Test
    void createRejectsMissingApproverGroup() {
        when(groupMapper.selectById(7L)).thenReturn(null);
        BizException ex = assertThrows(BizException.class,
                () -> service.create(validDtoWithGroup("wf-gone", "7")));
        assertEquals(400, ex.getCode());
        assertTrue(ex.getMessage().contains("7"), "错误文案必须给出组 id（spec §4.2）");
        verify(mapper, never()).insert(any(WorkflowDefinition.class));
    }

    /** 引用他租户分组 id：RLS 会让 selectById 查不到，必须表现为拒绝而不是静默放行 */
    @Test
    void createRejectsCrossTenantApproverGroup() {
        when(groupMapper.selectById(7L)).thenReturn(null);   // RLS 下他租户分组即「查不到」
        assertThrows(BizException.class, () -> service.create(validDtoWithGroup("wf-cross", "7")));
    }
}
