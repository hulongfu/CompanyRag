package com.company.rag.workflow.dsl.imports;

import com.company.rag.workflow.dsl.DslConfigKeys;
import com.company.rag.workflow.dsl.EdgeSpec;
import com.company.rag.workflow.dsl.GraphSpec;
import com.company.rag.workflow.dsl.NodeSpec;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 外部画布 JSON（my-ai-workflow 的 {@code CanvasGraph}）→ CompanyRag {@code GraphSpec} 的纯转换器。
 *
 * <p>定位：外部工程画流程图，本转换器把它「编译」成 CompanyRag 可保存的执行件。
 * 两个模型的差异与处置原则：</p>
 * <ul>
 *   <li><b>结构</b>：外部节点是 {@code {id,type,position,data}}，CompanyRag 是 {@code {id,type,name,config}}；
 *       position 被丢弃（GraphSpec 无坐标字段）——这是单向转换，不可从 GraphSpec 还原画布。</li>
 *   <li><b>类型</b>：外部 catalog 共 14 类，9 类精确映射（start/end/llm/setvariable/http/tool/rag/human/condition），
 *       5 类降级占位（input/output/classifier/merge/textprocess）并登记警告；
 *       <b>classifier（模型分类）无等价节点</b>，降级为 template 占位 + 强警告，必须人工改写为 condition，
 *       绝不伪装成可执行的分类节点。</li>
 *   <li><b>条件边</b>：仅 {@code condition} 类型的节点支持 {@code condition:<key>} → {@code case_0..case_n}
 *       （按 branches 声明顺序重编号）+ normal → {@code else}。外部审批门 human 也有
 *       {@code condition:approved/rejected} 出边，但 CompanyRag 的 interrupt 不带 case 路由，
 *       这类边一律降级为普通边并警告改写为 interrupt 后接 condition + {@code {{approved}}} 判定；
 *       classifier 同理。结构化 rules[] 尽力映射成 SpEL（eq/neq/gt/…/contains/startsWith/…），
 *       语义等价性不保证，警告明确「不改则恒走 else」。</li>
 *   <li><b>审批人</b>：外部 {@code approvalRoles:[finance]} 是业务角色且自报，CompanyRag 账号只有
 *       admin/user/viewer 权限角色。转换产出 {@code approverGroup:""} 占位并登记警告，
 *       由管理员导入后在 specJson 里填本租户真实分组 id——保存期先由 GraphSpecValidator 规则 3
 *       拒绝空占位，再由 validateApproverGroupsExist 校验 id 在本租户真实存在。</li>
 *   <li><b>入参</b>：外部 {@code {{currentInput}}} 是引擎保留的「本次流转输入」，CompanyRag 无此内置键；
 *       重写为 {@code {{input.currentInput}}}。建议 inputSchema 按<b>运行期真实渲染键</b>（见
 *       {@link #RENDERED_KEYS}）扫描 {@code {{input.X}}}，而非扫全部 config——迁移辅助字段
 *       （start.params / ops / inputTemplate / sources 等）运行期不读，混进来会污染工具 schema。
 *       点分引用如 {@code {{input.a.b}}} 把 head 声明为 object 并保留完整路径告警；
 *       否则 validator 只看 head=input 会 0-error 放行、运行期恒空串。</li>
 *   <li><b>http 头</b>：外部 headersTemplate 是「每行 Key: Value」字符串，按行解析成 Map——
 *       HttpNodeHandler 只认 Map，原样透传 String 会被静默忽略。</li>
 * </ul>
 *
 * <p>输出 {@link Result} 含 specJson 与 warnings 清单；调用方必须把 warnings 展示给管理员，
 * 不允许只取 specJson 静默保存。</p>
 */
public final class CanvasGraphImporter {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CanvasGraphImporter() {
    }

    /**
     * 转换结果：specJson 是 Product 可直接粘进定义页的文本；warnings 必须人工处理。
     *
     * <p>{@code suggestedInputSchema} 由外部 start.params 与转换产物里运行期真正渲染的
     * {@code {{input.X}}} 引用汇总而成——CompanyRag 的 {@code {{input.*}}} 取值完全来自调用方按
     * inputSchema 传入的 params，漏声明任何一个被引用键都会让该引用在运行期恒为空串
     * （validator 发现不了）。建议值仍需管理员核对，不落库。</p>
     */
    public record Result(String specJson, List<String> warnings, String suggestedInputSchema) {
    }

    /** 外部类型 → CompanyRag 类型。null 表示无精确对应，走 fallbackType 并警告。 */
    private static final Map<String, String> TYPE_MAP = Map.ofEntries(
            Map.entry("start", "start"),
            Map.entry("end", "end"),
            Map.entry("llm", "llm"),
            Map.entry("setvariable", "setvar"),
            Map.entry("http", "http"),
            Map.entry("tool", "tool"),
            Map.entry("rag", "knowledge"),
            Map.entry("human", "interrupt"),
            Map.entry("condition", "condition"),
            // 外部专属类型（5 类）：映射到最接近的语义，转换时登记警告
            Map.entry("input", "template"),
            Map.entry("output", "template"),
            // classifier 是模型分类，CompanyRag 无等价执行节点；降级为 template 占位并强警告，
            // 绝不产出「看似可执行的 condition」让管理员误以为分类语义已 preserved
            Map.entry("classifier", "template"),
            Map.entry("merge", "template"),
            Map.entry("textprocess", "template")
    );

    /**
     * 执行转换。输入是外部画布导出的完整 JSON 文本（含 workflowId/name/nodes/edges/version）。
     */
    public static Result convert(String canvasJson) {
        if (canvasJson == null || canvasJson.isBlank()) {
            throw new IllegalArgumentException("画布 JSON 不能为空");
        }
        CanvasGraphDto graph;
        try {
            graph = MAPPER.readValue(canvasJson, CanvasGraphDto.class);
        } catch (Exception e) {
            throw new IllegalArgumentException("画布 JSON 解析失败：" + e.getMessage(), e);
        }
        if (graph.getNodes() == null || graph.getEdges() == null) {
            throw new IllegalArgumentException("画布 JSON 缺少 nodes 或 edges");
        }

        List<String> warnings = new ArrayList<>();
        List<NodeSpec> nodes = new ArrayList<>();
        // 外部 id → 目标类型，用于条件边重编号与变量引用重写
        Map<String, String> typeById = new LinkedHashMap<>();
        // 外部 setvariable/setvar 节点 id → 其声明的变量名集合（重写 {{id.var}} → {{var}} 用）
        Map<String, Set<String>> setVarKeysByNode = new LinkedHashMap<>();
        // condition 节点 id → branchKey→case_i 映射（按 branches 声明顺序）
        Map<String, Map<String, String>> branchMap = new LinkedHashMap<>();

        // 预扫描：先建立 id→type 与 setvar 变量表，变量重写需要全局视野（可能前向引用）
        for (CanvasGraphDto.CanvasNodeDto n : graph.getNodes()) {
            String targetType = TYPE_MAP.get(n.getType());
            if (targetType == null) continue;
            typeById.put(n.getId(), targetType);
            Map<String, Object> data = n.getData() == null ? Map.of() : n.getData();
            Set<String> keys = new LinkedHashSet<>();
            Object assignments = firstPresent(data, "assignments", "variables");
            if (assignments instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m && m.get("name") != null) {
                        keys.add(String.valueOf(m.get("name")));
                    }
                }
            } else if (assignments instanceof Map<?, ?> m) {
                m.keySet().stream().filter(k -> k instanceof String).forEach(k -> keys.add(String.valueOf(k)));
            }
            setVarKeysByNode.put(n.getId(), keys);
        }

        for (CanvasGraphDto.CanvasNodeDto n : graph.getNodes()) {
            String extType = n.getType();
            String targetType = TYPE_MAP.get(extType);
            if (targetType == null) {
                warnings.add("节点 " + n.getId() + " 的类型 '" + extType + "' 不在映射表内，已跳过（请人工补入 specJson）");
                continue;
            }
            Map<String, Object> data = n.getData() == null ? Map.of() : n.getData();
            String label = data.get("label") instanceof String s ? s : null;
            Map<String, Object> config = buildConfig(extType, targetType, n.getId(), data, warnings);
            // 变量引用命名空间不同：外部 {{id.field}} → CompanyRag {{input.x}}/{{id_output}}/{{var}}
            config = rewritePlaceholders(config, typeById, setVarKeysByNode, n.getId(), warnings);
            // end 的 outputVariable 必须是运行期可达键（校验器规则 6 不识别 {{}}）：
            // input.* 保留完整点分路径（VariableResolver 对 Map 支持点分取值），
            // *_output.field 仍取 head（节点输出是 String，点分取值必为 null）。
            if ("end".equals(targetType) && config.get("outputVariable") != null) {
                String rewritten = String.valueOf(config.get("outputVariable"));
                config.put("outputVariable", outputVariableOf(rewritten));
            }
            if ("condition".equals(targetType)) {
                branchMap.put(n.getId(), buildBranchMap(n.getId(), data));
            }
            nodes.add(new NodeSpec(n.getId(), targetType, label, config));
        }

        List<EdgeSpec> edges = convertEdges(graph.getEdges(), typeById, branchMap, warnings);
        GraphSpec spec = new GraphSpec(nodes, edges);
        String specJson;
        try {
            specJson = MAPPER.writeValueAsString(spec);
        } catch (Exception e) {
            throw new IllegalStateException("specJson 序列化失败：" + e.getMessage(), e);
        }
        String suggestedInputSchema = buildSuggestedInputSchema(graph.getNodes(), nodes, warnings);
        return new Result(specJson, List.copyOf(warnings), suggestedInputSchema);
    }

    /**
     * 由外部 start.params + 转换产物里运行期真正渲染的 {@code {{input.X}}} 引用汇总出建议 inputSchema。
     *
     * <p>CompanyRag 运行期只认调用方按 inputSchema 传入的 params（{@code WorkflowTool.execute}
     * 把 params 整体挂到 input 键），没有 currentInput 等内置键。validator 只看 head=input 不看字段，
     * 任何 {@code {{input.X}}} 若未被调用方传入，都会 0-error 放行、运行期取到空串。</p>
     *
     * <p>因此这里<b>扫描转换后的 NodeSpec.config（而非 specJson 字符串）</b>，把真正被引用到的
     * input 键补声明为必填并登记强警告。不扫 label/name，避免展示文案里的字样造成假阳性。
     * 扫描覆盖 {@code {{input.X.Y}}} 的 head（并保留完整路径用于类型判定与告警）与 end 节点裸
     * {@code outputVariable:"input.X"} 两种形态，堵住旧的「只认 {{input.currentInput}} 字面量」漏网。</p>
     *
     * <p><b>扫描范围按运行期真实取值收窄</b>：只扫各 NodeSpecHandler 会经 VariableResolver
     * 渲染的 config 键（见 {@link #RENDERED_KEYS}）。start.params、textprocess 的 ops/inputTemplate、
     * merge 的 sources/outputField、classifier 的 sourceCategories 等<b>仅保留供人工迁移</b>，
     * 运行期不读；把它们里面的占位符补成必填入参会污染工具 schema 并给出错误警告。</p>
     *
     * <p>重复同名参数以先声明者为准（merge 语义无等价物），required 用 Set 去重。</p>
     */
    private static String buildSuggestedInputSchema(List<CanvasGraphDto.CanvasNodeDto> rawNodes,
                                                    List<NodeSpec> specNodes, List<String> warnings) {
        Map<String, Object> properties = new LinkedHashMap<>();
        Set<String> required = new LinkedHashSet<>();
        for (CanvasGraphDto.CanvasNodeDto n : rawNodes) {
            if (!"start".equals(n.getType()) || n.getData() == null) {
                continue;
            }
            Object params = n.getData().get("params");
            if (!(params instanceof List<?> list)) {
                continue;
            }
            for (Object p : list) {
                if (!(p instanceof Map<?, ?> m) || m.get("name") == null) {
                    continue;
                }
                String name = String.valueOf(m.get("name")).trim();
                if (name.isEmpty()) {
                    continue;
                }
                Map<String, Object> prop = new LinkedHashMap<>();
                prop.put("type", m.get("type") == null ? "string" : String.valueOf(m.get("type")));
                if (m.get("description") != null) {
                    prop.put("description", String.valueOf(m.get("description")));
                }
                if (properties.putIfAbsent(name, prop) != null) {
                    warnings.add("多个 start 节点重复声明入参 '" + name + "'，建议 inputSchema 仅保留首条，请人工核对");
                }
                if (Boolean.TRUE.equals(m.get("required"))) {
                    required.add(name);
                }
            }
        }

        // 扫描转换产物里真正会被运行期取值的 input.X 引用（只看 config，不看 name/label）。
        // head → 完整路径：点分引用（{{input.a.b}}）必须保留后缀，否则 schema 会把 a 声明成
        // string 而运行期 resolveValue 需要 a 是 Map，静默取到空串（validator 看不出）。
        Map<String, String> referenced = new LinkedHashMap<>();
        for (NodeSpec ns : specNodes) {
            collectInputRefs(ns, referenced, warnings);
        }

        for (Map.Entry<String, String> ref : referenced.entrySet()) {
            String key = ref.getKey();
            String fullPath = ref.getValue();
            boolean nested = fullPath.indexOf('.') >= 0;
            Map<String, Object> declared = null;
            if (properties.get(key) instanceof Map<?, ?> dm) {
                Map<String, Object> copy = new LinkedHashMap<>();
                dm.forEach((k, v) -> copy.put(String.valueOf(k), v));
                declared = copy;
                properties.put(key, copy);
            }
            if (nested && declared != null) {
                Object oldType = declared.get("type");
                if (!"object".equals(String.valueOf(oldType))) {
                    warnings.add("入参 '" + key + "' 在 start.params 中声明为 " + oldType
                            + "，但转换产物引用了 {{input." + fullPath + "}}：已改为 object，"
                            + "否则运行期取到空串（validator 无法发现）");
                    declared.put("type", "object");
                }
            }
            if (declared == null) {
                Map<String, Object> prop = new LinkedHashMap<>();
                prop.put("type", nested ? "object" : "string");
                if ("currentInput".equals(key)) {
                    prop.put("description", "外部 {{currentInput}} 对应本次流转输入；CompanyRag 无此内置键，"
                            + "由调用方按本字段传入。若上游是节点输出，请改写为 {{<节点id>_output}}");
                    warnings.add("检测到外部 {{currentInput}} 引用：CompanyRag 运行期无此内置键，"
                            + "已重写为 {{input.currentInput}} 并在建议 inputSchema 中声明 currentInput 必填字段；"
                            + "若原意是引用上游节点的输出，必须改写为 {{<节点id>_output}}，"
                            + "否则运行期取到空串（validator 无法发现）");
                } else if (nested) {
                    prop.put("description", "转换产物引用了 {{input." + fullPath + "}}，需传入对象："
                            + "{" + key + ":{...}}；外部 start.params 未声明该入参。若上游是节点输出，"
                            + "请改写为 {{<节点id>_output}}");
                    warnings.add("转换产物引用了 {{input." + fullPath + "}}（点分路径），已把 '" + key
                            + "' 声明为 object 必填字段；若该值来自上游节点输出，"
                            + "必须改写为 {{<节点id>_output}}；否则运行期取到空串（validator 无法发现）");
                } else {
                    prop.put("description", "转换产物引用了 {{input." + fullPath + "}}，外部 start.params 未声明该入参；"
                            + "由调用方按本字段传入，若上游是节点输出请改写为 {{<节点id>_output}}");
                    warnings.add("转换产物引用了 {{input." + fullPath + "}}，但外部 start.params 未声明该入参："
                            + "已在建议 inputSchema 中补声明为必填字段。若该值来自上游节点输出，"
                            + "必须改写为 {{<节点id>_output}}；否则运行期取到空串（validator 无法发现）");
                }
                properties.put(key, prop);
            }
            required.add(key);
        }

        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", new ArrayList<>(required));
        }
        try {
            return MAPPER.writeValueAsString(schema);
        } catch (Exception e) {
            throw new IllegalStateException("建议 inputSchema 序列化失败：" + e.getMessage(), e);
        }
    }

    /**
     * 运行期真正经过 VariableResolver 的 config 键白名单（按 CompanyRag 的 NodeSpec.type）。
     * 新增/改动 NodeSpecHandler 必须同步本表：只列会被 resolveText/resolveValue 读取的键。
     * 迁移辅助字段（start.params / ops / inputTemplate / sources / approvalTitle 等）运行期根本不读，
     * 绝不能混进建议 inputSchema，否则调用方会被要求传一组用不上的入参。
     */
    private static final Map<String, Set<String>> RENDERED_KEYS = Map.ofEntries(
            Map.entry("start", Set.of()),
            Map.entry("end", Set.of("__bare_outputVariable__")),
            Map.entry("llm", Set.of("systemPrompt", "userPrompt")),
            Map.entry("agent", Set.of("systemPrompt", "userPrompt")),
            Map.entry("template", Set.of("template")),
            Map.entry("http", Set.of("method", "url", "body", "headers")),
            Map.entry("setvar", Set.of("variables")),
            Map.entry("condition", Set.of("__expr_only__")),
            Map.entry("tool", Set.of("params")),
            Map.entry("knowledge", Set.of("query")),
            Map.entry("interrupt", Set.of()));

    /** 与 VariableResolver.PLACEHOLDER 同源：路径只允许字母/数字/下划线/点/中划线，且必须闭合 }}。 */
    private static final java.util.regex.Pattern INPUT_PATH =
            java.util.regex.Pattern.compile("\\{\\{\\s*input\\.([\\w.\\-]+)\\s*}}");

    /** 形态像 input 引用但运行期解析器可能不认（含 $ / 中文 / 未闭合），只告警不补 schema。 */
    private static final java.util.regex.Pattern INPUT_LIKE =
            java.util.regex.Pattern.compile("\\{\\{\\s*input\\.[^{}]*(}})?");

    /** 只看该节点运行期真正会渲染的字段，避免把迁移参考字段误当入参。 */
    private static void collectInputRefs(NodeSpec ns, Map<String, String> out, List<String> warnings) {
        String type = ns.type();
        Set<String> keys = RENDERED_KEYS.get(type);
        if (keys == null) {
            warnings.add("节点 " + ns.id() + " 的类型 '" + type + "' 未登记运行期渲染键白名单，"
                    + "建议 inputSchema 已按保守策略扫描全部 config，请人工核对是否有多余入参");
            collectInputRefs(ns.config(), out, warnings);
            return;
        }
        Map<String, Object> config = ns.config() == null ? Map.of() : ns.config();
        if (keys.contains("__bare_outputVariable__")) {
            // end 的 outputVariable 是裸键（无 {{}}），EndNodeHandler 直接 resolveValue
            Object ov = config.get("outputVariable");
            if (ov instanceof String bare && bare.startsWith("input.")) {
                String full = bare.substring("input.".length());
                String key = full.split("\\.", 2)[0];
                if (!key.isBlank()) {
                    out.putIfAbsent(key, full);
                }
            }
            return;
        }
        if (keys.contains("__expr_only__")) {
            // condition 只读 conditions[].expression；branchKey 是分支标签，不渲染
            Object raw = config.get("conditions");
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> m) {
                        collectInputRefs(m.get("expression"), out, warnings);
                    }
                }
            }
            return;
        }
        for (String key : keys) {
            collectInputRefs(config.get(key), out, warnings);
        }
    }

    /** 递归收集值里的 {{input.X...}}（head → 完整路径），并登记运行期不会解析的畸形引用。 */
    private static void collectInputRefs(Object value, Map<String, String> out, List<String> warnings) {
        if (value instanceof String text) {
            java.util.regex.Matcher like = INPUT_LIKE.matcher(text);
            while (like.find()) {
                String candidate = like.group();
                if (!INPUT_PATH.matcher(candidate).matches()) {
                    String msg = "占位符 '" + candidate + "' 形态像入参引用，但运行期解析器只认"
                            + " [字母/数字/下划线/点/中划线] 且要求闭合 }}，该串将原样输出字面量；"
                            + "已跳过建议 inputSchema，请人工改写为合法的 {{input.X}}";
                    if (!warnings.contains(msg)) {
                        warnings.add(msg);
                    }
                }
            }
            java.util.regex.Matcher m = INPUT_PATH.matcher(text);
            while (m.find()) {
                String full = m.group(1);
                String key = full.split("\\.", 2)[0];
                if (!key.isBlank()) {
                    out.putIfAbsent(key, full);
                }
            }
            return;
        }
        if (value instanceof Map<?, ?> map) {
            for (Object v : map.values()) {
                collectInputRefs(v, out, warnings);
            }
            return;
        }
        if (value instanceof List<?> list) {
            for (Object v : list) {
                collectInputRefs(v, out, warnings);
            }
        }
    }

    /** 按外部类型把 data 映射成 CompanyRag config，逐字段处理并把无法等价的部分登记警告。 */
    private static Map<String, Object> buildConfig(String extType, String targetType, String nodeId,
                                                   Map<String, Object> data, List<String> warnings) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        switch (extType) {
            case "start":
                // 外部 params[] 是入参声明，CompanyRag start 的 inputSchema 在定义层而非节点层；
                // 保留到 config 便于人工迁移，不静默丢。
                if (data.containsKey("params")) {
                    cfg.put("params", data.get("params"));
                    warnings.add("节点 " + nodeId + " 的 start.params 需在定义页 inputSchema 中人工声明");
                }
                break;
            case "end":
                // 外部 outputTemplate → CompanyRag outputVariable：必须是可达键（<节点id>_output / input.x / setvar 变量）
                // 这里暂放原始模板，rewritePlaceholders 会重写 {{...}} 后由后处理提取 head
                cfg.put("outputVariable", data.get("outputTemplate") == null ? "finalOutput" : data.get("outputTemplate"));
                warnings.add("节点 " + nodeId + " 的 outputTemplate 已转为 outputVariable，请核对最终变量名是否正确");
                break;
            case "llm":
                copyIfPresent(cfg, data, "userPrompt", "userPrompt");
                copyIfPresent(cfg, data, "systemPrompt", "systemPrompt");
                if (data.containsKey("modelRef")) {
                    warnings.add("节点 " + nodeId + " 的 modelRef '" + data.get("modelRef") + "' 无对应字段，已丢弃（CompanyRag 用后端默认模型）");
                }
                break;
            case "setvariable":
                Object assignments = data.get("assignments");
                if (assignments instanceof List<?> list) {
                    Map<String, Object> variables = new LinkedHashMap<>();
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> m && m.get("name") != null) {
                            variables.put(String.valueOf(m.get("name")), m.get("valueTemplate") == null ? "" : m.get("valueTemplate"));
                        }
                    }
                    cfg.put("variables", variables);
                } else {
                    copyIfPresent(cfg, data, "variables", "variables");
                }
                break;
            case "http":
                copyIfPresent(cfg, data, "method", "method");
                Object url = firstPresent(data, "urlTemplate", "url");
                if (url != null) cfg.put("url", url);
                Object headers = firstPresent(data, "headersTemplate", "headers");
                if (headers != null) {
                    cfg.put("headers", normalizeHeaders(headers, nodeId, warnings));
                }
                Object body = firstPresent(data, "bodyTemplate", "body");
                if (body != null) cfg.put("body", body);
                warnings.add("节点 " + nodeId + " 的 http timeoutMs/expect 无对应字段，已丢弃；URL 须命中 CompanyRag allowlist");
                break;
            case "tool":
                copyIfPresent(cfg, data, "toolName", "toolName");
                Object params = data.get("params");
                if (params == null && data.get("argKey") != null) {
                    params = Map.of("arg", data.get("argKey"));
                    warnings.add("节点 " + nodeId + " 的 argKey 已转为 params.arg，工具入参名请核对");
                }
                if (params != null) cfg.put("params", params);
                break;
            case "rag":
                Object query = firstPresent(data, "queryKey", "query");
                if (query != null) cfg.put("query", query);
                if (data.get("topK") != null) {
                    Object topK = normalizeTopK(data.get("topK"), nodeId, warnings);
                    if (topK != null) cfg.put("topK", topK);
                }
                if (data.get("collection") != null) {
                    warnings.add("节点 " + nodeId + " 的 collection '" + data.get("collection") + "' 无对应字段，已丢弃（CompanyRag 按租户全库召回）");
                }
                break;
            case "human":
                // 外部审批门：mode=approval 且 approvalRoles 非空才产生审批语义
                if ("approval".equals(String.valueOf(data.getOrDefault("mode", "")))) {
                    Object roles = data.get("approvalRoles");
                    if (roles instanceof List<?> list && !list.isEmpty()) {
                        warnings.add("节点 " + nodeId + " 的审批角色 " + roles + " 是业务角色且自报语义，CompanyRag 不认；"
                                + "已产出 approverGroup 空占位，导入后必须填本租户真实分组 id（保存期会校验存在性）");
                    } else {
                        warnings.add("节点 " + nodeId + " 是审批门但未声明 approvalRoles，已产出 approverGroup 空占位，导入后必须填分组 id");
                    }
                    cfg.put(DslConfigKeys.CONFIG_APPROVER_GROUP, "");
                } else {
                    // TYPE_MAP 里 human 恒定映射到 interrupt（无 template 分支），此处若不说清，
                    // 管理员会按"已经是 template 占位"的暗示去补 template，而保存期规则 3 仍会因
                    // 缺 approverGroup/approverRole 拒绝。
                    warnings.add("节点 " + nodeId + " 是人工输入门（mode≠approval），CompanyRag 无对应节点："
                            + "已按映射表降级为 interrupt 且未配审批目标，保存期会被规则 3 拒绝；"
                            + "必须人工改写为 template 并补 config.template，或补齐 approverGroup/approverRole 二选一");
                }
                if (data.get("approvalTitle") != null) cfg.put("approvalTitle", data.get("approvalTitle"));
                if (data.get("approvalPrompt") != null) cfg.put("approvalPrompt", data.get("approvalPrompt"));
                break;
            case "condition":
                Object branches = data.get("branches");
                if (branches instanceof List<?> list) {
                    List<Map<String, Object>> conditions = new ArrayList<>();
                    for (Object b : list) {
                        if (b instanceof Map<?, ?> m) {
                            Object rawKey = m.get("key");
                            if (rawKey == null || String.valueOf(rawKey).isBlank()) {
                                // 否则 branchKey=null 会写进 specJson，运行期无法匹配任何 case_i；
                                // 与 buildBranchMap 同步跳过，保证 conditions 长度与 case_i 编号一致
                                warnings.add("节点 " + nodeId + " 的 branches 存在缺少 key 的分支，已跳过；"
                                        + "请补齐 key 或删除该分支后重新导入");
                                continue;
                            }
                            Map<String, Object> expr = new LinkedHashMap<>();
                            expr.put("branchKey", String.valueOf(rawKey).trim());
                            expr.put("expression", renderRules(m.get("rules"), m.get("logic"), nodeId, warnings));
                            conditions.add(expr);
                        }
                    }
                    cfg.put("conditions", conditions);
                    warnings.add("节点 " + nodeId + " 的 branches.rules[] 已尽力映射为 SpEL 表达式，"
                            + "但语义不保证等价（数值/字符串比较口径、审批判决来源均可能不同）；"
                            + "必须人工逐条复核，否则该 case 运行期求值为 false、恒走 else 分支");
                }
                break;
            case "input":
                // 外部 input 捕获本次输入并写 outputKey；CompanyRag 用 template 占位，人工改
                Object outKey = data.get("outputKey");
                cfg.put("template", "{{currentInput" + (outKey == null ? "" : "." + outKey) + "}}");
                warnings.add("节点 " + nodeId + "（外部 input）已映射为 template 占位，CompanyRag 入参由 start/inputSchema 提供，请人工复核");
                break;
            case "output":
                Object t = firstPresent(data, "template", "inputKey");
                cfg.put("template", t == null ? "" : t);
                warnings.add("节点 " + nodeId + "（外部 output）已映射为 template，请人工核对输出变量引用");
                break;
            case "classifier":
                // 模型分类不可等价为 SpEL 表达式：降级为 template 占位，绝不产出 conditions Map
                // （那会在多出边时撞 GraphSpecValidator.checkConditionHandles 的「conditions 必须是数组」，
                //  单出边时又静默恒走 else，两种都是假绿）。
                Object cats = data.get("categories");
                cfg.put("template", "[需人工改写] 外部 classifier 节点，类别：" + (cats == null ? "[]" : cats));
                if (cats != null) cfg.put("sourceCategories", cats);
                if (data.get("modelRef") != null) cfg.put("sourceModelRef", data.get("modelRef"));
                warnings.add("节点 " + nodeId + "（外部 classifier 模型分类）在 CompanyRag 无等价节点："
                        + "已降级为 template 占位且不生成 case_i 路由；必须人工改写为 condition 节点、"
                        + "用可达变量重写分支表达式并重连 case_i/else 出边，"
                        + "否则保存期会因多出边无 handle 被拒、运行期也不会按类别分流");
                break;
            case "merge":
                cfg.put("mode", data.getOrDefault("mode", "object"));
                if (data.get("sources") != null) cfg.put("sources", data.get("sources"));
                if (data.get("outputField") != null) cfg.put("outputField", data.get("outputField"));
                // template 节点只读 config.template；不写就是恒空串，下游静默拿到空值。
                // 写显式标记而非伪造输入值：宁可下游看到"没执行"，也不要看似成功。
                cfg.put("template", "[需人工改写] 外部 merge 未执行汇聚（mode="
                        + data.getOrDefault("mode", "object") + "），请改写为可达变量模板并重连多入边");
                warnings.add("节点 " + nodeId + "（外部 merge）在 CompanyRag 无汇聚节点：已写入显式占位 template，"
                        + "运行期输出为提示文本而非空串；mode/sources/outputField 仅保留供人工迁移，"
                        + "必须人工改写为可达变量模板，否则下游拿到的是占位文本");
                break;
            case "textprocess":
                cfg.put("ops", data.getOrDefault("ops", List.of()));
                cfg.put("inputTemplate", data.getOrDefault("inputTemplate", "{{currentInput}}"));
                cfg.put("template", "[需人工改写] 外部 textprocess 未执行文本算子链（ops="
                        + data.getOrDefault("ops", List.of()) + "），请改写为可达变量模板");
                warnings.add("节点 " + nodeId + "（外部 textprocess）在 CompanyRag 无文本算子链：已写入显式占位 template，"
                        + "运行期输出为提示文本而非空串；ops/inputTemplate 仅保留供人工迁移，"
                        + "必须人工改写为可达变量模板，否则下游拿到的是占位文本");
                break;
            default:
                warnings.add("节点 " + nodeId + " 的类型 '" + extType + "' 未实现 config 映射，config 为空，请人工补齐");
        }
        return cfg;
    }

    /**
     * 变量引用命名空间重写：外部 {\{id.field}} → CompanyRag 可达键。
     *
     * <p>规则（按优先级）：</p>
     * <ol>
     *   <li>{ \{currentInput} } / { \{currentInput.x} } → { \{input.currentInput} }（顶层输入）；</li>
     *   <li>start 节点 { \{startId.param} } → { \{input.param} }（入参提升为全局）；</li>
     *   <li>setvar 节点 { \{setvarId.var} } 且 var 在其声明集合内 → { \{var} }（全局变量）；</li>
     *   <li>{ \{approved} } / { \{review_x} } 等引擎保留键原样保留；</li>
     *   <li>其他 { \{nodeId.field} } → { \{nodeId_output} }（节点整体输出，字段粒度丢失，登记警告）。</li>
     * </ol>
     * 只重写本节点 config 内的字符串值，递归处理 Map/List。
     */
    private static Map<String, Object> rewritePlaceholders(Map<String, Object> config,
                                                            Map<String, String> typeById,
                                                            Map<String, Set<String>> setVarKeysByNode,
                                                            String selfId,
                                                            List<String> warnings) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : config.entrySet()) {
            result.put(e.getKey(), rewriteValue(e.getValue(), typeById, setVarKeysByNode, selfId, warnings));
        }
        return result;
    }

    private static Object rewriteValue(Object value,
                                       Map<String, String> typeById,
                                       Map<String, Set<String>> setVarKeysByNode,
                                       String selfId,
                                       List<String> warnings) {
        if (value instanceof String text) {
            return rewriteText(text, typeById, setVarKeysByNode, selfId, warnings);
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k),
                    rewriteValue(v, typeById, setVarKeysByNode, selfId, warnings)));
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            for (Object item : list) {
                out.add(rewriteValue(item, typeById, setVarKeysByNode, selfId, warnings));
            }
            return out;
        }
        return value;
    }

    private static String rewriteText(String text,
                                      Map<String, String> typeById,
                                      Map<String, Set<String>> setVarKeysByNode,
                                      String selfId,
                                      List<String> warnings) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\{\\{([^{}]+)}}").matcher(text);
        StringBuffer sb = new StringBuffer();
        while (m.find()) {
            String raw = m.group(1).trim();
            String rewritten = rewriteOne(raw, typeById, setVarKeysByNode, selfId, warnings);
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement("{{" + rewritten + "}}"));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String rewriteOne(String path,
                                     Map<String, String> typeById,
                                     Map<String, Set<String>> setVarKeysByNode,
                                     String selfId,
                                     List<String> warnings) {
        // 引擎保留键：approved / __final_output__ / review_* / input.* 原样
        if ("approved".equals(path) || path.startsWith("__") || path.startsWith("review_")
                || path.startsWith("input.")) {
            return path;
        }
        int dot = path.indexOf('.');
        String head = dot < 0 ? path : path.substring(0, dot);
        String field = dot < 0 ? null : path.substring(dot + 1);
        // currentInput 是外部顶层输入
        if ("currentInput".equals(head)) {
            String suffix = field == null || field.isEmpty() ? "currentInput" : field;
            return "input." + suffix;
        }
        String targetType = typeById.get(head);
        if (targetType == null) {
            // 非节点引用（可能是外部裸顶层键），包成 input 避免校验器判不可达
            warnings.add("节点 " + selfId + " 引用了未知变量 {{" + path + "}}，已改写为 {{input." + head + "}}，请人工核对");
            return "input." + head;
        }
        if ("start".equals(targetType)) {
            return "input." + (field == null ? "currentInput" : field);
        }
        if ("setvar".equals(targetType)) {
            Set<String> declared = setVarKeysByNode.getOrDefault(head, Set.of());
            if (field != null && declared.contains(field)) {
                return field; // setvar 变量是全局键
            }
            warnings.add("节点 " + selfId + " 引用 {{" + path + "}} 的字段不在 " + head + " 的 setvar 声明中，"
                    + "已改写为 {{" + head + "_output}}，请人工核对");
            return head + "_output";
        }
        // 其他节点：整体输出 _output，字段粒度丢失
        warnings.add("节点 " + selfId + " 引用 {{" + path + "}} 的字段粒度在 CompanyRag 中不存在，"
                + "已改写为 {{" + head + "_output}}（节点整体输出），请人工核对下游取值");
        return head + "_output";
    }

    /**
     * 外部 rules[] → SpEL 表达式片段。操作符尽力等价映射（源系统 CompareOp 白名单），
     * 无法映射的保留原文并登记强警告；logic=or 用 || 连接而非固定 &&。
     * 占位符 {{...}} 原样保留——后续 bind() 会替换成 #vN 变量，绝不能加引号变成字面量。
     */
    private static String renderRules(Object rules, Object logic, String nodeId, List<String> warnings) {
        if (!(rules instanceof List<?> list) || list.isEmpty()) {
            return "";
        }
        String joiner = "or".equalsIgnoreCase(String.valueOf(logic)) ? " || " : " && ";
        List<String> parts = new ArrayList<>();
        for (Object r : list) {
            if (!(r instanceof Map<?, ?> m)) {
                continue;
            }
            String left = operand(m.get("left"));
            String rawOp = m.get("op") == null ? "" : String.valueOf(m.get("op")).strip();
            String op = rawOp.toLowerCase(java.util.Locale.ROOT);
            String right = operand(m.get("right"));
            switch (op) {
                case "eq" -> parts.add(left + " == " + right);
                case "neq" -> parts.add(left + " != " + right);
                case "gt" -> parts.add(left + " > " + right);
                case "gte" -> parts.add(left + " >= " + right);
                case "lt" -> parts.add(left + " < " + right);
                case "lte" -> parts.add(left + " <= " + right);
                case "contains" -> parts.add(left + ".contains(" + right + ")");
                case "notcontains" -> parts.add("!(" + left + ".contains(" + right + "))");
                case "startswith" -> parts.add(left + ".startsWith(" + right + ")");
                case "endswith" -> parts.add(left + ".endsWith(" + right + ")");
                case "isempty" -> parts.add("(" + left + " == null || " + left + ".toString().length() == 0)");
                case "isnotempty" -> parts.add("!(" + left + " == null || " + left + ".toString().length() == 0)");
                default -> {
                    warnings.add("节点 " + nodeId + " 的规则操作符 '" + rawOp + "' 无 SpEL 等价写法，"
                            + "已保留原文 " + left + " " + rawOp + " " + right
                            + "；该 case 运行期必然求值为 false，必须人工改写");
                    parts.add(left + " " + rawOp + " " + right);
                }
            }
        }
        return String.join(joiner, parts);
    }

    /** 字面量加 SpEL 单引号；{{path}} 原样留给 bind()，数字原样以保住数值比较口径。 */
    private static String operand(Object raw) {
        String v = raw == null ? "" : String.valueOf(raw).strip();
        if (v.startsWith("{{") && v.endsWith("}}")) {
            return v;
        }
        try {
            new java.math.BigDecimal(v);
            return v;
        } catch (NumberFormatException ignored) {
            return "'" + v.replace("\\", "\\\\").replace("'", "\\'") + "'";
        }
    }

    /** 建 condition 节点的 branchKey→case_i 映射，按 branches 声明顺序。 */
    private static Map<String, String> buildBranchMap(String nodeId, Map<String, Object> data) {
        Map<String, String> map = new LinkedHashMap<>();
        Object branches = data.get("branches");
        if (branches instanceof List<?> list) {
            int i = 0;
            for (Object b : list) {
                if (!(b instanceof Map<?, ?> m) || m.get("key") == null) {
                    continue;
                }
                String key = String.valueOf(m.get("key")).trim();
                if (!key.isEmpty()) {
                    map.put(key, "case_" + i++);
                }
            }
        }
        return map;
    }

    /**
     * 转换边：仅 condition 节点的 condition:key 出边 → case_i、其 normal 出边 → else（兜底）；
     * 非 condition 源的 condition: 出边（审批门 approved/rejected、classifier 类别）降级为普通边并强警告；
     * error 边保留警告后按普通边处理。CompanyRag 普通边一律不带 sourceHandle。
     */
    private static List<EdgeSpec> convertEdges(List<CanvasGraphDto.CanvasEdgeDto> edges,
                                               Map<String, String> typeById,
                                               Map<String, Map<String, String>> branchMap,
                                               List<String> warnings) {
        List<EdgeSpec> out = new ArrayList<>();
        // 只有真正映射到 condition 的节点才是分支源。外部 human(approval) 也有
        // condition:approved/rejected 出边，但 CompanyRag 的 interrupt 没有 case 路由；
        // 若把它当分支源，其 normal 兜底边会被误标 else，保存期撞「只有 condition 会写路由表」。
        Set<String> conditionSources = new LinkedHashSet<>();
        for (CanvasGraphDto.CanvasEdgeDto e : edges) {
            String handle = e.getSourceHandle();
            if (handle != null && handle.startsWith("condition:")
                    && "condition".equals(typeById.get(e.getSource()))) {
                conditionSources.add(e.getSource());
            }
        }

        // 按源节点计数：全图单个 int 会把「两个 condition 各有 1 条合法 else」误报成重复，
        // 而真正的重复是同一 condition 有 >1 条 normal 兜底边。
        Map<String, Integer> elseCountBySource = new LinkedHashMap<>();
        for (CanvasGraphDto.CanvasEdgeDto e : edges) {
            String handle = e.getSourceHandle() == null ? "" : e.getSourceHandle();
            String sourceType = typeById.get(e.getSource());
            String newHandle = null;
            if (handle.startsWith("condition:")) {
                String key = handle.substring("condition:".length());
                if (!"condition".equals(sourceType)) {
                    warnings.add("边 " + e.getId() + " 来自非 condition 节点 " + e.getSource()
                            + "（转换后类型 " + sourceType + "）的 condition:" + key + " 出边："
                            + "CompanyRag 仅 condition 节点支持 case_i 路由，该分支已降级为普通边；"
                            + "外部审批门的 approved/rejected 分流必须改写为 interrupt 后接 condition 节点"
                            + "并用 {{approved}} 判定，否则保存期会因多出边无 handle 被拒");
                } else {
                    Map<String, String> bmap = branchMap.get(e.getSource());
                    newHandle = bmap == null ? null : bmap.get(key);
                    if (newHandle == null) {
                        warnings.add("边 " + e.getId() + " 的 condition:" + key + " 在节点 " + e.getSource()
                                + " 的 branches 中无对应 key，已降级为普通边，请人工核对条件分支");
                    }
                }
            } else if (conditionSources.contains(e.getSource()) && "normal".equals(handle)) {
                newHandle = "else";
                elseCountBySource.merge(e.getSource(), 1, Integer::sum);
            } else if ("error".equals(handle)) {
                warnings.add("边 " + e.getId() + " 是 error 降级边，CompanyRag 无 error 路由语义，已按普通边处理，请人工复核");
            }
            // 普通边 sourceHandle 必须为 null（CompanyRag 约定）
            out.add(new EdgeSpec(e.getId(), e.getSource(), e.getTarget(), newHandle));
        }
        for (Map.Entry<String, Integer> entry : elseCountBySource.entrySet()) {
            if (entry.getValue() > 1) {
                warnings.add("节点 " + entry.getKey() + " 有 " + entry.getValue()
                        + " 条 normal 兜底边被标为 else，CompanyRag 每个 condition 节点只允许一条 else，请人工合并");
            }
        }
        return out;
    }

    private static void copyIfPresent(Map<String, Object> target, Map<String, Object> source,
                                      String srcKey, String dstKey) {
        if (source.get(srcKey) != null) {
            target.put(dstKey, source.get(srcKey));
        }
    }

    private static Object firstPresent(Map<String, Object> source, String... keys) {
        for (String k : keys) {
            if (source.get(k) != null) {
                return source.get(k);
            }
        }
        return null;
    }

    /**
     * 外部 headersTemplate 是 textarea「每行一条 Key: Value」字符串（源系统 fields.ts:119），
     * 而 CompanyRag 的 HttpNodeHandler 只在 headers 为 Map 时读请求头；原样透传 String 会
     * 被运行期静默忽略（validator 不看 config 内容）。这里按行解析成 Map，格式非法行登记警告；
     * 已经是 Map 的情况原样保留，兼容外部未来改成结构化输入。
     */
    private static Object normalizeHeaders(Object headers, String nodeId, List<String> warnings) {
        if (headers instanceof Map<?, ?>) {
            return headers;
        }
        if (!(headers instanceof String text)) {
            warnings.add("节点 " + nodeId + " 的 headers 格式无法识别（" + headers.getClass().getSimpleName()
                    + "），已忽略；CompanyRag 期望每行一条 Key: Value 的字符串或 Map");
            return Map.of();
        }
        if (text.isBlank()) {
            // 合法的「无请求头」：静默返回空 Map，不制造「格式无法识别」噪音
            return Map.of();
        }
        Map<String, String> parsed = new LinkedHashMap<>();
        int lineNo = 0;
        for (String line : text.split("\\R")) {
            lineNo++;
            String trimmed = line.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0 || colon == trimmed.length() - 1) {
                warnings.add("节点 " + nodeId + " 的 headersTemplate 第 " + lineNo + " 行 '"
                        + trimmed + "' 不符合 Key: Value 格式，已跳过该行");
                continue;
            }
            parsed.put(trimmed.substring(0, colon).trim(), trimmed.substring(colon + 1).trim());
        }
        return parsed;
    }

    /** KnowledgeNodeHandler 只认 Number；数字字符串归一成 Integer，避免回落默认 5 的静默行为。 */
    private static Object normalizeTopK(Object topK, String nodeId, List<String> warnings) {
        if (topK instanceof Number) {
            return topK;
        }
        String text = String.valueOf(topK).trim();
        try {
            return Integer.valueOf(text);
        } catch (NumberFormatException ignored) {
            warnings.add("节点 " + nodeId + " 的 topK '" + text + "' 不是数值，已忽略（运行期将用默认 5）");
            return null;
        }
    }

    /**
     * 从重写后的模板中提取 end 的 outputVariable（校验器规则 6 只认裸键，不认 {{...}}）。
     *
     * <p>分两类处理，不能一刀切截掉 {@code .} 后的字段：</p>
     * <ul>
     *   <li>{@code input.userName}：state.input 是 Map，{@link com.company.rag.workflow.dsl.VariableResolver}
     *       支持点分路径，截断成 input 会把整个入参 Map 的字符串写进 __final_output__（静默错）；</li>
     *   <li>{@code llm_output.answer}：节点输出是 String，保留 .answer 会让 resolveValue 返回 null，
     *       所以按字段粒度丢失的既有警告口径取 head。</li>
     * </ul>
     */
    private static String outputVariableOf(String tpl) {
        int s = tpl.indexOf("{{");
        int e = tpl.indexOf("}}", s + 2);
        if (s >= 0 && e > s) {
            String inner = tpl.substring(s + 2, e).trim();
            if (inner.startsWith("input.")) {
                return inner;
            }
            int dot = inner.indexOf('.');
            return dot >= 0 ? inner.substring(0, dot) : inner;
        }
        return tpl.isBlank() ? "finalOutput" : tpl.trim();
    }
}
