package demo;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Interceptor;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.Buffer;
import org.springaicommunity.session.turn.advisor.TurnAdvisors;
import org.springaicommunity.session.turn.advisor.TurnStatusAdvisor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.responses.OpenAiResponsesChatModel;
import org.springframework.ai.openai.responses.OpenAiResponsesChatOptions;
import org.springframework.ai.session.CreateSessionRequest;
import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.InMemorySessionRepository;
import org.springframework.ai.session.advisor.SessionAdvisors;
import org.springframework.ai.tool.annotation.Tool;

public final class ToolRound {
    private final AtomicInteger requests = new AtomicInteger();
    private final AtomicInteger executions = new AtomicInteger();
    private volatile String receipt;

    @Tool(description = "Generate one random receipt for this demo. Call once with no arguments.")
    public String issueReceipt() {
        Demo.check(executions.incrementAndGet() == 1, "Duplicate tool invocation");
        receipt = UUID.randomUUID().toString();
        return receipt;
    }

    // This demo registers one local function. Leave hosted tools and past calls outside its scope.
    private Response adapt(Interceptor.Chain chain, String endpoint) throws IOException {
        var request = chain.request();
        Demo.check(request.url().toString().equals(endpoint + "/responses"), "Unexpected request destination");
        int round = requests.incrementAndGet();
        Demo.check(round <= 2, "Stopped before a third request.");
        Buffer buffer = new Buffer();
        request.body().writeTo(buffer);
        var body = (ObjectNode) OAuth.JSON.readTree(buffer.readByteArray());
        Demo.check(body.path("stream").asBoolean() && !body.path("store").asBoolean(true), "Expected stream=true and store=false");
        var tools = body.remove("tools");
        Demo.check(
                tools != null
                        && tools.size() == 1
                        && "function".equals(tools.get(0).path("type").asText())
                        && "issueReceipt".equals(tools.get(0).path("name").asText()),
                "Unexpected tool definition");
        var input = body.withArray("input");
        if (round == 2) verifyOutput(input);
        input.insertObject(0)
                .put("type", "additional_tools")
                .put("role", "developer")
                .set("tools", tools);
        var adapted = request.newBuilder()
                .post(RequestBody.create(
                        OAuth.JSON.writeValueAsBytes(body), request.body().contentType()))
                .build();
        var response = chain.proceed(adapted);
        System.out.println("Responses #" + round + " HTTP " + response.code());
        return response;
    }

    private void verifyOutput(com.fasterxml.jackson.databind.node.ArrayNode input) {
        String callId = null;
        for (var item : input) {
            if ("function_call".equals(item.path("type").asText())
                    && "issueReceipt".equals(item.path("name").asText())) {
                callId = item.path("call_id").asText("");
            }
            if ("function_call_output".equals(item.path("type").asText())) {
                Demo.check(
                        callId != null
                                && !callId.isBlank()
                                && callId.equals(item.path("call_id").asText())
                                && receipt != null
                                && item.path("output").asText().contains(receipt),
                        "Tool output or call ID mismatch");
                return;
            }
        }
        throw new Demo.Failure("Missing tool output");
    }

    String run(String baseUrl, String access, String model) {
        var chatModel = OpenAiResponsesChatModel.builder()
                .options(OpenAiResponsesChatOptions.builder()
                        .baseUrl(baseUrl)
                        .apiKey(access)
                        .model(model)
                        .timeout(Duration.ofSeconds(60))
                        .maxRetries(0)
                        .build())
                .httpClientBuilderCustomizer(b -> b.interceptor(chain -> adapt(chain, baseUrl)))
                .build();
        var sessions = DefaultSessionService.builder()
                .sessionRepository(InMemorySessionRepository.builder().build())
                .build();
        sessions.create(CreateSessionRequest.builder().id("demo").build());
        var advisors = TurnAdvisors.builder(sessions)
                .toolCallingManager(ToolCallingManager.builder().build())
                .build();
        String output = ChatClient.builder(chatModel)
                .defaultAdvisors(advisors)
                .build()
                .prompt()
                .system("Call issueReceipt exactly once. Return only the UUID from the tool result, without quotes.")
                .user("Generate my demo receipt.")
                .tools(this)
                .advisors(SessionAdvisors.session("demo"))
                .advisors(TurnStatusAdvisor.runId("demo-run"))
                .stream()
                .content()
                .collectList()
                .map(chunks -> String.join("", chunks).strip())
                .block(Duration.ofSeconds(100));
        var roles = sessions.getMessages("demo").stream()
                .map(m -> m.getMessageType().name())
                .toList();
        Demo.check(
                requests.get() == 2 && executions.get() == 1 && receipt != null && receipt.equals(output),
                "The model did not return the exact receipt.");
        Demo.check(roles.equals(List.of("USER", "ASSISTANT", "TOOL", "ASSISTANT")), "Unexpected session history");
        return "2 requests, 1 tool execution, matching call ID and receipt, session " + roles;
    }
}
