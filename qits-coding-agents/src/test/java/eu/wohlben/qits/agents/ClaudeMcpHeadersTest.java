package eu.wohlben.qits.agents;

import static eu.wohlben.qits.agents.McpServers.httpMcp;
import static eu.wohlben.qits.agents.McpServers.stdioMcp;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.json.JsonObject;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * qits-3028: an MCP server's header values — the {@code qits} server's bearer, a catalog server's
 * key — never ride on the {@code claude} command line, which {@code /proc/<pid>/cmdline} shows every
 * process in the container. The {@code --mcp-config} JSON names a {@code ${QITS_MCP_HEADER_<n>}}
 * variable instead, and the launch's environment carries the value.
 */
class ClaudeMcpHeadersTest {

  private static final String QITS_URL = "http://dev-qits-platform-access-mcp-service:8080/mcp";
  private static final String BEARER = "Bearer qits-3028-not-a-real-token";
  private static final String STRIPE_KEY = "sk-live-qits-3028-not-a-real-key";

  @BeforeEach
  void noProcessEnvironment() {
    // The container this runs in may carry QITS_EGRESS_PROXY and QITS_TOKEN of its own.
    ClaudeCodeAgent.processEnv = key -> null;
  }

  @AfterEach
  void restoreProcessEnvironment() {
    ClaudeCodeAgent.processEnv = System::getenv;
  }

  private static CodingAgent agent() {
    return CodingAgentFactory.ofType(AgentType.CLAUDE)
        .mcpServer("qits", httpMcp(QITS_URL, Map.of("Authorization", BEARER)))
        .mcpServer("browser", stdioMcp("qits-browser-mcp"))
        .mcpServer(
            "stripe",
            httpMcp("https://mcp.stripe.com/v1", Map.of("X-Api-Key", STRIPE_KEY, "Accept", "a")))
        .sessionReporting("http://127.0.0.1:13337/hooks/claude-code?commandId=c")
        .activityTracking(true);
  }

  private static final List<Function<CodingAgent, LaunchSpec>> SHAPES =
      List.of(CodingAgent::start, a -> a.run("hi"), CodingAgent::chat);

  @Test
  void noShapeRendersAHeaderValueIntoItsScript() {
    for (Function<CodingAgent, LaunchSpec> shape : SHAPES) {
      String script = shape.apply(agent()).script();
      assertFalse(script.contains("qits-3028-not-a-real"), script);
      assertTrue(script.contains("--strict-mcp-config --mcp-config "), script);
    }
  }

  @Test
  void everyShapeCarriesTheValuesInItsEnvironment() {
    for (Function<CodingAgent, LaunchSpec> shape : SHAPES) {
      Map<String, String> env = shape.apply(agent()).environment();
      assertEquals(BEARER, env.get("QITS_MCP_HEADER_0"));
      // The stripe headers in the sorted order httpMcp renders them.
      assertEquals("a", env.get("QITS_MCP_HEADER_1"));
      assertEquals(STRIPE_KEY, env.get("QITS_MCP_HEADER_2"));
      assertEquals(
          3, env.keySet().stream().filter(k -> k.startsWith("QITS_MCP_HEADER_")).count());
    }
  }

  @Test
  void theConfigNamesEachValueByReferenceAndLeavesTheRestAsItWas() {
    String script = agent().chat().script();

    assertTrue(
        script.contains(
            "{\"mcpServers\":{"
                + "\"qits\":{\"type\":\"http\",\"url\":\""
                + QITS_URL
                + "\",\"headers\":{\"Authorization\":\"${QITS_MCP_HEADER_0}\"}},"
                + "\"browser\":{\"type\":\"stdio\",\"command\":\"qits-browser-mcp\"},"
                + "\"stripe\":{\"type\":\"http\",\"url\":\"https://mcp.stripe.com/v1\","
                + "\"headers\":{\"Accept\":\"${QITS_MCP_HEADER_1}\","
                + "\"X-Api-Key\":\"${QITS_MCP_HEADER_2}\"}}}}"),
        script);
  }

  @Test
  void aLaunchWithoutHeadersAddsNothingToTheEnvironment() {
    LaunchSpec spec =
        CodingAgentFactory.ofType(AgentType.CLAUDE)
            .mcpServer("browser", stdioMcp("qits-browser-mcp"))
            .chat();

    assertTrue(
        spec.environment().keySet().stream().noneMatch(k -> k.startsWith("QITS_MCP_HEADER_")),
        spec.environment().toString());
  }

  @Test
  void theSettingsCarryNoCredential() {
    // --settings stays inline: it holds hooks, plugins and paths, never a credential. Guarded so it
    // stays that way.
    for (Function<CodingAgent, LaunchSpec> shape : SHAPES) {
      JsonObject settings = ClaudeWorkLinksTest.settingsOf(shape.apply(agent()).script());
      String encoded = settings.encode();
      assertFalse(encoded.contains("qits-3028-not-a-real"), encoded);
      assertFalse(encoded.contains("Bearer"), encoded);
    }
  }
}
