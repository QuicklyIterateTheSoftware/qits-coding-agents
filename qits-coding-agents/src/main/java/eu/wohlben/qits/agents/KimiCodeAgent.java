package eu.wohlben.qits.agents;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Kimi Code harness — a {@link CodingAgent} that renders {@code kimi} command lines. Interactive
 * launches spin up a throwaway {@code KIMI_CODE_HOME} (a symlink farm back to the shared volume for
 * credentials/sessions, plus a launch-local {@code mcp.json} and, when session reporting is on, a
 * launch-local {@code config.toml} carrying the SessionStart report hook) and then run {@code kimi}
 * as the script's last command — deliberately not {@code exec}, which would replace the shell and
 * keep the farm's EXIT trap from ever firing. A one-off run uses {@code kimi -p '…' --output-format
 * stream-json}. Kimi ids are {@code session_<uuid>} rather than canonical UUIDs, and fresh sessions
 * cannot be pinned at launch — the daemon learns the id from the SessionStart hook.
 *
 * <p>Native chat rides the ACP JSON-RPC stdio protocol: {@link #chat()} renders {@code exec kimi
 * acp}, driven by an in-JVM ACP client ({@code eu.wohlben.qits.agents.acp}).
 */
public class KimiCodeAgent extends CodingAgent {

  /**
   * Kimi session ids are {@code session_<uuid>} today, but opaque on the ACP transport — accept any
   * {@code session_}-prefixed path-safe slug (a strict superset), so an id that was reported can also
   * be resumed.
   *
   * <p>The commands module guards the same ids on the way back in, with {@code
   * CommandService.KIMI_SESSION_PATTERN} = {@code [A-Za-z0-9_-]{1,64}} — no required prefix, but a
   * shorter cap. The two windows are <em>not</em> identical: this one admits up to 136 characters,
   * that one 64. Every id either harness actually mints is {@code session_} plus a UUID, 44
   * characters, so they agree in practice and have never disagreed in the field. Do not widen either
   * side without checking the other; a longer id would render into a launch here and then be refused
   * when the SessionStart hook reported it, which surfaces as a session that silently never gains
   * lineage.
   */
  private static final String KIMI_SESSION_PATTERN = "session_[A-Za-z0-9_-]{1,128}";

  /**
   * <strong>A deliberate no-op.</strong> Kimi Code has no counterpart to Claude's {@code
   * --append-system-prompt} on either of its channels — no flag on the CLI, no field on the ACP
   * {@code session/new} — so a desk's steering text has nowhere to go and is dropped here rather
   * than rendered into something that only looks like it works. The override exists so the drop is
   * <em>stated</em>: a silently unstored field would make a Kimi tickets desk read as configured
   * while the session behaved like the default one, which is exactly the failure a launch-time
   * asymmetry should not be allowed to hide. A Kimi desk is therefore steered by its tools and its
   * name alone. Give this a body the day the harness grows the seam.
   */
  @Override
  public CodingAgent appendSystemPrompt(String text) {
    if (text != null && !text.isBlank()) {
      note("Kimi Code has no system-prompt appendix on either channel, so this surface's steering"
          + " text was not rendered.");
    }
    return this;
  }

  /**
   * <strong>Kimi Code has no effort concept at all</strong> — no {@code --effort} flag on the CLI
   * (verified against 0.28.1) and no ACP field for one. A configured effort therefore renders
   * nothing, and the drop is <em>reported</em> rather than passed as an unknown flag (which the
   * harness would reject, turning a configuration mistake into a failed launch) or dropped silently
   * (which would leave an operator reading an effort level on a surface whose sessions never had
   * one).
   *
   * <p>The asymmetry is also why {@link HarnessCapabilities#effortSupported()} is false for this
   * harness rather than an empty list of Claude's values: the absence is the fact, and the editor
   * shows no effort control at all for a Kimi surface.
   */
  @Override
  public CodingAgent effort(String effort) {
    if (effort != null && !effort.isBlank()) {
      note(
          "Kimi Code has no effort concept, so the configured effort level '"
              + effort
              + "' was not rendered.");
    }
    return this;
  }

  /**
   * Kimi Code has no Remote Control mechanism — no flag, no control channel, nothing on ACP — so an
   * enabled knob on a Kimi surface renders nothing and says so, exactly like {@link #effort}.
   */
  @Override
  public CodingAgent remoteControl(String name) {
    if (name != null && !name.isBlank()) {
      note("Kimi Code has no Remote Control mechanism, so remote control was not enabled.");
    }
    return this;
  }

  @Override
  protected boolean isSessionIdValid(String value) {
    if (value == null) {
      return true;
    }
    return value.matches(KIMI_SESSION_PATTERN);
  }

  @Override
  protected void validateSessionConfiguration() {
    if (forkRequested) {
      throw new IllegalStateException("Kimi Code does not support fork");
    }
    super.validateSessionConfiguration();
  }

  @Override
  public LaunchSpec start() {
    validateSessionConfiguration();
    StringBuilder script = new StringBuilder();
    appendKimiHomePrelude(script);
    appendMcpConfig(script);
    appendSessionReportHook(script);
    StringBuilder command = new StringBuilder("kimi");
    if (skipPermissions) {
      command.append(" --yolo");
    }
    if (resumeSessionId != null) {
      command.append(" -S ").append(resumeSessionId);
    }
    if (model != null && !model.isBlank()) {
      command.append(" -m ").append(shellQuote(model));
    }
    if (initialContext != null && !initialContext.isBlank()) {
      command.append(' ').append(shellQuote(initialContext));
    }
    script.append('\n').append(command);
    return new LaunchSpec(script.toString(), true, withMcpHeaderEnv());
  }

  @Override
  public LaunchSpec run(String prompt) {
    validateSessionConfiguration();
    StringBuilder script = new StringBuilder();
    appendKimiHomePrelude(script);
    appendMcpConfig(script);
    appendSessionReportHook(script);
    StringBuilder command = new StringBuilder("kimi -p ").append(shellQuote(prompt));
    if (!plainTextOutput) {
      command.append(" --output-format stream-json");
    }
    if (model != null && !model.isBlank()) {
      command.append(" -m ").append(shellQuote(model));
    }
    script.append('\n').append(command);
    return new LaunchSpec(script.toString(), false, withMcpHeaderEnv());
  }

  /**
   * Kimi chat rides the ACP JSON-RPC stdio protocol: an in-JVM ACP client (see {@code
   * eu.wohlben.qits.agents.acp}) drives these pipes, normalizing {@code
   * session/update} notifications into the shared event envelope. Unlike the interactive/autonomous
   * shapes there is <strong>no</strong> per-launch {@code KIMI_CODE_HOME} symlink farm and
   * <strong>no</strong> {@code mcp.json} — the scoped MCP servers ride the ACP {@code session/new},
   * and credentials/sessions already live on the real volume home the container's {@code
   * KIMI_CODE_HOME} points at. A plain {@code exec} (no trap to fire) is right here; the process is
   * long-lived and managed exactly like Claude's stream-json chat.
   */
  @Override
  public LaunchSpec chat() {
    validateSessionConfiguration();
    return new LaunchSpec("exec kimi acp", false, environment);
  }

  /**
   * Renders the per-launch {@code KIMI_CODE_HOME} symlink farm. The container arrives with {@code
   * KIMI_CODE_HOME} pointing at the shared volume ({@code /claude-home/.kimi-code}); we capture that,
   * repoint {@code KIMI_CODE_HOME} at a throwaway dir, and symlink credentials, config, hooks, and
   * the session store back to the volume. The launch-local {@code mcp.json} is written into the
   * throwaway dir so concurrent launches never clobber each other's MCP scope.
   *
   * <p>When session reporting is on, {@code config.toml} is deliberately left out of the farm —
   * {@link #appendSessionReportHook} writes a launch-local copy instead, because the report hook's
   * URL is per-command.
   *
   * <p>The prelude is intentionally self-contained: it makes no assumption about what already exists
   * on the volume beyond the container-set {@code KIMI_CODE_HOME} env var.
   */
  private void appendKimiHomePrelude(StringBuilder script) {
    String farmEntries =
        sessionReportingUrl == null
            ? "config.toml tui.toml credentials oauth device_id"
            : "tui.toml credentials oauth device_id";
    script.append(
        "QITS_KIMI_HOME=\"$KIMI_CODE_HOME\"\n"
            + "export KIMI_CODE_HOME=\"$(mktemp -d /tmp/qits-kimi-XXXXXX)\"\n"
            + "trap 'rm -rf \"$KIMI_CODE_HOME\"' EXIT\n"
            + "for e in "
            + farmEntries
            + "; do\n"
            + "  [ -e \"$QITS_KIMI_HOME/$e\" ] && ln -s \"$QITS_KIMI_HOME/$e\" \"$KIMI_CODE_HOME/$e\"\n"
            + "done\n"
            + "mkdir -p \"$QITS_KIMI_HOME/sessions\"\n"
            + "ln -s \"$QITS_KIMI_HOME/sessions\" \"$KIMI_CODE_HOME/sessions\"\n"
            + "[ -e \"$QITS_KIMI_HOME/session_index.jsonl\" ] || : > \"$QITS_KIMI_HOME/session_index.jsonl\"\n"
            + "ln -s \"$QITS_KIMI_HOME/session_index.jsonl\" \"$KIMI_CODE_HOME/session_index.jsonl\"\n");
  }

  /**
   * The prefix of the launch environment variables that carry the MCP servers' header values — the
   * same name {@link ClaudeCodeAgent} uses (qits-3028).
   */
  static final String MCP_HEADER_ENV_PREFIX = ClaudeCodeAgent.MCP_HEADER_ENV_PREFIX;

  /**
   * The header values {@link #appendMcpConfig} kept out of the script, by the variable that carries
   * each one. Rendered into the launch's environment by {@link #withMcpHeaderEnv}.
   */
  private Map<String, String> mcpHeaderEnv = Map.of();

  /**
   * A bash function that prints its argument as a JSON string literal: backslash and double quote
   * escaped, and CR, LF and TAB as their JSON escapes (a header value carries no other control
   * character). The replacements are quoted, so bash 5.2's {@code patsub_replacement} does not
   * read a {@code &} in them.
   */
  private static final String JSON_STRING_FUNCTION =
      "qits_mcp_json() { local s=\"$1\" b='\\' q='\"'; s=\"${s//\"$b\"/\"$b$b\"}\";"
          + " s=\"${s//\"$q\"/\"$b$q\"}\"; s=\"${s//$'\\n'/\"${b}n\"}\";"
          + " s=\"${s//$'\\r'/\"${b}r\"}\"; s=\"${s//$'\\t'/\"${b}t\"}\"; printf '\"%s\"' \"$s\"; }";

  /**
   * Appends the script lines that write the scoped {@code mcp.json}, if any MCP servers are attached.
   *
   * <p><b>No header value is ever in the script</b> (qits-3097). The script is a command line: the
   * {@code bash -lc} that runs it stays the parent of {@code kimi} for the whole session, and its
   * {@code /proc/<pid>/cmdline} is readable by every process in the container. Kimi does not expand
   * {@code ${VAR}} in {@code mcp.json} (verified against 0.28.1: {@code headers} are sent verbatim,
   * and {@code bearerTokenEnvVar} only ever makes an {@code Authorization: Bearer}), so the script
   * writes the file itself: each value travels in the launch environment as {@code
   * QITS_MCP_HEADER_<n>}, owner-readable only, and the script prints the JSON as literal fragments
   * with {@link #JSON_STRING_FUNCTION} filling each value in from its variable at run time. The
   * variables are unset afterwards, so {@code kimi}'s tool shells do not inherit them.
   *
   * <p>The file is written under {@code umask 077} (0600) into the launch's own {@code mktemp -d}
   * home, which the EXIT trap removes.
   */
  private void appendMcpConfig(StringBuilder script) {
    if (mcpServers.isEmpty()) {
      return;
    }
    Map<String, String> headerEnv = new LinkedHashMap<>();
    JsonObject kimiServers = new JsonObject();
    for (Map.Entry<String, JsonObject> entry : mcpServers.entrySet()) {
      String key = entry.getKey();
      JsonObject kimiConfig = headersByMarker(entry.getValue(), headerEnv);
      List<String> enabled = enabledToolsFor(key);
      if (!enabled.isEmpty()) {
        kimiConfig.put("enabledTools", new JsonArray(enabled));
      }
      kimiServers.put(key, kimiConfig);
    }
    mcpHeaderEnv = Map.copyOf(headerEnv);
    String json = new JsonObject().put("mcpServers", kimiServers).encode();

    script.append('\n');
    if (!headerEnv.isEmpty()) {
      script.append(JSON_STRING_FUNCTION).append('\n');
    }
    script.append("( umask 077; {\n");
    int from = 0;
    for (String variable : headerEnv.keySet()) {
      String marker = "\"" + marker(variable) + "\"";
      int at = json.indexOf(marker, from);
      if (at < 0) {
        throw new IllegalStateException("MCP header marker vanished from the rendered config");
      }
      script.append("printf '%s' ").append(shellQuote(json.substring(from, at))).append('\n');
      script.append("qits_mcp_json \"$").append(variable).append("\"\n");
      from = at + marker.length();
    }
    script
        .append("printf '%s\\n' ")
        .append(shellQuote(json.substring(from)))
        .append("\n} > \"$KIMI_CODE_HOME/mcp.json\" )");
    if (!headerEnv.isEmpty()) {
      script.append("\nunset -f qits_mcp_json\nunset");
      for (String variable : headerEnv.keySet()) {
        script.append(' ').append(variable);
      }
    }
  }

  /**
   * {@code config} with every header value replaced by a marker naming the variable that now
   * carries it, the value put into {@code headerEnv} under that name. Numbered in render order, so a
   * render is deterministic. The marker carries a character Vert.x escapes in JSON (U+0001),
   * so no URL, name or tool in the config can render the same text.
   */
  private static JsonObject headersByMarker(JsonObject config, Map<String, String> headerEnv) {
    JsonObject copy = config.copy();
    JsonObject headers = copy.getJsonObject("headers");
    if (headers == null || headers.isEmpty()) {
      return copy;
    }
    JsonObject marked = new JsonObject();
    for (String name : headers.fieldNames()) {
      String variable = MCP_HEADER_ENV_PREFIX + headerEnv.size();
      headerEnv.put(variable, headers.getString(name));
      marked.put(name, "\u0001" + variable + "\u0001");
    }
    return copy.put("headers", marked);
  }

  /** The encoded form of a {@link #headersByMarker} marker, without its quotes. */
  private static String marker(String variable) {
    return "\\u0001" + variable + "\\u0001";
  }

  /**
   * {@link #environment} with the MCP header values ({@link #appendMcpConfig}) layered on top, or
   * {@link #environment} itself when there are none. Called after {@link #appendMcpConfig}.
   */
  private Map<String, String> withMcpHeaderEnv() {
    if (mcpHeaderEnv.isEmpty()) {
      return environment;
    }
    Map<String, String> merged = new HashMap<>(environment);
    merged.putAll(mcpHeaderEnv);
    return merged;
  }

  /**
   * The agent-activity lifecycle hooks Kimi reports. {@code SessionStart} is always emitted (it
   * drives session-lineage); the turn-boundary events are added only when {@link #activityTracking}
   * is on. Names match Claude's hook events — verify against the pinned Kimi CLI's {@code [[hooks]]}
   * vocabulary; an event Kimi doesn't recognize simply never fires (harmless).
   */
  private static final List<String> ACTIVITY_EVENTS =
      List.of("UserPromptSubmit", "Stop", "Notification", "SessionEnd");

  /**
   * Appends the launch-local {@code config.toml} carrying this launch's activity hooks. Kimi's only
   * hook channel is a {@code [[hooks]]} entry in {@code config.toml} — there is no per-launch flag
   * like Claude's {@code --settings} — and the report URL is per-command, so a static volume-level
   * hook can't carry it. Instead the launch copies the volume's {@code config.toml} into the
   * throwaway home and appends one {@code [[hooks]]} block per event, each POSTing the hook's stdin
   * JSON ({@code {hook_event_name, session_id, …}}) to the daemon's loopback hook webhook. {@code
   * SessionStart} is always appended (lineage); the turn-boundary events follow when {@link
   * #activityTracking} is on. Must run after {@link #appendKimiHomePrelude} (it writes into the
   * throwaway home) and before the {@code kimi} invocation.
   */
  private void appendSessionReportHook(StringBuilder script) {
    if (sessionReportingUrl == null) {
      return;
    }
    if (sessionReportingUrl.contains("'")) {
      // Defense in depth: the URL is composed of a fixed loopback host, a port, and a UUID command
      // id, none of which can contain a quote — but it ends up inside a TOML literal string.
      throw new IllegalArgumentException(
          "Session-reporting URL must not contain quotes: " + sessionReportingUrl);
    }
    String post =
        "curl -fsS -m 5 -X POST -H \"Content-Type: application/json\" --data-binary @- "
            + sessionReportingUrl;
    script.append(
        "\n{ [ ! -e \"$QITS_KIMI_HOME/config.toml\" ] || cat \"$QITS_KIMI_HOME/config.toml\"; }"
            + " > \"$KIMI_CODE_HOME/config.toml\"\n");
    script.append("cat >> \"$KIMI_CODE_HOME/config.toml\" <<'EOF'\n");
    appendHookBlock(script, "SessionStart", post); // always — session-lineage
    if (activityTracking) {
      for (String event : ACTIVITY_EVENTS) {
        appendHookBlock(script, event, post);
      }
    }
    script.append("EOF");
  }

  /** One {@code [[hooks]]} TOML block wiring {@code event} to the report {@code command}. */
  private static void appendHookBlock(StringBuilder script, String event, String command) {
    script
        .append("\n[[hooks]]\n")
        .append("event = \"")
        .append(event)
        .append("\"\n")
        .append("command = '")
        .append(command)
        .append("'\n");
  }

  /**
   * Kimi's {@code enabledTools} is per-server and takes bare tool names. The shared allowlists use
   * the Claude-prefixed {@code mcp__<server>__<tool>} form for every server — strip the prefix for
   * the server we are configuring.
   */
  private List<String> enabledToolsFor(String serverKey) {
    return stripServerPrefix(serverKey, allowedTools);
  }

  /**
   * Strips the Claude-prefixed {@code mcp__<server>__} from the tools that belong to {@code
   * serverKey}, yielding the bare per-server names kimi's {@code enabledTools} takes (both the
   * file-based {@code mcp.json} and the ACP {@code session/new} channel use this form). Shared with
   * the ACP chat launch, which builds its allowlist from the same {@code READ_ONLY_*} lists.
   */
  public static List<String> stripServerPrefix(String serverKey, List<String> tools) {
    return stripServerPrefix(serverKey, tools, false);
  }

  /**
   * {@link #stripServerPrefix(String, List)}, optionally keeping the names that carry no prefix.
   *
   * <p>The built-in lists are shipped constants and every entry is prefixed, so a name without one
   * is a mistake and dropping it is right. An <b>external catalog</b> server's list is typed by an
   * operator, who will reasonably write either form; keeping the bare names means the same catalog
   * entry pre-approves the same tools on both harnesses instead of silently approving none on Kimi.
   */
  public static List<String> stripServerPrefix(
      String serverKey, List<String> tools, boolean keepUnprefixed) {
    if (keepUnprefixed) {
      String prefix = "mcp__" + serverKey + "__";
      List<String> result = new ArrayList<>();
      for (String tool : tools) {
        result.add(tool.startsWith(prefix) ? tool.substring(prefix.length()) : tool);
      }
      return result;
    }
    String prefix = "mcp__" + serverKey + "__";
    List<String> result = new ArrayList<>();
    for (String tool : tools) {
      if (tool.startsWith(prefix)) {
        result.add(tool.substring(prefix.length()));
      }
    }
    return result;
  }

  // --- the capability probe ---------------------------------------------------------------------

  /**
   * Kimi Code's report: the version from {@code kimi --version}, and the model aliases from {@code
   * kimi provider list --json} — a genuinely machine-readable catalogue, which is the asymmetry that
   * makes the capability report an abstraction rather than a list.
   *
   * <p>{@code effortSupported} is <b>false</b>, and not because the probe found nothing: the CLI has
   * no {@code --effort} flag at all (verified against 0.28.1, whose own {@code --help} lists {@code
   * -m/--model} and no effort option). The absence is a fact about the harness, so the editor shows
   * no effort control for a Kimi surface rather than a disabled one carrying Claude's values. The
   * config schema does carry a per-model-alias {@code supportEfforts}, which is a property of a
   * provider's model rather than a session flag this platform could set, and it is deliberately not
   * read here.
   *
   * <p>An empty catalogue is not a failure. A container whose {@code config.toml} configures no
   * providers answers {@code {"providers":{},"models":{}}}, and that is exactly true — which is also
   * why nothing is shipped as a Kimi fallback: there is no alias set that would be true of any
   * particular container.
   */
  @Override
  public HarnessCapabilities capabilities(
      ProcessRunner processes, Path cwd, Map<String, String> environment) {
    ProcessRunner.Result providers =
        processes.exec(
            List.of("kimi", "provider", "list", "--json"), cwd, environment, PROBE_TIMEOUT);
    if (providers.timedOut() || providers.exitCode() != 0) {
      return HarnessCapabilities.shipped(
          AgentType.KIMI,
          providers.timedOut()
              ? "kimi provider list --json did not answer within "
                  + PROBE_TIMEOUT.toSeconds()
                  + "s"
              : "kimi provider list --json exited " + providers.exitCode());
    }
    List<String> models = parseModelAliases(providers.stdout());
    return new HarnessCapabilities(
        AgentType.KIMI,
        ClaudeCodeAgent.parseVersion(
            processes.exec(List.of("kimi", "--version"), cwd, environment, PROBE_TIMEOUT)),
        models,
        models != null,
        // No effort flag at all. Not an empty list of somebody else's levels.
        false,
        List.of(),
        false,
        "",
        models == null,
        models == null ? "kimi provider list --json did not answer the providers/models shape" : "");
  }

  /**
   * The model aliases out of {@code kimi provider list --json}, which prints the raw
   * providers/models config: {@code {"providers":{"<id>":{…}},"models":{"<alias>":{"provider":"<id>",
   * "model":"…"}}}}. The <em>keys</em> of {@code models} are the aliases {@code -m} takes, in the
   * order the config holds them, and the value's {@code provider} is which provider serves it.
   *
   * @return the aliases, or null when the output is not that shape — which is a probe failure rather
   *     than an empty catalogue, and the two must not look alike
   */
  static List<String> parseModelAliases(String json) {
    eu.wohlben.qits.agents.json.Json root = eu.wohlben.qits.agents.json.Json.parse(json);
    if (!root.isObject() || !root.path("models").isObject()) {
      return null;
    }
    return List.copyOf(root.path("models").fields().keySet());
  }

  /**
   * Kimi Code persists a session's transcript under {@code
   * $KIMI_CODE_HOME/sessions/<workDirKey>/<sessionId>/agents/main/wire.jsonl}, where {@code
   * workDirKey} is {@code wd_<basename(cwd)>_<sha256(cwd)[:12]>} — e.g. {@code /workspace} → {@code
   * wd_workspace_c52ddf65534b}. Verified against CLI 0.28.1 and pinned by a regression test (this is
   * NOT Claude's non-alphanumeric→{@code -} escaping, despite the similar purpose).
   */
  @Override
  public Path transcriptPath(String cwd, String sessionId) {
    return Path.of("sessions", workDirKey(cwd), sessionId, "agents", "main", "wire.jsonl");
  }

  /**
   * Subagent sidechains live as sibling {@code agents/<subagentId>/wire.jsonl} files under the same
   * session dir.
   */
  @Override
  public Path subagentsDir(String cwd, String sessionId) {
    return Path.of("sessions", workDirKey(cwd), sessionId, "agents");
  }

  /**
   * Kimi's per-working-directory session bucket: {@code wd_<basename>_<sha256(cwd)[:12]>}. The
   * basename keeps it human-recognizable; the hash of the full path disambiguates same-named dirs
   * (verified: {@code /tmp} → {@code wd_tmp_e9671acd2448}, {@code /tmp/probe-nest/sub} → {@code
   * wd_sub_7e6a66d1ac42}).
   */
  private static String workDirKey(String cwd) {
    String base = Path.of(cwd).getFileName() == null ? "" : Path.of(cwd).getFileName().toString();
    return "wd_" + base + "_" + sha256Hex(cwd).substring(0, 12);
  }

  private static String sha256Hex(String value) {
    try {
      byte[] digest =
          MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder(digest.length * 2);
      for (byte b : digest) {
        hex.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
      }
      return hex.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is required by the platform", e);
    }
  }

  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }
}
