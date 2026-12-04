package eu.wohlben.qits.agents;

import static eu.wohlben.qits.agents.McpServers.httpMcp;
import static eu.wohlben.qits.agents.McpServers.stdioMcp;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * qits-3097: a Kimi interactive or one-off launch never carries an MCP header value — the {@code
 * qits} server's bearer, a catalog server's key — in its script, which is the command line of the
 * {@code bash -lc} that stays {@code kimi}'s parent. Each value travels in the launch environment as
 * {@code QITS_MCP_HEADER_<n>}, and the script writes {@code mcp.json} from those variables at run
 * time. The tests run the rendered script under bash with a fake {@code kimi} that keeps a copy of
 * the file it would have read.
 */
class KimiMcpHeadersTest {

  private static final String QITS_URL = "http://dev-qits-platform-access-mcp-service:8080/mcp";
  private static final String BEARER = "Bearer qits-3097-not-a-real-token";
  /** Every character the writer has to escape, and the ones bash would otherwise interpret. */
  private static final String AWKWARD_KEY =
      "qits-3097-not-a-real-key \\ \" ' ` $HOME ${HOME} $(id) & \\& %s\ttab\r\nnext";

  private static CodingAgent agent() {
    return CodingAgentFactory.ofType(AgentType.KIMI)
        .mcpServer("qits", httpMcp(QITS_URL, Map.of("Authorization", BEARER)))
        .allowedTools(List.of("mcp__qits__work_details"))
        .mcpServer("browser", stdioMcp("qits-browser-mcp"))
        .mcpServer(
            "stripe",
            httpMcp("https://mcp.stripe.com/v1", Map.of("X-Api-Key", AWKWARD_KEY, "Accept", "a")));
  }

  private static final List<Function<CodingAgent, LaunchSpec>> SHAPES =
      List.of(CodingAgent::start, a -> a.run("hi"));

  @Test
  void noShapeRendersAHeaderValueIntoItsScript() {
    for (Function<CodingAgent, LaunchSpec> shape : SHAPES) {
      String script = shape.apply(agent()).script();
      assertFalse(script.contains("qits-3097-not-a-real"), script);
      assertFalse(script.contains("Bearer"), script);
      assertTrue(script.contains("\"$QITS_MCP_HEADER_0\""), script);
      assertTrue(script.contains("> \"$KIMI_CODE_HOME/mcp.json\""), script);
    }
  }

  @Test
  void theEnvironmentCarriesEachValueUnderTheVariableTheScriptReads() {
    for (Function<CodingAgent, LaunchSpec> shape : SHAPES) {
      LaunchSpec spec = shape.apply(agent());
      assertEquals(
          Map.of(
              "QITS_MCP_HEADER_0", BEARER,
              "QITS_MCP_HEADER_1", "a",
              "QITS_MCP_HEADER_2", AWKWARD_KEY),
          spec.environment());
      for (String variable : spec.environment().keySet()) {
        assertTrue(spec.script().contains("\"$" + variable + "\""), spec.script());
      }
    }
  }

  @Test
  void theEnvironmentKeepsWhatTheLaunchWasGiven() {
    LaunchSpec spec = agent().environment("QITS_TOKEN_FILE", "/x").start();
    assertEquals("/x", spec.environment().get("QITS_TOKEN_FILE"));
    assertEquals(BEARER, spec.environment().get("QITS_MCP_HEADER_0"));
  }

  @Test
  void aConfigWithoutHeadersAddsNoEnvironmentAndNoWriterFunction() {
    LaunchSpec spec =
        CodingAgentFactory.ofType(AgentType.KIMI)
            .mcpServer("actions", httpMcp("http://localhost:8080/actions/mcp"))
            .start();
    assertEquals(Map.of(), spec.environment());
    assertFalse(spec.script().contains("qits_mcp_json"), spec.script());
    assertFalse(spec.script().contains("QITS_MCP_HEADER_"), spec.script());
  }

  @Test
  void theChatLaunchIsUnchanged() {
    LaunchSpec spec = agent().chat();
    assertEquals("exec kimi acp", spec.script());
    assertEquals(Map.of(), spec.environment());
  }

  @Test
  void theRenderedScriptWritesMcpJsonWithTheHeadersAsConfigured(@TempDir Path dir)
      throws Exception {
    for (Function<CodingAgent, LaunchSpec> shape : SHAPES) {
      Path out = Files.createDirectories(dir.resolve("out-" + SHAPES.indexOf(shape)));
      runWithFakeKimi(shape.apply(agent()), dir, out);

      JsonObject servers =
          new JsonObject(Files.readString(out.resolve("mcp.json"))).getJsonObject("mcpServers");
      assertEquals(
          new JsonObject().put("Authorization", BEARER),
          servers.getJsonObject("qits").getJsonObject("headers"));
      assertEquals(
          new JsonObject().put("Accept", "a").put("X-Api-Key", AWKWARD_KEY),
          servers.getJsonObject("stripe").getJsonObject("headers"));
      assertEquals(QITS_URL, servers.getJsonObject("qits").getString("url"));
      assertEquals(
          List.of("work_details"),
          servers.getJsonObject("qits").getJsonArray("enabledTools").getList());
      assertEquals("qits-browser-mcp", servers.getJsonObject("browser").getString("command"));

      assertEquals("600", Files.readString(out.resolve("mode")).strip(), "mcp.json is private");
      assertEquals(
          "", Files.readString(out.resolve("leaked")).strip(), "kimi inherits no header variable");
    }
  }

  /**
   * Runs {@code spec} under bash with its environment, {@code KIMI_CODE_HOME} pointing at a volume
   * home under {@code dir}, and a fake {@code kimi} first on the PATH that copies the launch-local
   * {@code mcp.json} (the EXIT trap removes the home), its mode, and the names of any {@code
   * QITS_MCP_HEADER_} variables it inherited into {@code out}.
   */
  private static void runWithFakeKimi(LaunchSpec spec, Path dir, Path out)
      throws IOException, InterruptedException {
    Path bin = Files.createDirectories(dir.resolve("bin"));
    Path kimi = bin.resolve("kimi");
    Files.writeString(
        kimi,
        "#!/bin/bash\n"
            + "cp \"$KIMI_CODE_HOME/mcp.json\" \"$QITS_TEST_OUT/mcp.json\"\n"
            + "stat -c %a \"$KIMI_CODE_HOME/mcp.json\" > \"$QITS_TEST_OUT/mode\"\n"
            + "{ env | grep -o '^QITS_MCP_HEADER_[0-9]*' || true; } > \"$QITS_TEST_OUT/leaked\"\n",
        StandardCharsets.UTF_8);
    Files.setPosixFilePermissions(kimi, PosixFilePermissions.fromString("rwxr-xr-x"));
    Path home = Files.createDirectories(dir.resolve("volume-home"));

    ProcessBuilder builder = new ProcessBuilder("bash", "-c", spec.script());
    builder.environment().putAll(spec.environment());
    builder.environment().put("KIMI_CODE_HOME", home.toString());
    builder.environment().put("QITS_TEST_OUT", out.toString());
    builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
    builder.redirectErrorStream(true);
    Process process = builder.start();
    String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    assertTrue(process.waitFor(30, TimeUnit.SECONDS), output);
    assertEquals(0, process.exitValue(), output);
  }
}
