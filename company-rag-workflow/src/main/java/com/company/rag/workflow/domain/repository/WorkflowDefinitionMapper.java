package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.WorkflowDefinition;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

@Mapper
public interface WorkflowDefinitionMapper extends BaseMapper<WorkflowDefinition> {

    /** 当前租户全部定义（RLS 兜底，SQL 不写 tenant_id 条件也无法越权） */
    @Select("SELECT * FROM workflow_definition ORDER BY updated_at DESC")
    List<WorkflowDefinition> selectAllForTenant();

    @Select("SELECT * FROM workflow_definition WHERE graph_id = #{graphId}")
    WorkflowDefinition selectByGraphId(@Param("graphId") String graphId);

    /** 分页列表（工程未注册 MP 分页插件，手写 LIMIT/OFFSET + 独立 count） */
    @Select("SELECT * FROM workflow_definition ORDER BY updated_at DESC LIMIT #{limit} OFFSET #{offset}")
    List<WorkflowDefinition> selectPageForTenant(@Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM workflow_definition")
    long countForTenant();
}
