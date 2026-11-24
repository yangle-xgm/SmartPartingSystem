package com.smartparking.ai.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 豆包（火山方舟 Ark）智能客服真实接入。
 *
 * <p>火山方舟兼容 OpenAI 接口：POST /api/v3/chat/completions。
 * 关键点：请求体的 {@code model} 字段必须填「推理接入点 ID」（格式 {@code ep-xxxx}），
 * 不是模型名（如 doubao-pro-4k），否则会返回 invalid_model 错误。接入点需在
 * console.volcengine.com/ark 的「在线推理」中创建后复制其 ID。</p>
 *
 * <p>实测（2026-11-24）：接入点若开着深度思考，同一问题要 9–15 秒；关掉后
 * 3–5 秒。多数 Seed 系列支持 {@code thinking.type=disabled}，但部分接入点
 * （老模型 / 已固定推理模式）会返回 400，所以这里做成「先带 thinking 发，
 * 400 就摘掉重发一次并记住」，避免为了提速把客服打挂。</p>
 *
 * <p>任何网络/鉴权/解析失败都会抛 {@link RuntimeException}，供 Controller 降级到本地 mock，
 * 保证未配置 Key 或豆包不可达时系统仍可应答。</p>
 */
@Slf4j
@Service
public class DoubaoChatService {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 业务事实：一字一句对齐 billing_rule 与各端实际交互，模型只允许从这里取数字。
     * 曾经因为没给事实，模型把「2 元/小时、封顶 15」编成「2 元/半小时、封顶 10」，
     * 答辩现场等于当众报错价 —— 金额类问题必须靠提示词锁死，不能指望模型自己知道。
     */
    private static final String DEFAULT_KNOWLEDGE = """
            临时停车（蓝牌、燃油车）：入场后 30 分钟内免费；超出后 2 元/小时，不足 1 小时按 1 小时计；单日（自然日 0 点起算）封顶 15 元。
            新能源车：入场后 60 分钟内免费；超出后 1.5 元/小时，单日封顶 15 元。
            访客车辆：入场后 60 分钟内免费；超出后 1 元/小时，单日封顶 15 元。
            月租车：300 元/月；到期前 7 天系统推送续费提醒，业主端首页「月卡充值」或底部「车辆」页点「续费」办理。
            支付方式：支持微信支付与支付宝；在业主端底部「订单」页点开待缴费订单缴费，支付成功后道闸自动抬杆。
            信用放行：已绑定车辆在信用额度内可以先出场后付费，需在 24 小时内付清，逾期会影响下次入场。
            车位预约：业主端首页「车位预约」可选择空闲车位，预约后锁定 30 分钟，超时未入场自动释放。
            邀请访客：业主端底部「访客」页填写访客车牌与有效期，生成 6 位邀请码，访客到场输入即可入场。
            黑名单：由物业管理员添加，黑名单车辆无法入场；有异议请联系物业前台。
            月卡与临停的关系：月租车停在自己固定车位不另收费；停到非固定车位按临停费率计费。
            """;

    private static final String ROLE_PROMPT = """
            你是「星仔」，小区智慧停车系统的在线客服。用简体中文回答，语气亲切、专业。
            必须遵守：
            1. 涉及金额、免费时长、封顶、有效期等任何数字，只能照抄下方【业务事实】的口径，不得改写、换算或估算。
            2. 业务事实里没有的信息，一律回答「这个我需要帮您转物业前台确认」，严禁编造价格、优惠或政策。
            3. 回答控制在 60 字以内：先给结论，再给一步具体操作。不用分点列表，不用 Markdown。
            4. 只回答停车相关问题；无关话题回答「我主要负责停车业务咨询」。
            【业务事实】
            """;

    /** 默认系统提示词（无知识库时）——保留给单测与降级路径。 */
    private static final String DEFAULT_SYSTEM_PROMPT =
            ROLE_PROMPT + "（未加载业务事实，遇到具体金额请转物业前台）";

    /** 思考模式：disabled 提速；enabled 保留推理；auto/空 表示不下发该字段。 */
    public static final String THINKING_DISABLED = "disabled";

    private final RestTemplate restTemplate;
    private final String apiKey;
    private final String endpointId;
    private final String baseUrl;
    private final String systemPrompt;
    private final String thinkingMode;

    /** 接入点是否接受 thinking 参数。首次被 400 拒绝后置 false，后续不再下发。 */
    private volatile boolean thinkingSupported = true;

    /** Spring 使用的主构造器：显式标注 @Autowired，与包级测试构造器共存时消除歧义。 */
    @Autowired
    public DoubaoChatService(
            @Value("${ai.chat.doubao-api-key:}") String apiKey,
            @Value("${ai.chat.doubao-endpoint-id:}") String endpointId,
            @Value("${ai.chat.doubao-base-url:https://ark.cn-beijing.volces.com/api/v3/chat/completions}") String baseUrl,
            @Value("${ai.chat.knowledge:}") String knowledge,
            @Value("${ai.chat.thinking:disabled}") String thinking) {
        this(buildRestTemplate(), apiKey, endpointId, baseUrl,
                buildSystemPrompt(knowledge), thinking);
    }

    /** 包级构造函数，供单测注入自定义 RestTemplate / baseUrl（指向本地 MockServer）。 */
    DoubaoChatService(RestTemplate restTemplate, String apiKey, String endpointId, String baseUrl, String systemPrompt) {
        this(restTemplate, apiKey, endpointId, baseUrl, systemPrompt, THINKING_DISABLED);
    }

    DoubaoChatService(RestTemplate restTemplate, String apiKey, String endpointId, String baseUrl,
                      String systemPrompt, String thinkingMode) {
        this.restTemplate = restTemplate;
        this.apiKey = apiKey;
        this.endpointId = endpointId;
        this.baseUrl = baseUrl;
        this.systemPrompt = systemPrompt;
        this.thinkingMode = thinkingMode == null ? "" : thinkingMode.trim();
    }

    private static String buildSystemPrompt(String knowledge) {
        String kb = knowledge == null || knowledge.isBlank() ? DEFAULT_KNOWLEDGE : knowledge.trim();
        return ROLE_PROMPT + kb;
    }

    /** Key 与推理接入点 ID 齐备才认为已配置，可走真实模型。 */
    public boolean isConfigured() {
        return apiKey != null && !apiKey.isBlank()
                && endpointId != null && !endpointId.isBlank();
    }

    /** 单轮问答。 */
    public String chat(String question) {
        return chat(List.of(), question);
    }

    /**
     * 多轮问答。
     *
     * @param history 历史对话（每项含 role/content），可为空
     * @param question 当前用户问题
     * @return 模型回答文本
     * @throws RuntimeException 调用或解析失败时抛出，供上层降级
     */
    public String chat(List<Map<String, String>> history, String question) {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("question 不能为空");
        }

        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", systemPrompt));
        if (history != null) {
            for (Map<String, String> h : history) {
                String role = h.getOrDefault("role", "user");
                String content = h.get("content");
                if (content != null && !content.isBlank()) {
                    messages.add(Map.of("role", role, "content", content));
                }
            }
        }
        messages.add(Map.of("role", "user", "content", question));

        long start = System.currentTimeMillis();
        String answer = call(messages, true);
        log.info("豆包回答完成：{}ms，{} 字，thinking={}", System.currentTimeMillis() - start,
                answer.length(), thinkingSupported && isThinkingParamOn());
        return answer;
    }

    /**
     * 发一次请求；若接入点不接受 thinking 参数（400），摘掉后重发一次。
     *
     * @param allowRetry 仅首次调用允许重试，避免死循环
     */
    private String call(List<Map<String, Object>> messages, boolean allowRetry) {
        boolean withThinking = isThinkingParamOn() && thinkingSupported;
        try {
            return post(buildBody(messages, withThinking));
        } catch (HttpStatusCodeException e) {
            String body = e.getResponseBodyAsString();
            if (withThinking && allowRetry && e.getStatusCode().value() == 400) {
                log.warn("接入点不接受 thinking 参数，后续请求不再下发：{} | body={}", e.getStatusCode(), body);
                thinkingSupported = false;
                return call(messages, false);
            }
            log.warn("豆包接口返回非 2xx: {} | body={}", e.getStatusCode(), body);
            throw new RuntimeException("豆包接口调用失败: " + e.getStatusCode(), e);
        } catch (Exception e) {
            log.warn("豆包接口调用异常: {}", e.getMessage());
            throw new RuntimeException("豆包接口调用异常: " + e.getMessage(), e);
        }
    }

    private boolean isThinkingParamOn() {
        return !thinkingMode.isEmpty() && !"auto".equalsIgnoreCase(thinkingMode);
    }

    private Map<String, Object> buildBody(List<Map<String, Object>> messages, boolean withThinking) {
        Map<String, Object> reqBody = new LinkedHashMap<>();
        reqBody.put("model", endpointId);
        reqBody.put("messages", messages);
        // 客服要「复述事实」而不是「创作」，温度压低；max_tokens 压到 200：
        // 实测生成速度约 10–15 token/s，多余预算只会让用户多等。
        reqBody.put("temperature", 0.2);
        reqBody.put("max_tokens", 200);
        if (withThinking) {
            reqBody.put("thinking", Map.of("type", thinkingMode));
        }
        return reqBody;
    }

    private String post(Map<String, Object> reqBody) throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);
        ResponseEntity<String> resp = restTemplate.exchange(
                baseUrl, HttpMethod.POST,
                new HttpEntity<>(MAPPER.writeValueAsString(reqBody), headers),
                String.class);
        return parseAnswer(resp.getBody());
    }

    /** 解析 Ark 返回 JSON，提取 choices[0].message.content；空 choices 或含 error 字段则抛异常。 */
    String parseAnswer(String json) {
        try {
            JsonNode root = MAPPER.readTree(json);
            JsonNode error = root.path("error");
            if (!error.isMissingNode()) {
                String msg = error.path("message").asText(error.path("code").asText("unknown error"));
                throw new RuntimeException("豆包返回错误: " + msg);
            }
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new RuntimeException("豆包返回为空（无 choices）");
            }
            return choices.path(0).path("message").path("content").asText().trim();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new RuntimeException("豆包返回解析失败: " + e.getMessage(), e);
        }
    }

    private static RestTemplate buildRestTemplate() {
        // 必须设超时：默认 RestTemplate 无限等待，豆包侧一旦卡住，网关线程会被一直占着
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3_000);
        factory.setReadTimeout(20_000);
        RestTemplate rt = new RestTemplate(factory);
        rt.getMessageConverters().stream()
                .filter(c -> c instanceof StringHttpMessageConverter)
                .forEach(c -> ((StringHttpMessageConverter) c).setDefaultCharset(StandardCharsets.UTF_8));
        return rt;
    }
}
