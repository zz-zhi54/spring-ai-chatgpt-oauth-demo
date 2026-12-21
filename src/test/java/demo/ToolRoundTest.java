package demo;

import static demo.OAuth.JSON;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class ToolRoundTest {
    @Test
    void springExecutesTheToolAndReturnsItsReceipt() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var requests = new CopyOnWriteArrayList<JsonNode>();
        server.createContext("/v1/responses", x -> {
            try (x) {
                if (!"Bearer local-test".equals(x.getRequestHeaders().getFirst("Authorization"))) {
                    x.sendResponseHeaders(401, -1);
                    return;
                }
                var body = JSON.readTree(x.getRequestBody());
                requests.add(body);
                String receipt = null;
                for (var item : body.path("input")) {
                    if ("function_call_output".equals(item.path("type").asText())) {
                        receipt = JSON.readTree(item.get("output").asText()).asText();
                    }
                }
                var events = stream(receipt).getBytes(StandardCharsets.UTF_8);
                x.getResponseHeaders().set("Content-Type", "text/event-stream");
                x.sendResponseHeaders(200, events.length);
                x.getResponseBody().write(events);
            }
        });
        server.start();
        try {
            new ToolRound()
                    .run("http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "local-test", "test-model");
            assertEquals(2, requests.size());
            for (var body : requests) {
                assertFalse(body.has("tools"));
                var tools = body.at("/input/0");
                assertEquals("developer", tools.path("role").asText());
                assertEquals("additional_tools", tools.path("type").asText());
                assertEquals("issueReceipt", tools.at("/tools/0/name").asText());
            }
            assertEquals("call_1", requests.getLast().at("/input/3/call_id").asText());
        } finally {
            server.stop(0);
        }
    }

    private static String event(String type, int seq, Object... fields) {
        var e = JSON.createObjectNode().put("type", type).put("sequence_number", seq);
        for (int i = 0; i < fields.length; i += 2) e.set((String) fields[i], JSON.valueToTree(fields[i + 1]));
        return "event: " + type + "\ndata: " + e + "\n\n";
    }

    private static String stream(String receipt) {
        var response = JSON.createObjectNode()
                .put("id", receipt == null ? "resp_1" : "resp_2")
                .put("object", "response")
                .put("created_at", 1700000000)
                .put("status", "in_progress")
                .put("model", "test-model")
                .put("parallel_tool_calls", true)
                .put("tool_choice", "auto");
        response.putArray("tools");
        response.putArray("output");
        var item = JSON.createObjectNode().put("status", "in_progress");
        if (receipt == null) {
            item.put("type", "function_call")
                    .put("id", "fc_1")
                    .put("name", "issueReceipt")
                    .put("call_id", "call_1")
                    .put("arguments", "");
        } else {
            item.put("type", "message")
                    .put("role", "assistant")
                    .put("id", "msg_1")
                    .putArray("content");
        }
        String s = event("response.created", 0, "response", response)
                + event("response.output_item.added", 1, "output_index", 0, "item", item);
        if (receipt == null) {
            s += event(
                    "response.function_call_arguments.delta", 2, "item_id", "fc_1", "output_index", 0, "delta", "{}");
            s += event(
                    "response.function_call_arguments.done",
                    3,
                    "item_id",
                    "fc_1",
                    "output_index",
                    0,
                    "arguments",
                    "{}",
                    "name",
                    "issueReceipt");
            item.put("arguments", "{}");
        } else {
            var part = JSON.createObjectNode().put("type", "output_text").put("text", "");
            part.putArray("annotations");
            s += event(
                    "response.content_part.added",
                    2,
                    "item_id",
                    "msg_1",
                    "output_index",
                    0,
                    "content_index",
                    0,
                    "part",
                    part);
            s += event(
                    "response.output_text.delta",
                    3,
                    "item_id",
                    "msg_1",
                    "output_index",
                    0,
                    "content_index",
                    0,
                    "delta",
                    receipt);
            s += event(
                    "response.output_text.done",
                    4,
                    "item_id",
                    "msg_1",
                    "output_index",
                    0,
                    "content_index",
                    0,
                    "text",
                    receipt);
            part.put("text", receipt);
            item.withArray("content").add(part);
            s += event(
                    "response.content_part.done",
                    5,
                    "item_id",
                    "msg_1",
                    "output_index",
                    0,
                    "content_index",
                    0,
                    "part",
                    part);
        }
        item.put("status", "completed");
        s += event("response.output_item.done", 6, "output_index", 0, "item", item);
        response.put("status", "completed").withArray("output").add(item);
        return s + event("response.completed", 7, "response", response);
    }
}
