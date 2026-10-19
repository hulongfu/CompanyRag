package com.company.rag.workflow.domain.repository;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.company.rag.workflow.domain.model.WorkflowInstance;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface WorkflowInstanceMapper extends BaseMapper<WorkflowInstance> {
}
