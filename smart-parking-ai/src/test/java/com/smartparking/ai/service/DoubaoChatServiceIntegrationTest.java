package com.smartparking.ai.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.StringHttpMessageConverter;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DoubaoChatServiceIntegrationTest {

    private static RestTemplate utf8RestTemplate() {
        RestTemplate rt = new RestTemplate();
        rt.getMessageConverters().stream()
                .filter(c -> c instanceof StringHttpMessageConverter)
                .forEach(c -> ((StringHttpMessageConverter) c).setDefaultCharset(StandardCharsets.UTF_8));
        return rt;
    }

    @Test
    void chat_success_usesEndpointIdAsModel() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        int port = server.getAddress().getPort();
        boolean[] sawModel = {false};
        server.createContext("/api/v3/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("\"model\":\"ep-test-123\"")) sawModel[0] = true;
            String resp = "{\"choices\":[{\"message\":{\"content\":\"您可以在缴费页面支付\"}}]}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            DoubaoChatService svc = new DoubaoChatService(
                    utf8RestTemplate(), "test-key", "ep-test-123",
                    "http://localhost:" + port + "/api/v3/chat/completions", "sys");
            String ans = svc.chat(List.of(), "怎么缴费");
            assertTrue(sawModel[0], "请求体应包含 model=ep-test-123（接入点 ID，而非模型名）");
            assertEquals("您可以在缴费页面支付", ans);
        } finally {
            server.stop(0);
        }
    }

    /**
     * 接入点不接受 thinking 参数时必须自动摘掉重发，而不是直接把客服打成降级。
     * 这是「为了提速关掉深度思考」的安全网：老接入点 / 固定推理模式的接入点会返回 400。
     */
    @Test
    void chat_thinkingRejected_retriesWithoutThinkingAndSucceeds() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        int port = server.getAddress().getPort();
        int[] calls = {0};
        boolean[] sawThinking = {false};
        int[] thinkingAttempts = {0};
        server.createContext("/api/v3/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls[0]++;
            if (body.contains("\"thinking\"")) {
                // 模拟「该接入点不支持 thinking」：只要带了就 400
                sawThinking[0] = true;
                thinkingAttempts[0]++;
                byte[] bytes = "{\"error\":{\"code\":\"InvalidParameter\",\"message\":\"thinking is not supported\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(400, bytes.length);
                exchange.getResponseBody().write(bytes);
            } else {
                byte[] bytes = "{\"choices\":[{\"message\":{\"content\":\"月卡 300 元每月\"}}]}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
            exchange.close();
        });
        server.start();
        try {
            DoubaoChatService svc = new DoubaoChatService(
                    utf8RestTemplate(), "k", "ep-test",
                    "http://localhost:" + port + "/api/v3/chat/completions", "sys", "disabled");
            assertEquals("月卡 300 元每月", svc.chat("月卡多少钱"));
            assertTrue(sawThinking[0], "首次应尝试带 thinking 参数");
            assertEquals(2, calls[0], "被 400 拒绝后应摘掉 thinking 重发一次");

            // 已记住不支持，后续调用不应再带 thinking，也不应再多一次失败重试
            calls[0] = 0;
            svc.chat("再问一次");
            assertEquals(1, calls[0], "记住结果后不应重复失败重试");
            assertEquals(1, thinkingAttempts[0], "thinking 只应被尝试过一次");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void chat_non2xx_throwsForDowngrade() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/api/v3/chat/completions", exchange -> {
            String resp = "{\"error\":{\"message\":\"invalid api key\"}}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(401, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            DoubaoChatService svc = new DoubaoChatService(
                    utf8RestTemplate(), "bad", "ep-x",
                    "http://localhost:" + port + "/api/v3/chat/completions", "sys");
            assertThrows(RuntimeException.class, () -> svc.chat("你好"));
        } finally {
            server.stop(0);
        }
    }
}
