package eu.wohlben.qits.agents;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import eu.wohlben.qits.commands.CommandOutputSink;
import eu.wohlben.qits.commands.CommandRegistry;
import eu.wohlben.qits.commands.GuardedInput;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * A desk-sized turn typed into a TUI whose event loop stalls (qits-2840). On 2026-11-29 the front
 * desk's Claude Code 2.1.283 stalled for 0.5 to 1.7 s at a time under memory pressure; everything
 * typed meanwhile reached it as one read, a paste, so the turn's Enter became a newline in the
 * input line and the turn was never submitted.
 *
 * <p>The suite's TUI is {@code fake-tui/FakeTui.java}, which reproduces the read semantics measured
 * on that version (a read that is a lone carriage return submits; a carriage return inside a larger
 * read is a newline; a read over 800 characters is a paste) and stalls on purpose. {@link
 * #theShippedClaudeCodeSubmitsATurnTypedWhileItStalls} runs the same turn against the real binary
 * when {@code QITS_CLAUDE_TUI_BIN} names one, with no credential and a dead API address: whether the
 * turn was submitted is read off the session transcript, which records it before any request.
 */
@EnabledOnOs(OS.LINUX)
class StalledTuiTurnTest {

  private static final long STALL_MILLIS = 1_500;

  /** About the size of a desk trigger, with real newlines, as qits types them. */
  private static final String DESK_TURN = deskTurn();

  @Test
  void theFixedPausesAloneLetAStalledTuiReadTheTurnAsOnePaste(@TempDir Path dir) throws Exception {
    CommandRegistry registry = new CommandRegistry(dir, 2_000);
    Path result = dir.resolve("result");
    startFakeTui(registry, "f1", dir, result);
    try {
      // The typing as it was before qits-2840: the chunks and the Enter on fixed pauses only.
      List<byte[]> chunks = TerminalTurns.chunks(DESK_TURN);
      for (int i = 0; i < chunks.size(); i++) {
        if (i > 0) {
          Thread.sleep(TerminalTurns.CHUNK_PAUSE);
        }
        registry.input("f1", chunks.get(i));
      }
      Thread.sleep(TerminalTurns.SUBMIT_PAUSE);
      registry.input("f1", TerminalTurns.enter());

      waitUntil(() -> !entries(result).isEmpty(), 10_000);
      Thread.sleep(STALL_MILLIS);
      List<String> entries = entries(result);
      assertTrue(entries.stream().noneMatch(e -> e.startsWith("SUBMIT")), "submitted: " + entries);
      assertTrue(entries.stream().anyMatch(e -> e.startsWith("PASTE")), "no paste: " + entries);
    } finally {
      registry.terminate("f1");
    }
  }

  @Test
  void aTurnTypedIntoAStalledTuiIsSubmittedWhole(@TempDir Path dir) throws Exception {
    CommandRegistry registry = new CommandRegistry(dir, 2_000);
    CommandsAgentCommands commands = new CommandsAgentCommands(null, registry, null);
    Path result = dir.resolve("result");
    startFakeTui(registry, "f2", dir, result);
    try {
      assertTrue(commands.sendKeystrokes("f2", DESK_TURN));

      waitUntil(() -> !entries(result).isEmpty(), 10_000);
      assertEquals(List.of("SUBMIT " + TerminalTurns.oneLine(DESK_TURN)), entries(result));
    } finally {
      registry.terminate("f2");
    }
  }

  @Test
  void aGuardedTurnTypedIntoAStalledTuiIsSubmittedWhole(@TempDir Path dir) throws Exception {
    CommandRegistry registry = new CommandRegistry(dir, 2_000);
    CommandsAgentCommands commands = new CommandsAgentCommands(null, registry, null);
    Path result = dir.resolve("result");
    startFakeTui(registry, "f3", dir, result);
    try {
      assertEquals(GuardedInput.WRITTEN, commands.sendKeystrokesUnlessDraft("f3", DESK_TURN));

      waitUntil(() -> !entries(result).isEmpty(), 10_000);
      assertEquals(List.of("SUBMIT " + TerminalTurns.oneLine(DESK_TURN)), entries(result));
    } finally {
      registry.terminate("f3");
    }
  }

  @Test
  @EnabledIfEnvironmentVariable(named = "QITS_CLAUDE_TUI_BIN", matches = ".+")
  void theShippedClaudeCodeSubmitsATurnTypedWhileItStalls(@TempDir Path dir) throws Exception {
    CommandRegistry registry = new CommandRegistry(dir, 2_000);
    CommandsAgentCommands commands = new CommandsAgentCommands(null, registry, null);
    Path config = dir.resolve("config");
    Path cwd = dir.resolve("cwd");
    Files.createDirectories(config);
    Files.createDirectories(cwd);
    String key = "sk-ant-api03-" + "x".repeat(80);
    Files.writeString(
        config.resolve(".claude.json"),
        new JsonObject()
            .put("hasCompletedOnboarding", true)
            .put("theme", "dark")
            .put(
                "customApiKeyResponses",
                new JsonObject()
                    .put("approved", new JsonArray().add(key.substring(key.length() - 20)))
                    .put("rejected", new JsonArray()))
            .put(
                "projects",
                new JsonObject()
                    .put(
                        cwd.toString(),
                        new JsonObject()
                            .put("hasTrustDialogAccepted", true)
                            .put("hasCompletedProjectOnboarding", true)))
            .encode());
    // The desk's own settings: the full-screen TUI.
    Files.writeString(config.resolve("settings.json"), "{\"tui\":\"fullscreen\",\"theme\":\"dark\"}");
    // This test may itself run inside a Claude Code session: its CLAUDE_CODE_* variables must not
    // reach the TUI under test, or it starts as that session's child.
    String script =
        "for v in $(env | sed -n 's/^\\(CLAUDE_CODE_[A-Z_]*\\|CLAUDECODE\\)=.*/\\1/p'); do unset \"$v\"; done; "
            + "export CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1; unset ANTHROPIC_AUTH_TOKEN; "
            + "cd '" + cwd + "' && exec '" + System.getenv("QITS_CLAUDE_TUI_BIN") + "'";
    Map<String, String> env =
        Map.of(
            "CLAUDE_CONFIG_DIR", config.toString(),
            "HOME", dir.toString(),
            "ANTHROPIC_API_KEY", key,
            "ANTHROPIC_BASE_URL", "http://127.0.0.1:9",
            "DISABLE_AUTOUPDATER", "1",
            "TERM", "xterm-256color");
    Recording sink = new Recording();
    registry.spawn("cc", script, env, (id, c, m) -> {}, null, sink);
    try {
      waitUntil(() -> registry.isRunning("cc"), 10_000);
      registry.resize("cc", 80, 24);
      waitUntil(() -> sink.text().contains("auto mode") || sink.text().contains("? for shortcuts"), 30_000);
      Thread.sleep(2_000);

      assertTrue(registry.signal("cc", "STOP"), "the TUI should have stopped");
      Thread typist = new Thread(() -> commands.sendKeystrokes("cc", DESK_TURN));
      typist.start();
      Thread.sleep(STALL_MILLIS);
      assertTrue(registry.signal("cc", "CONT"), "the TUI should have resumed");
      typist.join(60_000);

      waitUntil(() -> !prompts(config).isEmpty(), 15_000);
      assertEquals(List.of(TerminalTurns.oneLine(DESK_TURN)), prompts(config));
    } finally {
      registry.terminate("cc");
    }
  }

  // --- helpers ----------------------------------------------------------------------------------

  private static String deskTurn() {
    StringBuilder turn =
        new StringBuilder(
            "You are the delivery desk of project qits. Run `qits help guide` and follow your brief."
                + " Then act on what happened below. (desk trigger 4325e755-8376-4909-b499-"
                + "c02e88417bf0, 2026-11-29T15:16:03Z to 2026-11-29T15:31:03Z)\n\n"
                + "Needs your approval:\n");
    for (int i = 0; turn.length() < 1_450; i++) {
      turn.append("- qits-qits-rr-")
          .append(587 + i)
          .append(" (bump(qits-2738): 2 dependencies; waits on manual-review), fold 414bdef")
          .append(i)
          .append('\n');
    }
    return turn.append("\nSlots: running 4 of 4").toString();
  }

  private static void startFakeTui(CommandRegistry registry, String id, Path dir, Path result)
      throws Exception {
    Path source = Path.of(StalledTuiTurnTest.class.getResource("/fake-tui/FakeTui.java").toURI());
    String java = ProcessHandle.current().info().command().orElse("java");
    Recording sink = new Recording();
    registry.spawn(
        id,
        "stty raw -echo; exec '" + java + "' '" + source + "' " + STALL_MILLIS + " '" + result + "'",
        Map.of(),
        (cid, c, m) -> {},
        null,
        sink);
    waitUntil(() -> sink.text().contains("READY"), 60_000);
    assertTrue(sink.text().contains("READY"), "the fake TUI did not start: " + sink.text());
  }

  private static List<String> entries(Path result) {
    try {
      return Files.exists(result) ? Files.readAllLines(result, StandardCharsets.UTF_8) : List.of();
    } catch (IOException e) {
      return List.of();
    }
  }

  /** The real user prompts in every transcript under the config dir, in file order. */
  private static List<String> prompts(Path config) {
    List<String> prompts = new ArrayList<>();
    Path projects = config.resolve("projects");
    if (!Files.isDirectory(projects)) {
      return prompts;
    }
    try (Stream<Path> files = Files.walk(projects)) {
      for (Path file : files.filter(f -> f.toString().endsWith(".jsonl")).toList()) {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
          JsonObject entry;
          try {
            entry = new JsonObject(line);
          } catch (RuntimeException notJson) {
            continue;
          }
          if (!"user".equals(entry.getString("type")) || entry.getBoolean("isMeta", false)) {
            continue;
          }
          Object content = entry.getJsonObject("message", new JsonObject()).getValue("content");
          if (content instanceof String text) {
            prompts.add(text);
          } else if (content instanceof JsonArray blocks) {
            StringBuilder text = new StringBuilder();
            for (Object block : blocks) {
              if (block instanceof JsonObject json && "text".equals(json.getString("type"))) {
                text.append(json.getString("text"));
              }
            }
            prompts.add(text.toString());
          }
        }
      }
    } catch (IOException e) {
      return List.of();
    }
    return prompts;
  }

  private static final class Recording implements CommandOutputSink {
    private final StringBuilder text = new StringBuilder();

    @Override
    public synchronized void write(String data) {
      text.append(data);
    }

    @Override
    public boolean isOpen() {
      return true;
    }

    synchronized String text() {
      return text.toString();
    }
  }

  private static void waitUntil(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (System.nanoTime() < deadline) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(25);
    }
  }
}
