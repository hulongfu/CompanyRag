package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface WorkflowInstanceMapper extends BaseMapper<WorkflowInstance> {

    /**
     * 预取实例主键。thread_id 依赖实例 id（{@code wf:{tenantId}:{instanceId}}）且列上有 NOT NULL，
     * 因此不能「先插空 thread_id 再回填」——首次 insert 就会违反约束。序列名走 regclass，
     * 由 search_path 解析到当前租户 schema 的序列。
     */
    @Select("SELECT nextval('workflow_instance_id_seq'::regclass)")
    Long nextInstanceId();
}
