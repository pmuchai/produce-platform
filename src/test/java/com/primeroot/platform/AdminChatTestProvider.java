package com.primeroot.platform;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class AdminChatTestProvider implements AutoCloseable {
	enum Mode { NORMAL, NO_TOOLS, UNKNOWN_TOOL, LOOP, FAILURE }
	private final JsonMapper json = JsonMapper.builder().build();
	private final HttpServer server;
	private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
	volatile Mode mode = Mode.NORMAL;
	volatile String tool;
	volatile String arguments = "{}";
	volatile String answerPrefix = "Report results: ";

	AdminChatTestProvider() throws IOException {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/openai/v1/chat/completions", exchange -> {
			try {
				var request = json.readTree(exchange.getRequestBody().readAllBytes());
				requests.add(request);
				if (mode == Mode.FAILURE) {
					byte[] error = json.writeValueAsBytes(Map.of("error", Map.of(
						"message", "provider-private-error-detail", "type", "api_error")));
					exchange.getResponseHeaders().set("Content-Type", "application/json");
					exchange.sendResponseHeaders(500, error.length);
					exchange.getResponseBody().write(error);
					return;
				}
				var messages = request.get("messages");
				var last = messages.get(messages.size() - 1);
				Map<String, Object> message;
				boolean hasResult = "tool".equals(last.get("role").asText());
				if (mode == Mode.NO_TOOLS) {
					message = Map.of("role", "assistant", "content", "Invented balance: 999999 kg");
				} else if (hasResult && mode != Mode.LOOP) {
					message = Map.of("role", "assistant", "content", answerPrefix + last.get("content").asText());
				} else {
					var name = mode == Mode.UNKNOWN_TOOL ? "deleteAllStock" : tool != null ? tool
						: last.toString().toLowerCase(java.util.Locale.ROOT).contains("profit") ? "getProfitSummary" : "getStockOnHand";
					message = Map.of("role", "assistant", "content", "", "tool_calls", List.of(Map.of(
						"id", "call_" + requests.size(), "type", "function",
						"function", Map.of("name", name, "arguments", arguments))));
				}
				byte[] body = json.writeValueAsBytes(Map.of(
					"id", "chatcmpl-test-" + requests.size(), "object", "chat.completion", "created", 1700000000,
					"model", "test-deployment", "choices", List.of(Map.of(
						"index", 0, "message", message, "finish_reason", message.containsKey("tool_calls") ? "tool_calls" : "stop")),
					"usage", Map.of("prompt_tokens", 20, "completion_tokens", 10, "total_tokens", 30)));
				exchange.getResponseHeaders().set("Content-Type", "application/json");
				exchange.sendResponseHeaders(200, body.length);
				exchange.getResponseBody().write(body);
			} finally {
				exchange.close();
			}
		});
		server.start();
	}

	String baseUrl() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/openai/v1/"; }
	List<JsonNode> requests() { return List.copyOf(requests); }
	void reset() { requests.clear(); mode = Mode.NORMAL; tool = null; arguments = "{}"; answerPrefix = "Report results: "; }
	@Override public void close() { server.stop(0); }
}
