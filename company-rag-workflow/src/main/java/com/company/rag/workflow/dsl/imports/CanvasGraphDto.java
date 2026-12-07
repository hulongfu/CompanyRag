package com.company.rag.workflow.dsl.imports;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import java.util.Map;

/**
 * 外部工作流画布导出的 JSON 镜像（my-ai-workflow 的 {@code CanvasGraph} 契约）。
 *
 * <p>只用于反序列化外部画布导出的图，不进入运行时。字段与 {@code types/graph.ts} 的
 * {@code CanvasGraph / CanvasNode / CanvasEdge} 逐字段对齐：节点带 position 与 data，
 * 边带 sourceHandle（normal / error / condition:key）。</p>
 *
 * <p>用 record + Jackson 的无参构造兼容需要时，这里用普通类 + getter/setter 保证反序列化稳定。
 * 不复用 CompanyRag 的 {@code GraphSpec} —— 两者结构不同（data vs config、有无 position），
 * 混用会让转换层的边界消失。</p>
 *
 * <p><b>未知字段必须宽容</b>：源系统三个 record 均标注 {@code @JsonIgnoreProperties(ignoreUnknown = true)}
 * （{@code CanvasGraphDTO:13 / WorkflowNode:13 / WorkflowEdge:14}），且 {@code exportGraph.ts} 只承诺
 * 「输出只包含 DTO 字段」，并不承诺画布/后端不会再带 layout、selected、markerEnd 等额外键。
 * 本镜像若比源契约更严，多一个字段就会让整次导入 400；故三层都沿用源系统的宽容策略。
 * 真正缺失的语义字段仍由 {@link CanvasGraphImporter} 的 null 检查与 warnings 兜底，不靠 Jackson 拦截。</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class CanvasGraphDto {

    private String workflowId;
    private String name;
    private int version;
    private List<CanvasNodeDto> nodes;
    private List<CanvasEdgeDto> edges;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CanvasNodeDto {
        private String id;
        private String type;
        private Map<String, Object> position;
        private Map<String, Object> data;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getType() { return type; }
        public void setType(String type) { this.type = type; }
        public Map<String, Object> getPosition() { return position; }
        public void setPosition(Map<String, Object> position) { this.position = position; }
        public Map<String, Object> getData() { return data; }
        public void setData(Map<String, Object> data) { this.data = data; }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CanvasEdgeDto {
        private String id;
        private String source;
        private String target;
        private String sourceHandle;
        private Map<String, Object> condition;

        public String getId() { return id; }
        public void setId(String id) { this.id = id; }
        public String getSource() { return source; }
        public void setSource(String source) { this.source = source; }
        public String getTarget() { return target; }
        public void setTarget(String target) { this.target = target; }
        public String getSourceHandle() { return sourceHandle; }
        public void setSourceHandle(String sourceHandle) { this.sourceHandle = sourceHandle; }
        public Map<String, Object> getCondition() { return condition; }
        public void setCondition(Map<String, Object> condition) { this.condition = condition; }
    }

    public String getWorkflowId() { return workflowId; }
    public void setWorkflowId(String workflowId) { this.workflowId = workflowId; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public int getVersion() { return version; }
    public void setVersion(int version) { this.version = version; }
    public List<CanvasNodeDto> getNodes() { return nodes; }
    public void setNodes(List<CanvasNodeDto> nodes) { this.nodes = nodes; }
    public List<CanvasEdgeDto> getEdges() { return edges; }
    public void setEdges(List<CanvasEdgeDto> edges) { this.edges = edges; }
}
