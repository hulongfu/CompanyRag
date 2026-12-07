package com.company.rag.workflow.dsl.imports;

import com.company.rag.workflow.dsl.GraphSpec;
import com.company.rag.workflow.dsl.GraphSpecValidator;
import com.company.rag.workflow.dsl.NodeSpecHandler;
import com.company.rag.workflow.dsl.VariableResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * CanvasGraphImporter 单测：验证外部画布 JSON → CompanyRag GraphSpec 的映射保真与警告完整性。
 *
 * <p>重点不在「转换后能跑」（运行时校验另测），而在「不静默丢字段」——
 * 每个无法等价的语义都必须进 warnings，否则管理员会以为导入完整。</p>
 */
class CanvasGraphImporterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static GraphSpec specOf(CanvasGraphImporter.Result r) {
        try {
            return MAPPER.readValue(r.specJson(), GraphSpec.class);
        } catch (Exception e) {
            throw new AssertionError("specJson 无法反序列化回 GraphSpec", e);
        }
    }

    private static String graph(String nodes, String edges) {
        return "{\"workflowId\":\"wf-x\",\"name\":\"X\",\"version\":1,\"nodes\":" + nodes + ",\"edges\":" + edges + "}";
    }

    private static GraphSpecValidator validator() {
        Set<String> known = Set.of("start", "end", "llm", "template", "setvar", "condition",
                "interrupt", "http", "tool", "knowledge", "agent");
        List<NodeSpecHandler> handlers = known.stream().map(t -> {
            NodeSpecHandler h = mock(NodeSpecHandler.class);
            when(h.type()).thenReturn(t);
            return h;
        }).collect(Collectors.toList());
        return new GraphSpecValidator(handlers);
    }

    @Test
    void exactTypeMappings_preserveConfig() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"llm","type":"llm","position":{"x":1,"y":0},"data":{"label":"模型","userPrompt":"hi {{currentInput}}","systemPrompt":"sys","modelRef":"gpt-x"}},
                  {"id":"sv","type":"setvariable","position":{"x":2,"y":0},"data":{"label":"赋值","assignments":[{"name":"greeting","valueTemplate":"hello"}]}},
                  {"id":"http","type":"http","position":{"x":3,"y":0},"data":{"label":"请求","method":"POST","urlTemplate":"http://x","headersTemplate":"A: B","bodyTemplate":"{}","timeoutMs":5000,"expect":"json"}},
                  {"id":"tool","type":"tool","position":{"x":4,"y":0},"data":{"label":"工具","toolName":"textLength","argKey":"{{currentInput}}"}},
                  {"id":"rag","type":"rag","position":{"x":5,"y":0},"data":{"label":"检索","queryKey":"{{currentInput}}","collection":"mycoll"}},
                  {"id":"e","type":"end","position":{"x":6,"y":0},"data":{"label":"结束","outputTemplate":"{{llm.output}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"llm","sourceHandle":"normal"},
                  {"id":"e2","source":"llm","target":"sv","sourceHandle":"normal"},
                  {"id":"e3","source":"sv","target":"http","sourceHandle":"normal"},
                  {"id":"e4","source":"http","target":"tool","sourceHandle":"normal"},
                  {"id":"e5","source":"tool","target":"rag","sourceHandle":"normal"},
                  {"id":"e6","source":"rag","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        assertEquals(7, spec.nodes().size());
        assertEquals("start", spec.nodes().get(0).type());
        assertEquals("llm", spec.nodes().get(1).type());
        // 外部 {{currentInput}} 被重写为 CompanyRag 的 {{input.currentInput}}
        assertEquals("hi {{input.currentInput}}", spec.nodes().get(1).config().get("userPrompt"));
        assertEquals("setvar", spec.nodes().get(2).type());
        assertEquals("hello", ((Map<?, ?>) spec.nodes().get(2).config().get("variables")).get("greeting"));
        assertEquals("http", spec.nodes().get(3).type());
        assertEquals("POST", spec.nodes().get(3).config().get("method"));
        assertEquals("http://x", spec.nodes().get(3).config().get("url"));
        // 外部 headersTemplate 是「每行 Key: Value」字符串（fields.ts:119），必须解析成 Map；
        // HttpNodeHandler 只认 Map，原样透传 String 会被 0-error 静默忽略，请求头全丢。
        assertEquals(Map.of("A", "B"), spec.nodes().get(3).config().get("headers"));
        assertEquals("knowledge", spec.nodes().get(5).type());
        // modelRef / collection / timeoutMs 被丢弃但必须有警告
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("modelRef")));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("collection")));
    }

    @Test
    void conditionBranches_renumberedToCaseHandles() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"c","type":"condition","position":{"x":1,"y":0},"data":{"label":"分流","branches":[
                    {"key":"urgent","logic":"and","rules":[{"left":"{{s.x}}","op":"contains","right":"紧急"}]},
                    {"key":"refund","logic":"and","rules":[{"left":"{{s.x}}","op":"contains","right":"退款"}]}
                  ]}},
                  {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"A","template":"a"}},
                  {"id":"b","type":"output","position":{"x":2,"y":1},"data":{"label":"B","template":"b"}},
                  {"id":"d","type":"output","position":{"x":2,"y":2},"data":{"label":"D","template":"d"}},
                  {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"c","sourceHandle":"normal"},
                  {"id":"e2","source":"c","target":"a","sourceHandle":"condition:urgent"},
                  {"id":"e3","source":"c","target":"b","sourceHandle":"condition:refund"},
                  {"id":"e4","source":"c","target":"d","sourceHandle":"normal"},
                  {"id":"e5","source":"a","target":"e","sourceHandle":"normal"},
                  {"id":"e6","source":"b","target":"e","sourceHandle":"normal"},
                  {"id":"e7","source":"d","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        Map<String, String> handles = new java.util.HashMap<>();
        for (var edge : spec.edges()) handles.put(edge.id(), edge.sourceHandle());
        assertEquals("case_0", handles.get("e2"));
        assertEquals("case_1", handles.get("e3"));
        assertEquals("else", handles.get("e4"));
        assertNull(handles.get("e1"), "普通边不得带 sourceHandle");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("branches.rules[]")));
    }

    @Test
    void humanApproval_yieldsEmptyGroupPlaceholderAndWarning() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"h","type":"human","position":{"x":1,"y":0},"data":{"label":"审批","mode":"approval","approvalTitle":"财务审批","approvalRoles":["finance","manager"]}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{h.humanInput}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"h","sourceHandle":"normal"},
                  {"id":"e2","source":"h","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        var human = spec.nodes().stream().filter(n -> n.id().equals("h")).findFirst().orElseThrow();
        assertEquals("interrupt", human.type());
        assertEquals("", human.config().get("approverGroup"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("finance") && w.contains("approverGroup")));
    }

    @Test
    void externalOnlyTypes_areMappedWithWarningsNeverDropped() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"inp","type":"input","position":{"x":1,"y":0},"data":{"label":"输入","outputKey":"question"}},
                  {"id":"tp","type":"textprocess","position":{"x":2,"y":0},"data":{"label":"清洗","inputTemplate":"{{currentInput}}","ops":[{"op":"trim","args":{}}]}},
                  {"id":"mg","type":"merge","position":{"x":3,"y":0},"data":{"label":"汇聚","mode":"object","sources":[],"outputField":"merged"}},
                  {"id":"cf","type":"classifier","position":{"x":4,"y":0},"data":{"label":"分类","categories":["A","B"]}},
                  {"id":"e","type":"end","position":{"x":5,"y":0},"data":{"label":"结束","outputTemplate":"{{tp.out}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"inp","sourceHandle":"normal"},
                  {"id":"e2","source":"inp","target":"tp","sourceHandle":"normal"},
                  {"id":"e3","source":"tp","target":"mg","sourceHandle":"normal"},
                  {"id":"e4","source":"mg","target":"cf","sourceHandle":"normal"},
                  {"id":"e5","source":"cf","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        assertEquals(6, spec.nodes().size(), "外部专属节点必须映射而非丢弃");
        for (String key : new String[]{"input", "textprocess", "merge", "classifier"}) {
            assertTrue(r.warnings().stream().anyMatch(w -> w.contains(key)), key + " 必须产生警告");
        }
        // 回归：降级成 template 却不写 config.template 会让 TemplateNodeHandler 恒输出空串，
        // 且 validator 0 error。必须留下显式占位文本，让"没执行"可见。
        for (String id : new String[]{"tp", "mg", "cf"}) {
            var node = spec.nodes().stream().filter(n -> n.id().equals(id)).findFirst().orElseThrow();
            Object template = node.config().get("template");
            assertTrue(template instanceof String t && t.contains("需人工改写"),
                    id + " 必须有显式占位 template，实际：" + template);
        }
    }

    @Test
    void unknownType_isSkippedWithWarning() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"x","type":"echo","position":{"x":1,"y":0},"data":{"label":"未知"}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{s.x}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"x","sourceHandle":"normal"},
                  {"id":"e2","source":"x","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        assertEquals(2, spec.nodes().size(), "未知类型跳过");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("echo") && w.contains("跳过")));
    }

    @Test
    void realCanvasSample_convertsToValidatorCleanSpec() {
        // my-ai-workflow 的真实样例 sample-hello-input-output：start→input→setvariable→output→end
        String realSample = """
                {"workflowId":"sample-hello-input-output","name":"示例-入门：输入到输出","version":1,"nodes":[
                  {"id":"start-1","type":"start","position":{"x":0,"y":160},"data":{"label":"开始","params":[{"name":"userName","type":"string","required":true,"description":"要问候的用户名"}]}},
                  {"id":"input-1","type":"input","position":{"x":200,"y":160},"data":{"label":"接收输入","outputKey":"question"}},
                  {"id":"greet","type":"setvariable","position":{"x":400,"y":160},"data":{"label":"拼装问候语","assignments":[{"name":"greeting","valueTemplate":"你好，{{start-1.userName}}！"}]}},
                  {"id":"output-1","type":"output","position":{"x":600,"y":160},"data":{"label":"输出问候","inputKey":"","template":"{{greet.greeting}}"}},
                  {"id":"end-1","type":"end","position":{"x":800,"y":160},"data":{"label":"结束","outputTemplate":"{{output-1.answer}}"}}],
                 "edges":[
                  {"id":"e1","source":"start-1","target":"input-1","sourceHandle":"normal"},
                  {"id":"e2","source":"input-1","target":"greet","sourceHandle":"normal"},
                  {"id":"e3","source":"greet","target":"output-1","sourceHandle":"normal"},
                  {"id":"e4","source":"output-1","target":"end-1","sourceHandle":"normal"}]}
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(realSample);
        GraphSpec spec = specOf(r);

        assertEquals(5, spec.nodes().size());
        List<String> errors = validator().validate(spec);
        assertTrue(errors.isEmpty(), "转换产物应通过结构校验，实际错误：" + errors);
    }

    @Test
    void endOutputVariable_inputKeepsFieldPath_nodeOutputKeepsHead() {
        // 回归：旧实现一刀切 indexOf('.') 截断，{{input.userName}} → "input"，
        // 运行期把整个入参 Map 的字符串写进 __final_output__，且 validator 0 error（静默错）。
        String nodesTpl = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"llm","type":"llm","position":{"x":1,"y":0},"data":{"label":"模型","userPrompt":"hi"}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"%s"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"llm","sourceHandle":"normal"},
                  {"id":"e2","source":"llm","target":"e","sourceHandle":"normal"}
                ]
                """;

        GraphSpec fromInput = specOf(CanvasGraphImporter.convert(
                graph(nodesTpl.formatted("{{s.userName}}"), edges)));
        assertEquals("input.userName", fromInput.nodes().get(2).config().get("outputVariable"));
        // 证明点分路径在运行期确实能取到字段，而不是取到整个 input Map
        assertEquals("张三", new VariableResolver().resolveValue(
                Map.of("input", Map.of("userName", "张三")), "input.userName"));

        GraphSpec fromNode = specOf(CanvasGraphImporter.convert(
                graph(nodesTpl.formatted("{{llm.answer}}"), edges)));
        // 节点输出是 String，保留 .answer 会 resolveValue→null，必须仍取 head
        assertEquals("llm_output", fromNode.nodes().get(2).config().get("outputVariable"));
    }

    @Test
    void currentInput_generatesSuggestedSchemaWithRequiredField() throws Exception {
        // 回归：currentInput 曾被重写为 {{input.currentInput}} 却不声明字段，
        // validator 只看 head=input 以 0 error 放行，运行期 resolveText 取到空串。
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[
                    {"name":"city","type":"string","required":true,"description":"城市"}]}},
                  {"id":"llm","type":"llm","position":{"x":1,"y":0},"data":{"label":"模型","userPrompt":"天气 {{currentInput}}"}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{llm.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"llm","sourceHandle":"normal"},
                  {"id":"e2","source":"llm","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));

        // 建议 schema 必须同时含 start.params 的 city 与补声明的 currentInput（必填）
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = MAPPER.readValue(r.suggestedInputSchema(), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) schema.get("properties");
        assertTrue(props.containsKey("city"), "start.params 必须进入建议 schema");
        assertTrue(props.containsKey("currentInput"), "currentInput 引用必须补声明字段");
        assertTrue(((List<?>) schema.get("required")).contains("currentInput"),
                "currentInput 必须必填，否则运行期仍可能空串");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("currentInput") && w.contains("空串")),
                "必须有强警告说明不声明会取到空串，实际：" + r.warnings());
    }

    @Test
    void currentInput_withStartParams_onlyDeclaresRealParams() throws Exception {
        // 只有 start.params 引用（如 {{s.city}}→{{input.city}}）时，不应凭空补 currentInput
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph("""
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[{"name":"city","type":"string"}]}},
                  {"id":"llm","type":"llm","position":{"x":1,"y":0},"data":{"label":"模型","userPrompt":"{{s.city}}"}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{llm.answer}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"llm","sourceHandle":"normal"},
                  {"id":"e2","source":"llm","target":"e","sourceHandle":"normal"}
                ]
                """));
        @SuppressWarnings("unchecked")
        Map<String, Object> schema = MAPPER.readValue(r.suggestedInputSchema(), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) schema.get("properties");
        assertTrue(props.containsKey("city"));
        assertFalse(props.containsKey("currentInput"), "未引用 currentInput 时不得凭空补声明");
    }

    /**
     * 回归上一轮的漏网：旧实现用 specJson.contains("{{input.currentInput}}") 单判据，
     * 只覆盖「有花括号的 currentInput 字面量」一种形态。下面 4 种真实引用全部漏掉，
     * validator 0-error、运行期空串。现在应扫描转换后 config 的所有 input.X。
     */
    private static Stream<Arguments> inputReferenceShapes() {
        return Stream.of(
                // 1) start 节点字段但 params:[]：{{s.token}} → {{input.token}}
                Arguments.of("start 字段未声明 params", """
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"h","type":"http","position":{"x":1,"y":0},"data":{"label":"请求","method":"GET",
                            "urlTemplate":"http://x","headersTemplate":"X-Token: {{s.token}}"}},
                          {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{h.answer}}"}}
                        ]
                        """, "token"),
                // 2) end 的 outputTemplate={{currentInput}} → 裸 outputVariable:"input.currentInput"
                Arguments.of("end 裸 outputVariable", """
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"llm","type":"llm","position":{"x":1,"y":0},"data":{"label":"模型","userPrompt":"hi"}},
                          {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{currentInput}}"}}
                        ]
                        """, "currentInput"),
                // 3) {{currentInput.userName}} → {{input.userName}}（带字段后缀）
                Arguments.of("currentInput 带字段后缀", """
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"llm","type":"llm","position":{"x":1,"y":0},"data":{"label":"模型","userPrompt":"你好 {{currentInput.userName}}"}},
                          {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{llm.answer}}"}}
                        ]
                        """, "userName"),
                // 4) 真实样例：input 节点 outputKey=question → config.template={{input.question}}
                Arguments.of("input 节点 outputKey", """
                        [
                          {"id":"start-1","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[{"name":"userName","type":"string","required":true}]}},
                          {"id":"input-1","type":"input","position":{"x":1,"y":0},"data":{"label":"接收输入","outputKey":"question"}},
                          {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{input-1.question}}"}}
                        ]
                        """, "question")
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inputReferenceShapes")
    void suggestedSchema_coversEveryInputReferenceShape(String name, String nodes, String expectedKey)
            throws Exception {
        String edges = """
                [
                  {"id":"e1","source":"s","target":"e","sourceHandle":"normal"}
                ]
                """;
        // 第 4 例的 start id 是 start-1，单独给 edges
        String actualEdges = name.startsWith("input 节点")
                ? "[{\"id\":\"e1\",\"source\":\"start-1\",\"target\":\"input-1\",\"sourceHandle\":\"normal\"},"
                        + "{\"id\":\"e2\",\"source\":\"input-1\",\"target\":\"e\",\"sourceHandle\":\"normal\"}]"
                : edges.replace("\"s\"", "\"s\"");
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, actualEdges));

        @SuppressWarnings("unchecked")
        Map<String, Object> schema = MAPPER.readValue(r.suggestedInputSchema(), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) schema.get("properties");
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) schema.get("required");

        assertTrue(props.containsKey(expectedKey),
                name + "：建议 schema 必须声明 " + expectedKey + "，实际：" + r.suggestedInputSchema());
        assertTrue(required.contains(expectedKey),
                name + "：" + expectedKey + " 必须必填，实际：" + required);
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("{{input." + expectedKey + "}}")),
                name + "：必须有针对该键的强警告，实际：" + r.warnings());
    }

    @Test
    void suggestedSchema_ignoresInputRefsInLabels_andDeduplicatesRequired() throws Exception {
        // 假阳性：label 里写 {{input.currentInput}} 不该凭空补出 currentInput（旧 specJson.contains 判据会误报）
        // 去重：两个 start 节点同名 required 参数，required 不得出现重复项
        String nodes = """
                [
                  {"id":"s1","type":"start","position":{"x":0,"y":0},"data":{"label":"文案 {{input.currentInput}}","params":[
                    {"name":"city","type":"string","required":true}]}},
                  {"id":"s2","type":"start","position":{"x":1,"y":0},"data":{"label":"开始","params":[
                    {"name":"city","type":"string","required":true}]}},
                  {"id":"llm","type":"llm","position":{"x":2,"y":0},"data":{"label":"模型","userPrompt":"{{s1.city}}"}},
                  {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{llm.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s1","target":"s2","sourceHandle":"normal"},
                  {"id":"e2","source":"s2","target":"llm","sourceHandle":"normal"},
                  {"id":"e3","source":"llm","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));

        @SuppressWarnings("unchecked")
        Map<String, Object> schema = MAPPER.readValue(r.suggestedInputSchema(), Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> props = (Map<String, Object>) schema.get("properties");
        @SuppressWarnings("unchecked")
        List<String> required = (List<String>) schema.get("required");

        assertFalse(props.containsKey("currentInput"),
                "label 里的 {{input.currentInput}} 只是展示文案，不得补声明，实际：" + r.suggestedInputSchema());
        assertEquals(1, required.stream().filter("city"::equals).count(),
                "required 不得重复，实际：" + required);
    }

    @Test
    void emptyHeadersTemplate_isSilentlyIgnored() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"h","type":"http","position":{"x":1,"y":0},"data":{"label":"请求","method":"GET",
                    "urlTemplate":"http://x","headersTemplate":"  "}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{h.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"h","sourceHandle":"normal"},
                  {"id":"e2","source":"h","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));

        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("headers") && w.contains("格式无法识别")),
                "空白 headersTemplate 是合法的无请求头，不得误报格式错误，实际：" + r.warnings());
        assertEquals(Map.of(), specOf(r).nodes().get(1).config().get("headers"));
    }

    @Test
    void httpHeaders_parsedFromLinesAndTopKNormalized() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"h","type":"http","position":{"x":1,"y":0},"data":{"label":"请求","method":"GET",
                    "urlTemplate":"http://x","headersTemplate":"Accept: application/json\\nX-Token: {{s.token}}\\nbroken-line",
                    "bodyTemplate":""}},
                  {"id":"rag","type":"rag","position":{"x":2,"y":0},"data":{"label":"检索","queryKey":"{{currentInput}}","topK":"8"}},
                  {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{rag.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"h","sourceHandle":"normal"},
                  {"id":"e2","source":"h","target":"rag","sourceHandle":"normal"},
                  {"id":"e3","source":"rag","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        @SuppressWarnings("unchecked")
        Map<String, String> headers = (Map<String, String>) spec.nodes().get(1).config().get("headers");
        assertEquals("application/json", headers.get("Accept"));
        assertEquals("{{input.token}}", headers.get("X-Token"), "头值里的占位符必须被重写命名空间");
        assertFalse(headers.containsKey("broken-line"), "非法行必须跳过");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("headersTemplate") && w.contains("broken-line")));
        assertEquals(8, spec.nodes().get(2).config().get("topK"), "数字字符串归一为 Integer，避免回落默认 5");
    }

    @Test
    void unknownCanvasFields_areIgnoredLikeSourceContract() {
        // 源系统 CanvasGraphDTO/WorkflowNode/WorkflowEdge 均 @JsonIgnoreProperties(ignoreUnknown=true)，
        // 画布导出/后端反序列化都可能多带 layout / selected / dragging / markerEnd / targetHandle。
        // 镜像 DTO 若更严，整次导入会在 Jackson 层 400 —— 本例锁住「宽容但语义字段仍解析」。
        String canvas = """
                {"workflowId":"wf-x","name":"X","version":1,
                 "layout":{"zoom":1.2,"x":10,"y":20},
                 "nodes":[
                   {"id":"s","type":"start","position":{"x":0,"y":0},"selected":true,
                    "data":{"label":"开始","params":[]}},
                   {"id":"e","type":"end","position":{"x":1,"y":0},"dragging":false,
                    "data":{"label":"结束","outputTemplate":"finalOutput"}}
                 ],
                 "edges":[
                   {"id":"e1","source":"s","target":"e","sourceHandle":"normal",
                    "targetHandle":"in","markerEnd":{"type":"arrowclosed"}}
                 ]}
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        GraphSpec spec = specOf(r);

        assertEquals(2, spec.nodes().size(), "多余字段不得导致整图被拒");
        assertEquals("start", spec.nodes().get(0).type());
        assertEquals("end", spec.nodes().get(1).type());
        assertEquals(1, spec.edges().size());
        assertNull(spec.edges().get(0).sourceHandle(), "普通边的 sourceHandle 必须为 null");
    }

    @Test
    void classifier_isDowngradedToTemplateWithHardWarning() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"cf","type":"classifier","position":{"x":1,"y":0},"data":{"label":"分类","modelRef":"m","categories":["A","B"]}},
                  {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"A","template":"a"}},
                  {"id":"b","type":"output","position":{"x":2,"y":1},"data":{"label":"B","template":"b"}},
                  {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"cf","sourceHandle":"normal"},
                  {"id":"e2","source":"cf","target":"a","sourceHandle":"condition:A"},
                  {"id":"e3","source":"cf","target":"b","sourceHandle":"condition:B"},
                  {"id":"e4","source":"a","target":"e","sourceHandle":"normal"},
                  {"id":"e5","source":"b","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        var cf = spec.nodes().stream().filter(n -> n.id().equals("cf")).findFirst().orElseThrow();
        assertEquals("template", cf.type(), "classifier 必须降级为占位，不得伪装成 condition");
        assertFalse(cf.config().containsKey("conditions"), "不得产出 Map 形态 conditions 造成单出边假绿");
        assertEquals(List.of("A", "B"), cf.config().get("sourceCategories"));
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("classifier") && w.contains("必须人工改写")));
        var e2 = spec.edges().stream().filter(e -> e.id().equals("e2")).findFirst().orElseThrow();
        assertNull(e2.sourceHandle(), "classifier 类别边不得生成 case_i");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("非 condition 节点")));
    }

    @Test
    void approvalGateBranchEdges_areNotMistakenForElse() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"h","type":"human","position":{"x":1,"y":0},"data":{"label":"审批","mode":"approval","approvalTitle":"审批","approvalRoles":["manager"]}},
                  {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"通过","template":"ok"}},
                  {"id":"b","type":"output","position":{"x":2,"y":1},"data":{"label":"拒绝","template":"no"}},
                  {"id":"c","type":"output","position":{"x":2,"y":2},"data":{"label":"兜底","template":"fallback"}},
                  {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"h","sourceHandle":"normal"},
                  {"id":"e2","source":"h","target":"a","sourceHandle":"condition:approved"},
                  {"id":"e3","source":"h","target":"b","sourceHandle":"condition:rejected"},
                  {"id":"e4","source":"h","target":"c","sourceHandle":"normal"},
                  {"id":"e5","source":"a","target":"e","sourceHandle":"normal"},
                  {"id":"e6","source":"b","target":"e","sourceHandle":"normal"},
                  {"id":"e7","source":"c","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        Map<String, String> handles = new java.util.HashMap<>();
        for (var edge : spec.edges()) handles.put(edge.id(), edge.sourceHandle());
        assertNull(handles.get("e2"), "审批门 approved 边不得伪造 case_i");
        assertNull(handles.get("e3"), "审批门 rejected 边不得伪造 case_i");
        assertNull(handles.get("e4"), "审批门 normal 边不得被误标 else");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("非 condition 节点") && w.contains("approved")));
    }

    @Test
    void elseWarning_isPerSource_andHumanModeWarningMatchesActualType() {
        // 两个 condition 各 1 条合法 else：旧实现用全图 int 计数，误报「检测到 2 条…请合并」
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"c1","type":"condition","position":{"x":1,"y":0},"data":{"label":"分流1","branches":[{"key":"a","rules":[{"left":"{{s.x}}","op":"eq","right":"1"}]}]}},
                  {"id":"c2","type":"condition","position":{"x":2,"y":0},"data":{"label":"分流2","branches":[{"key":"b","rules":[{"left":"{{s.x}}","op":"eq","right":"2"}]}]}},
                  {"id":"a1","type":"output","position":{"x":3,"y":0},"data":{"label":"A","template":"a"}},
                  {"id":"b1","type":"output","position":{"x":3,"y":1},"data":{"label":"B","template":"b"}},
                  {"id":"b2","type":"output","position":{"x":3,"y":2},"data":{"label":"C","template":"c"}},
                  {"id":"e","type":"end","position":{"x":4,"y":0},"data":{"label":"结束","outputTemplate":"{{a1.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"c1","sourceHandle":"normal"},
                  {"id":"e2","source":"c1","target":"c2","sourceHandle":"condition:a"},
                  {"id":"e3","source":"c1","target":"a1","sourceHandle":"normal"},
                  {"id":"e4","source":"c2","target":"b1","sourceHandle":"condition:b"},
                  {"id":"e5","source":"c2","target":"b2","sourceHandle":"normal"},
                  {"id":"e6","source":"a1","target":"e","sourceHandle":"normal"},
                  {"id":"e7","source":"b1","target":"e","sourceHandle":"normal"},
                  {"id":"e8","source":"b2","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        assertTrue(r.warnings().stream().noneMatch(w -> w.contains("检测到 2 条")),
                "不同节点各一条 else 是合法的，实际警告：" + r.warnings());
        assertTrue(validator().validate(specOf(r)).isEmpty(), "该图应通过保存期校验");

        // 同一 condition 两条 normal：必须告警且指明是哪个节点
        String dupEdges = edges.replace(
                "{\"id\":\"e4\",\"source\":\"c2\",\"target\":\"b1\",\"sourceHandle\":\"condition:b\"}",
                "{\"id\":\"e4\",\"source\":\"c1\",\"target\":\"b1\",\"sourceHandle\":\"normal\"}");
        CanvasGraphImporter.Result dup = CanvasGraphImporter.convert(graph(nodes, dupEdges));
        assertTrue(dup.warnings().stream().anyMatch(w -> w.contains("节点 c1") && w.contains("2 条") && w.contains("else")),
                "同一节点重复 else 必须按源节点告警，实际：" + dup.warnings());

        // human mode≠approval：TYPE_MAP 恒定映射 interrupt，警告不得再说"已映射为 template 占位"
        CanvasGraphImporter.Result human = CanvasGraphImporter.convert(graph("""
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"h","type":"human","position":{"x":1,"y":0},"data":{"label":"人工","mode":"input"}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"finalOutput"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"h","sourceHandle":"normal"},
                  {"id":"e2","source":"h","target":"e","sourceHandle":"normal"}
                ]
                """));
        assertEquals("interrupt", specOf(human).nodes().get(1).type());
        assertTrue(human.warnings().stream().anyMatch(w -> w.contains("mode≠approval") && w.contains("interrupt")),
                "警告须与真实映射一致，实际：" + human.warnings());
        assertTrue(human.warnings().stream().noneMatch(w -> w.contains("已映射为 template 占位")),
                "不得暗示产物是 template，实际：" + human.warnings());
    }

    @Test
    void rules_areMappedToSpelWithLogicPreserved() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"c","type":"condition","position":{"x":1,"y":0},"data":{"label":"分流","branches":[
                    {"key":"pass","logic":"or","rules":[
                      {"left":"{{s.amount}}","op":"gt","right":"100"},
                      {"left":"{{s.text}}","op":"contains","right":"紧急"}
                    ]}
                  ]}},
                  {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"A","template":"a"}},
                  {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"c","sourceHandle":"normal"},
                  {"id":"e2","source":"c","target":"a","sourceHandle":"condition:pass"},
                  {"id":"e3","source":"c","target":"a","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);

        var c = spec.nodes().stream().filter(n -> n.id().equals("c")).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> conds = (List<Map<String, Object>>) c.config().get("conditions");
        assertEquals(1, conds.size());
        // start 节点引用已被重写为 input.*；op 映射为 SpEL，logic=or 用 ||
        assertEquals("{{input.amount}} > 100 || {{input.text}}.contains('紧急')",
                String.valueOf(conds.get(0).get("expression")));
    }

    @Test
    void conditionBranchWithoutKey_isSkippedSoCaseNumberingStaysAligned() {
        String nodes = """
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"c","type":"condition","position":{"x":1,"y":0},"data":{"label":"分流","branches":[
                    {"rules":[{"left":"{{s.x}}","op":"eq","right":"1"}]},
                    {"key":"ok","rules":[{"left":"{{s.x}}","op":"eq","right":"2"}]}
                  ]}},
                  {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"A","template":"a"}},
                  {"id":"b","type":"output","position":{"x":2,"y":1},"data":{"label":"B","template":"b"}},
                  {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                ]
                """;
        String edges = """
                [
                  {"id":"e1","source":"s","target":"c","sourceHandle":"normal"},
                  {"id":"e2","source":"c","target":"a","sourceHandle":"condition:ok"},
                  {"id":"e3","source":"c","target":"b","sourceHandle":"normal"},
                  {"id":"e4","source":"a","target":"e","sourceHandle":"normal"},
                  {"id":"e5","source":"b","target":"e","sourceHandle":"normal"}
                ]
                """;
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(graph(nodes, edges));
        GraphSpec spec = specOf(r);
        var c = spec.nodes().stream().filter(n -> n.id().equals("c")).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> conds = (List<Map<String, Object>>) c.config().get("conditions");
        assertEquals(1, conds.size(), "缺 key 的分支不得写成 branchKey=null");
        assertEquals("ok", conds.get(0).get("branchKey"));
        assertEquals("case_0", spec.edges().stream().filter(e -> e.id().equals("e2"))
                .findFirst().orElseThrow().sourceHandle(), "跳过后 case_i 编号不得错位");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("缺少 key")));
        assertTrue(validator().validate(spec).isEmpty(), "该图应通过保存期校验");
    }

    // ===== 转换产物 × 保存期校验的参数化回归 =====
    // 旧测试只有 realCanvasSample 跑 validator，其余只断言 warnings/handles，
    // 于是「config 缺 template」「outputVariable 被截断」这类 0-error 静默错漏网。
    // 下面同时锁住两类：能执行的必须 0 error，刻意降级的必须被明确拒绝（不是假绿）。

    private static Stream<Arguments> validatorCleanCases() {
        return Stream.of(
                Arguments.of("精确类型链", graph("""
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"llm","type":"llm","position":{"x":1,"y":0},"data":{"label":"模型","userPrompt":"hi {{currentInput}}"}},
                          {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{llm.answer}}"}}
                        ]
                        """, """
                        [
                          {"id":"e1","source":"s","target":"llm","sourceHandle":"normal"},
                          {"id":"e2","source":"llm","target":"e","sourceHandle":"normal"}
                        ]
                        """)),
                Arguments.of("condition 单分支", graph("""
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"c","type":"condition","position":{"x":1,"y":0},"data":{"label":"分流","branches":[{"key":"ok","rules":[{"left":"{{s.x}}","op":"eq","right":"1"}]}]}},
                          {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"A","template":"a"}},
                          {"id":"b","type":"output","position":{"x":2,"y":1},"data":{"label":"B","template":"b"}},
                          {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                        ]
                        """, """
                        [
                          {"id":"e1","source":"s","target":"c","sourceHandle":"normal"},
                          {"id":"e2","source":"c","target":"a","sourceHandle":"condition:ok"},
                          {"id":"e3","source":"c","target":"b","sourceHandle":"normal"},
                          {"id":"e4","source":"a","target":"e","sourceHandle":"normal"},
                          {"id":"e5","source":"b","target":"e","sourceHandle":"normal"}
                        ]
                        """)),
                Arguments.of("外部专属类型单链", graph("""
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"inp","type":"input","position":{"x":1,"y":0},"data":{"label":"输入","outputKey":"question"}},
                          {"id":"tp","type":"textprocess","position":{"x":2,"y":0},"data":{"label":"清洗","inputTemplate":"{{currentInput}}","ops":[]}},
                          {"id":"mg","type":"merge","position":{"x":3,"y":0},"data":{"label":"汇聚","mode":"object","sources":[]}},
                          {"id":"cf","type":"classifier","position":{"x":4,"y":0},"data":{"label":"分类","categories":["A","B"]}},
                          {"id":"e","type":"end","position":{"x":5,"y":0},"data":{"label":"结束","outputTemplate":"{{cf.out}}"}}
                        ]
                        """, """
                        [
                          {"id":"e1","source":"s","target":"inp","sourceHandle":"normal"},
                          {"id":"e2","source":"inp","target":"tp","sourceHandle":"normal"},
                          {"id":"e3","source":"tp","target":"mg","sourceHandle":"normal"},
                          {"id":"e4","source":"mg","target":"cf","sourceHandle":"normal"},
                          {"id":"e5","source":"cf","target":"e","sourceHandle":"normal"}
                        ]
                        """))
        );
    }

    private static Stream<Arguments> validatorRejectCases() {
        return Stream.of(
                Arguments.of("classifier 多出边", graph("""
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"cf","type":"classifier","position":{"x":1,"y":0},"data":{"label":"分类","categories":["A","B"]}},
                          {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"A","template":"a"}},
                          {"id":"b","type":"output","position":{"x":2,"y":1},"data":{"label":"B","template":"b"}},
                          {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                        ]
                        """, """
                        [
                          {"id":"e1","source":"s","target":"cf","sourceHandle":"normal"},
                          {"id":"e2","source":"cf","target":"a","sourceHandle":"condition:A"},
                          {"id":"e3","source":"cf","target":"b","sourceHandle":"condition:B"},
                          {"id":"e4","source":"a","target":"e","sourceHandle":"normal"},
                          {"id":"e5","source":"b","target":"e","sourceHandle":"normal"}
                        ]
                        """), "无条件扇出"),
                Arguments.of("审批门空分组", graph("""
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"h","type":"human","position":{"x":1,"y":0},"data":{"label":"审批","mode":"approval","approvalRoles":["finance"]}},
                          {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{h.humanInput}}"}}
                        ]
                        """, """
                        [
                          {"id":"e1","source":"s","target":"h","sourceHandle":"normal"},
                          {"id":"e2","source":"h","target":"e","sourceHandle":"normal"}
                        ]
                        """), "approverGroup"),
                Arguments.of("审批门多出边", graph("""
                        [
                          {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                          {"id":"h","type":"human","position":{"x":1,"y":0},"data":{"label":"审批","mode":"approval","approvalRoles":["manager"]}},
                          {"id":"a","type":"output","position":{"x":2,"y":0},"data":{"label":"A","template":"a"}},
                          {"id":"b","type":"output","position":{"x":2,"y":1},"data":{"label":"B","template":"b"}},
                          {"id":"e","type":"end","position":{"x":3,"y":0},"data":{"label":"结束","outputTemplate":"{{a.answer}}"}}
                        ]
                        """, """
                        [
                          {"id":"e1","source":"s","target":"h","sourceHandle":"normal"},
                          {"id":"e2","source":"h","target":"a","sourceHandle":"condition:approved"},
                          {"id":"e3","source":"h","target":"b","sourceHandle":"condition:rejected"},
                          {"id":"e4","source":"a","target":"e","sourceHandle":"normal"},
                          {"id":"e5","source":"b","target":"e","sourceHandle":"normal"}
                        ]
                        """), "无条件扇出")
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("validatorCleanCases")
    void convertedExecutableCases_passValidator(String name, String canvas) {
        List<String> errors = validator().validate(specOf(CanvasGraphImporter.convert(canvas)));
        assertTrue(errors.isEmpty(), name + " 应通过保存期校验，实际错误：" + errors);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("validatorRejectCases")
    void convertedPlaceholderCases_areExplicitlyRejected(String name, String canvas, String expectedError) {
        List<String> errors = validator().validate(specOf(CanvasGraphImporter.convert(canvas)));
        assertTrue(errors.stream().anyMatch(e -> e.contains(expectedError)),
                name + " 必须被 validator 明确拒绝（含「" + expectedError + "」），实际错误：" + errors);
    }

    // ===== 第五轮：建议 inputSchema 只收「运行期真正取值」的入参 =====

    @SuppressWarnings("unchecked")
    private static Map<String, Object> propsOf(CanvasGraphImporter.Result r) throws Exception {
        Map<String, Object> schema = MAPPER.readValue(r.suggestedInputSchema(), Map.class);
        return (Map<String, Object>) schema.get("properties");
    }

    @SuppressWarnings("unchecked")
    private static List<Object> requiredOf(CanvasGraphImporter.Result r) throws Exception {
        Map<String, Object> schema = MAPPER.readValue(r.suggestedInputSchema(), Map.class);
        Object required = schema.get("required");
        return required == null ? List.of() : (List<Object>) required;
    }

    @Test
    void migrationOnlyFields_doNotLeakIntoSuggestedSchema() throws Exception {
        // textprocess 未传 inputTemplate 时 buildConfig 默认写 "{{currentInput}}"；
        // TemplateNodeHandler 只读 config.template，ops/inputTemplate 仅供人工迁移。
        String canvas = graph("""
                [
                  {"id":"s","type":"start","position":{"x":0,"y":0},"data":{"label":"开始","params":[]}},
                  {"id":"tp","type":"textprocess","position":{"x":1,"y":0},"data":{"label":"清洗","ops":[{"op":"trim"}]}},
                  {"id":"e","type":"end","position":{"x":2,"y":0},"data":{"label":"结束","outputTemplate":"{{tp.output}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"tp","sourceHandle":"normal"},
                  {"id":"e2","source":"tp","target":"e","sourceHandle":"normal"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertFalse(propsOf(r).containsKey("currentInput"),
                "textprocess.inputTemplate 仅供人工迁移、运行期不读，不得补进建议 schema：" + r.suggestedInputSchema());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("textprocess")),
                "降级节点仍须保留明确警告");
    }

    @Test
    void mergeSources_doNotLeakIntoSuggestedSchema() throws Exception {
        String canvas = graph("""
                [
                  {"id":"s","type":"start","data":{"label":"开始","params":[]}},
                  {"id":"mg","type":"merge","data":{"label":"汇聚","mode":"object",
                   "sources":["{{input.left}}","{{input.right}}"]}},
                  {"id":"e","type":"end","data":{"label":"结束","outputTemplate":"{{mg.output}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"mg","sourceHandle":"normal"},
                  {"id":"e2","source":"mg","target":"e","sourceHandle":"normal"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertFalse(propsOf(r).containsKey("left"), "merge.sources 不是运行期渲染字段：" + r.suggestedInputSchema());
        assertFalse(propsOf(r).containsKey("right"), "merge.sources 不是运行期渲染字段：" + r.suggestedInputSchema());
    }

    @Test
    void startParamDescription_doesNotLeakButDeclaredParamStays() throws Exception {
        String canvas = graph("""
                [
                  {"id":"s","type":"start","data":{"label":"开始","params":[
                    {"name":"q","type":"string","description":"默认值 {{input.legacy}}"}]}},
                  {"id":"e","type":"end","data":{"label":"结束","outputTemplate":"{{s.q}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"e","sourceHandle":"normal"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertTrue(propsOf(r).containsKey("q"), "start.params 声明的入参必须保留");
        assertFalse(propsOf(r).containsKey("legacy"),
                "params[].description 是展示文案，StartNodeHandler 不读 config：" + r.suggestedInputSchema());
    }

    @Test
    void realLlmReference_stillDeclaresRequiredField() throws Exception {
        String canvas = graph("""
                [
                  {"id":"s","type":"start","data":{"label":"开始","params":[]}},
                  {"id":"l","type":"llm","data":{"label":"模型","userPrompt":"答 {{input.q}}"}},
                  {"id":"e","type":"end","data":{"label":"结束","outputTemplate":"{{l.output}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"l","sourceHandle":"normal"},
                  {"id":"e2","source":"l","target":"e","sourceHandle":"normal"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertTrue(propsOf(r).containsKey("q"), "llm.userPrompt 是真引用，白名单收窄后不得漏掉");
        assertTrue(requiredOf(r).contains("q"), "真引用必须必填");
    }

    @Test
    void conditionExpressionReference_stillDeclaresRequiredField() throws Exception {
        String canvas = graph("""
                [
                  {"id":"s","type":"start","data":{"label":"开始","params":[]}},
                  {"id":"c","type":"condition","data":{"label":"分流","branches":[
                    {"key":"ok","rules":[{"left":"{{input.score}}","op":"gte","right":"60"}]}]}},
                  {"id":"e","type":"end","data":{"label":"结束","outputTemplate":"{{s.output}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"c","sourceHandle":"normal"},
                  {"id":"e2","source":"c","target":"e","sourceHandle":"condition:ok"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertTrue(propsOf(r).containsKey("score"),
                "condition.conditions[].expression 是运行期真正求值的字段：" + r.suggestedInputSchema());
    }

    @Test
    void malformedInputReference_warnsInsteadOfDeclaringField() throws Exception {
        // VariableResolver.PLACEHOLDER 不认 $ 且要求闭合 }}；旧 INPUT_REF 却认 $ 且不校验闭合。
        String canvas = graph("""
                [
                  {"id":"s","type":"start","data":{"label":"开始","params":[]}},
                  {"id":"l","type":"llm","data":{"label":"模型","userPrompt":"答 {{input.a$b}}"}},
                  {"id":"e","type":"end","data":{"label":"结束","outputTemplate":"{{l.output}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"l","sourceHandle":"normal"},
                  {"id":"e2","source":"l","target":"e","sourceHandle":"normal"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertFalse(propsOf(r).containsKey("a$b"), "运行期不解析的畸形引用不得补进 schema：" + r.suggestedInputSchema());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("a$b") && w.contains("原样输出")),
                "必须明确告知管理员该占位符运行期不会解析：" + r.warnings());
    }

    @Test
    void dottedInputReference_declaresHeadAsObjectAndKeepsFullPath() throws Exception {
        // 点分引用 {{input.user.name}} 的运行期语义是 state["input"]["user"]["name"]，head 必须是 object；
        // 旧实现无条件声明 string，调用方按 schema 传字符串会静默取到空串（validator 看不出）。
        String canvas = graph("""
                [
                  {"id":"s","type":"start","data":{"label":"开始","params":[]}},
                  {"id":"l","type":"llm","data":{"label":"模型","userPrompt":"答 {{input.user.name}} 的问题"}},
                  {"id":"e","type":"end","data":{"label":"结束","outputTemplate":"{{l.output}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"l","sourceHandle":"normal"},
                  {"id":"e2","source":"l","target":"e","sourceHandle":"normal"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertEquals("object", ((Map<?, ?>) propsOf(r).get("user")).get("type"),
                "点分引用的 head 必须声明为 object：" + r.suggestedInputSchema());
        assertTrue(requiredOf(r).contains("user"), "点分引用的 head 仍须必填");
        assertFalse(propsOf(r).containsKey("user.name"), "properties 键应为 head，不应是完整点分路径");
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("{{input.user.name}}")),
                "警告必须保留完整路径，不能截断成 {{input.user}}：" + r.warnings());
    }

    @Test
    void dottedReference_upgradesStringStartParamToObject() throws Exception {
        String canvas = graph("""
                [
                  {"id":"s","type":"start","data":{"label":"开始","params":[
                    {"name":"user","type":"string","required":true}]}},
                  {"id":"l","type":"llm","data":{"label":"模型","userPrompt":"答 {{input.user.name}}"}},
                  {"id":"e","type":"end","data":{"label":"结束","outputTemplate":"{{l.output}}"}}
                ]
                """, """
                [
                  {"id":"e1","source":"s","target":"l","sourceHandle":"normal"},
                  {"id":"e2","source":"l","target":"e","sourceHandle":"normal"}
                ]
                """);
        CanvasGraphImporter.Result r = CanvasGraphImporter.convert(canvas);
        assertEquals("object", ((Map<?, ?>) propsOf(r).get("user")).get("type"),
                "start.params 声明为 string 但被点分引用时必须升级为 object：" + r.suggestedInputSchema());
        assertTrue(r.warnings().stream().anyMatch(w -> w.contains("已改为 object")),
                "类型被改写必须登记警告：" + r.warnings());
    }

    @Test
    void invalidJson_failsFast() {
        assertThrows(IllegalArgumentException.class, () -> CanvasGraphImporter.convert("not json"));
        assertThrows(IllegalArgumentException.class, () -> CanvasGraphImporter.convert(""));
        assertThrows(IllegalArgumentException.class, () -> CanvasGraphImporter.convert("{\"nodes\":[]}"));
    }
}
