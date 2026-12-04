package eu.wohlben.qits.agents;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Claude Code harness — a {@link CodingAgent} that renders its accumulated configuration into a
 * {@code claude} command. Interactive launches {@code exec claude}; a one-off run uses {@code claude
 * -p …}. Attached MCP servers are merged into one {@code --strict-mcp-config --mcp-config '{…}'},
 * whose header values travel in the launch environment rather than on the command line (see {@link
 * #headersByReference}), and the collected allowlist into a single {@code --allowedTools '…'}; an autonomous run adds {@code
 * --dangerously-skip-permissions}.
 *
 * <p>An interactive launch with Remote Control on also writes a debug log, {@link
 * #remoteControlLogPath}, because whether the claude.ai session was archived at exit is recorded
 * nowhere else (qits-1779); see {@link RemoteControlLog}.
 *
 * <p>The initial context / prompt is embedded directly as a shell-quoted argument (single-quoting is
 * injection-safe for any content), so a prompt can come from anywhere the caller reads it — a
 * literal, a classpath resource, a request body — without a side file.
 */
public class ClaudeCodeAgent extends CodingAgent {

  /** Set on the interactive harness, so it does not ask whether to trust the agent's folder. */
  static final String SANDBOXED = "CLAUDE_CODE_SANDBOXED";

  /**
   * The settings that turn off Claude's own attribution: no {@code Co-Authored-By} or {@code
   * Claude-Session} trailer on a commit, no "Generated with Claude Code" line on a PR. A commit names
   * the agent that made it, not the harness (qits-1666). No environment variable does this, and
   * the shared settings file sits on a volume every container uses, so each launch passes it in its
   * own {@code --settings}. The empty-fields form works from CLI 2.0.62 on.
   */
  static final String NO_ATTRIBUTION =
      "{\"attribution\":{\"commit\":\"\",\"pr\":\"\",\"sessionUrl\":false}}";

  /** {@link #NO_ATTRIBUTION} as a {@code --settings} argument, for a launch with no other settings. */
  public static String noAttributionFlag() {
    return " --settings " + shellQuote(NO_ATTRIBUTION);
  }

  /**
   * The interactive REPL. With Remote Control on and a session id the launch knows, it also passes
   * {@code --debug-file} at {@link #remoteControlLogPath}: the debug log is the only place {@code
   * claude} records whether it archived its claude.ai session on the way out (qits-1779). Without a
   * known session id there is nothing to name the file by, and none is written; with Remote Control
   * off there is nothing to record.
   */
  @Override
  public LaunchSpec start() {
    StringBuilder command = new StringBuilder("exec claude");
    if (flatOutput) {
      // --ax-screen-reader renders flat text (no alternate-screen TUI/animations), so the PTY
      // session log captures the readable conversation instead of terminal control sequences that
      // get wiped when the interactive UI exits.
      command.append(" --ax-screen-reader");
    }
    if (initialContext != null && !initialContext.isBlank()) {
      command.append(' ').append(shellQuote(initialContext));
    }
    if (remoteControlName != null) {
      // --remote-control [name], verified against CLI 2.1.226: "Start an interactive session with
      // Remote Control enabled (optionally named)". Interactive only — the flag parses under
      // --print and is dropped on the headless branch, which is why the chat shapes enable it over
      // the control channel instead and never set this field. The name is passed because the
      // auto-generated one is hostname-derived and every platform session would look alike in the
      // claude.ai session list; see AgentRemoteControl.
      command.append(" --remote-control ").append(shellQuote(remoteControlName));
    }
    appendFlags(command, true);
    String remoteSession = remoteControlLogSessionId();
    if (remoteControlName != null && remoteSession != null) {
      // A Remote Control session archives its claude.ai listing on SIGTERM, and says whether it did
      // only in the debug log (qits-1779) — "[code-session] Archive cse_… status=200", "[remote-
      // bridge] Torn down (archive=200)". The platform runs without a debug file, so a session that
      // stayed listed on claude.ai left no evidence of why; this gives it one, beside the
      // transcript, for the daemon to read (and compact) at harness exit through RemoteControlLog.
      // --debug-file creates the missing project directory itself and leaves the TUI under a PTY
      // undisturbed (verified against CLI 2.1.283). No --debug <categories>: most lines carry no
      // category, so it does not shrink the file; the compaction at exit does.
      //
      // The config dir is the harness's own CLAUDE_CONFIG_DIR, which only the launch's shell knows,
      // so it renders as an expansion. The rest is one quoted literal, the remoteControlLogPath the
      // daemon resolves again: a render is never told its cwd, so it names the one every launch
      // runs in, the container checkout (AgentTranscriptService.CONTAINER_CWD) — the same
      // convention the transcript lookups lean on, and the one that keeps both ends in agreement.
      command
          .append(" --debug-file \"${CLAUDE_CONFIG_DIR:-$HOME/.claude}\"/")
          .append(
              shellQuote(
                  remoteControlLogPath(AgentTranscriptService.CONTAINER_CWD, remoteSession)
                      .toString()));
    }
    // The interactive TUI asks whether to trust a folder it has not seen, before it reads the seed
    // turn. Every agent worktree is a new folder, so every launch would wait on that question. The
    // harness runs in a workspace container, which is the sandbox; CLAUDE_CODE_SANDBOXED tells
    // Claude Code so, and it then trusts the folder (verified against CLI 2.1.296).
    Map<String, String> env = new HashMap<>(withEgressProxy());
    env.put(SANDBOXED, "1");
    return new LaunchSpec(command.toString(), true, env);
  }

  @Override
  public LaunchSpec run(String prompt) {
    StringBuilder command = new StringBuilder("claude -p ").append(shellQuote(prompt));
    appendFlags(command, false);
    return new LaunchSpec(command.toString(), false, withEgressProxy());
  }

  @Override
  public LaunchSpec chat() {
    // Bidirectional stream-json: user messages are fed on stdin as JSON, structured events
    // (assistant messages, tool calls, result) come back on stdout — driven programmatically over
    // plain pipes, not a PTY. --verbose emits every event, not just the final result.
    // --include-hook-events surfaces hook lifecycle events (e.g. Stop) in the stream, giving the
    // daemon turn-boundary awareness for busy/idle detection and well-timed service-event
    // injection. exec'd because the process is long-lived and managed.
    StringBuilder command =
        new StringBuilder(
            "exec claude --print --input-format stream-json --output-format stream-json"
                + " --include-hook-events --verbose");
    appendFlags(command, false);
    return new LaunchSpec(command.toString(), false, withEgressProxy());
  }

  /**
   * The overlay key naming this container's qits-egress forward proxy — {@code host:port} of the
   * local listener {@code qits-trust-init}'s {@code 50-egress.sh} hook starts, present once a
   * container has been cut over and absent or blank on one with the proxy switched off ({@code
   * QITS_EGRESS=off}). See the dossier page "Reaching the proxy from every agent container".
   */
  static final String QITS_EGRESS_PROXY = "QITS_EGRESS_PROXY";

  /**
   * The overlay key naming the bearer this launch's shell itself acts as. Not this class's own
   * concern otherwise — {@link AgentLaunchService} is what turns it into the platform MCP servers'
   * Authorization header — but the egress proxy wants the very same credential: the agent's shell
   * and its tools should act as one principal, audited as one principal.
   */
  static final String QITS_TOKEN = "QITS_TOKEN";

  /**
   * The real process environment, read only when a key is missing or blank in the launch's own
   * overlay. The image init hook ({@code 50-egress.sh}, dossier page "Reaching the proxy") exports
   * {@link #QITS_EGRESS_PROXY} straight into the daemon's own process environment — {@code
   * System.getenv}, never the launch's {@code environment} overlay — so a renderer that read only
   * {@code environment} would never see it for any launch whose overlay does not separately repeat
   * it. {@link #QITS_TOKEN} is the same story for a project agent or a desk session, whose token is
   * the container's own and never re-applied as an overlay entry. Package-private and mutable so a
   * test can drive a process environment without touching the real one.
   */
  static java.util.function.Function<String, String> processEnv = System::getenv;

  /**
   * Resolves {@code key} from the launch's own overlay first, falling back to {@link #processEnv}
   * when the overlay has no non-blank value for it. The overlay wins when it has one — a workspace's
   * per-agent {@code QITS_TOKEN}, applied as an overlay entry, must still be the credential the proxy
   * sees even though the container's own token is sitting in the process environment underneath it —
   * and the process environment is read only as a fallback, never to override an overlay value.
   */
  private static String resolveEnv(Map<String, String> environment, String key) {
    String overlaid = environment == null ? null : environment.get(key);
    if (overlaid != null && !overlaid.isBlank()) {
      return overlaid;
    }
    return processEnv.apply(key);
  }

  /**
   * The proxy env vars that route this session's outbound HTTP through qits-egress's forward proxy,
   * authenticated as the bearer this launch's shell itself carries ({@code
   * http://agent:<url-encoded QITS_TOKEN>@<QITS_EGRESS_PROXY>}) — so a Bash tool's children inherit
   * the same proxy, and qits-egress's audit names the session's own principal rather than a fixed
   * one. Empty when either half of the pair is missing from both {@code environment} and the process
   * environment — a container with the proxy off, or a launch with no token to act as at all —
   * which is every launch before this epic and the whole of {@link #QITS_EGRESS_PROXY}'s "without
   * the proxy nothing changes" guarantee.
   *
   * <p>Resolves each key through {@link #resolveEnv}: the launch's own overlay first — the caller,
   * {@link AgentLaunchService#render}, applies the launch's overlay to the agent before asking it to
   * render anything, including a per-agent {@code QITS_TOKEN} applied outside this class — and,
   * failing that, the process environment the daemon itself runs under, which is where the image
   * init hook exports {@link #QITS_EGRESS_PROXY} and where a project agent's or a desk's own {@code
   * QITS_TOKEN} actually lives (qits-2658 live bug: neither was ever in {@code environment} for those
   * launches, so the proxy was never set and {@code skipWebFetchPreflight} was never added).
   */
  static Map<String, String> egressProxyEnv(Map<String, String> environment) {
    String proxy = resolveEnv(environment, QITS_EGRESS_PROXY);
    String token = resolveEnv(environment, QITS_TOKEN);
    if (proxy == null || proxy.isBlank() || token == null || token.isBlank()) {
      return Map.of();
    }
    String url = "http://agent:" + urlEncode(token.trim()) + "@" + proxy.trim();
    return Map.of(
        "HTTPS_PROXY", url,
        "https_proxy", url,
        "HTTP_PROXY", url,
        "http_proxy", url);
  }

  /**
   * {@link #environment} with {@link #egressProxyEnv} and the MCP header values ({@link
   * #headersByReference}) layered on top, or {@link #environment}
   * itself, unchanged, when there is nothing to add — one call site for every launch shape, and the
   * identity return is what keeps "without the proxy nothing changes" true at the reference level
   * too, not only at the value level.
   */
  private Map<String, String> withEgressProxy() {
    Map<String, String> proxy = egressProxyEnv(environment);
    if (proxy.isEmpty() && mcpHeaderEnv.isEmpty()) {
      return environment;
    }
    Map<String, String> merged = new HashMap<>(environment);
    merged.putAll(proxy);
    merged.putAll(mcpHeaderEnv);
    return merged;
  }

  /**
   * The prefix of the launch environment variables that carry the MCP servers' header values
   * (qits-3028). The {@code --mcp-config} JSON names each one as {@code ${QITS_MCP_HEADER_<n>}}, and
   * the harness expands it when it connects (verified against CLI 2.1.283, inline and from a file).
   */
  static final String MCP_HEADER_ENV_PREFIX = "QITS_MCP_HEADER_";

  /**
   * The header values {@link #appendFlags} moved out of the {@code --mcp-config} JSON, by the
   * variable that now carries each one. Rendered into the launch's environment by {@link
   * #withEgressProxy}, which every shape calls after {@link #appendFlags}.
   */
  private Map<String, String> mcpHeaderEnv = Map.of();

  /**
   * {@code config} with every header value replaced by a {@code ${QITS_MCP_HEADER_<n>}} reference,
   * the value itself put into {@code headerEnv} under that name. A header value is a credential —
   * the {@code qits} server's bearer, a catalog server's key — and the rendered script is a command
   * line: {@code /proc/<pid>/cmdline} of the {@code claude} process (and of the {@code bash -lc}
   * that stays its parent for {@code claude -p}) is readable by every process in the container, and
   * {@code ps} and {@code pgrep -a} print it into transcripts (qits-3028). The process environment
   * is readable by its owner only. Numbered in render order — servers as attached, headers as
   * {@link McpServers#httpMcp(String, Map)} sorted them — so a render is deterministic. A config
   * without headers is returned as it is.
   */
  private static JsonObject headersByReference(JsonObject config, Map<String, String> headerEnv) {
    JsonObject headers = config.getJsonObject("headers");
    if (headers == null || headers.isEmpty()) {
      return config;
    }
    JsonObject referenced = new JsonObject();
    for (String name : headers.fieldNames()) {
      String variable = MCP_HEADER_ENV_PREFIX + headerEnv.size();
      headerEnv.put(variable, headers.getString(name));
      referenced.put(name, "${" + variable + "}");
    }
    return config.copy().put("headers", referenced);
  }

  /**
   * Percent-encodes {@code value} for a URL's userinfo component — RFC 3986 unreserved characters
   * ({@code A-Za-z0-9-_.~}) literal, everything else {@code %XX}. {@link java.net.URLEncoder}
   * answers the wrong standard here (form encoding: a space becomes {@code +}, not {@code %20}), and
   * a bearer token can hold characters a basic-auth URL userinfo cannot without escaping — {@code /}
   * and {@code +} out of base64, or a literal {@code @} or {@code :}.
   */
  static String urlEncode(String value) {
    StringBuilder encoded = new StringBuilder();
    for (byte raw : value.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
      int b = raw & 0xFF;
      if ((b >= 'A' && b <= 'Z')
          || (b >= 'a' && b <= 'z')
          || (b >= '0' && b <= '9')
          || b == '-'
          || b == '_'
          || b == '.'
          || b == '~') {
        encoded.append((char) b);
      } else {
        encoded.append('%').append(String.format("%02X", b));
      }
    }
    return encoded.toString();
  }

  /**
   * Appends the session flags, the model, the system-prompt appendix, the MCP config, the allowlist,
   * the settings layer (session-report hooks, on the interactive REPL the work-item affordances, and
   * the agent config dir's memory and plugin set), the agent config dir as a plugin and the
   * skip-permissions flag.
   *
   * @param interactive whether this is the REPL {@link #start()} renders — the only shape with a
   *     footer and a status line for {@link #workLinks} to put anything in
   */
  private void appendFlags(StringBuilder command, boolean interactive) {
    validateSessionConfiguration();
    if (resumeSessionId != null) {
      command.append(" --resume ").append(resumeSessionId);
      if (forkRequested) {
        command.append(" --fork-session --session-id ").append(sessionId);
      }
    } else if (sessionId != null) {
      command.append(" --session-id ").append(sessionId);
    }
    if (model != null && !model.isBlank()) {
      command.append(" --model ").append(shellQuote(model));
    }
    if (effort != null && !effort.isBlank()) {
      // --effort <level>, whose --help enumerates (low, medium, high, xhigh, max) — but the launch
      // renders whatever string the configuration holds rather than checking it against that list.
      // The levels depend on the model, the list belongs to the binary in the image, and a launch
      // that second-guessed it would be this platform hardcoding a catalogue again. An unknown
      // level fails at the harness, where the answer is authoritative.
      command.append(" --effort ").append(shellQuote(effort));
    }
    if (autocompact != null && !autocompact.isBlank()) {
      // --autocompact <size>: the context size the session compacts at, passed as configured.
      command.append(" --autocompact ").append(shellQuote(autocompact));
    }
    String appendix = systemPromptAppendix == null ? "" : systemPromptAppendix;
    if (agentConfigDir != null) {
      appendix =
          (appendix.isBlank() ? "" : appendix + "\n\n") + skillsSentence(agentConfigDir);
    }
    if (!appendix.isBlank()) {
      // --append-system-prompt, not --system-prompt: the harness's own prompt is what makes the
      // tools and the checkout usable, and replacing it to add a desk's steering would cost far
      // more than it buys.
      command.append(" --append-system-prompt ").append(shellQuote(appendix));
    }
    if (!mcpServers.isEmpty()) {
      Map<String, String> headerEnv = new LinkedHashMap<>();
      JsonObject servers = new JsonObject();
      mcpServers.forEach((key, config) -> servers.put(key, headersByReference(config, headerEnv)));
      mcpHeaderEnv = Map.copyOf(headerEnv);
      String json = new JsonObject().put("mcpServers", servers).encode();
      command.append(" --strict-mcp-config --mcp-config ").append(shellQuote(json));
    }
    if (!allowedTools.isEmpty()) {
      command.append(" --allowedTools ").append(shellQuote(String.join(",", allowedTools)));
    }
    JsonObject settings = sessionReportingUrl != null ? activityHookSettings() : null;
    if (interactive && workLinks) {
      settings = withWorkLinks(settings != null ? settings : new JsonObject());
    }
    if (agentConfigDir != null) {
      // The agent's own layer goes into the same --settings: the CLI keeps only the last of several
      // (verified against 2.1.283), so a second flag would silently drop the hooks. Both keys are
      // honoured from flag settings, and enabledPlugins there outranks the shared user settings —
      // which is why every plugin the shared file enables and the agent's does not is rendered
      // false rather than left out (see AgentPluginService#launchEnabledPlugins).
      settings = settings != null ? settings : new JsonObject();
      settings.put("autoMemoryDirectory", agentConfigDir.resolve("memory").toString());
    }
    if (agentConfigDir != null || !disabledPlugins.isEmpty()) {
      // A plugin the launch runs without is false here, over the agent's own layer: the same one
      // enabledPlugins, so a launch with no config checkout still keeps a single --settings flag.
      settings = settings != null ? settings : new JsonObject();
      JsonObject plugins = agentEnabledPlugins.copy();
      disabledPlugins.stream().sorted().forEach(id -> plugins.put(id, false));
      settings.put("enabledPlugins", plugins);
    }
    settings = settings != null ? settings : new JsonObject();
    String egressProxy = resolveEnv(environment, QITS_EGRESS_PROXY);
    if (egressProxy != null && !egressProxy.isBlank()) {
      // qits-egress already enforces this container's outbound policy and audit at the proxy
      // (qits-2525), so Claude's own WebFetch preflight — which refuses a private host outright —
      // is redundant here, and would block exactly the traffic the proxy exists to allow through.
      // The image init hook exports QITS_EGRESS_PROXY into the process environment, not into this
      // launch's own `environment` overlay (see resolveEnv), so this must fall back the same way
      // egressProxyEnv does.
      settings.put("skipWebFetchPreflight", true);
    }
    // Always last into the one --settings, so every launch carries it.
    settings.mergeIn(new JsonObject(NO_ATTRIBUTION));
    command.append(" --settings ").append(shellQuote(settings.encode()));
    if (agentConfigDir != null) {
      // The checkout carries .claude-plugin/plugin.json, so it loads as a plugin and its skills/ are
      // this session's skills.
      command.append(" --plugin-dir ").append(shellQuote(agentConfigDir.toString()));
    }
    if (skipPermissions) {
      command.append(" --dangerously-skip-permissions");
    }
  }

  /**
   * The system-prompt sentence telling a session with an agent config dir where the skills it writes
   * for later agents go — the checkout's {@code skills/}, which a person reviews before it is shared.
   */
  static String skillsSentence(Path agentConfigDir) {
    return "Skills you write for every later agent go in "
        + agentConfigDir.resolve("skills")
        + "/<name>/SKILL.md; they are reviewed before they are shared.";
  }

  /**
   * A settings layer wiring the agent-activity lifecycle hooks, each POSTing the hook's stdin JSON
   * ({@code {hook_event_name, session_id, transcript_path, source, …}}) to the daemon's loopback hook
   * webhook. {@code SessionStart} is <b>always</b> emitted — it fires on {@code startup}/{@code
   * resume}/{@code clear}/{@code compact} and drives session-lineage, which is non-optional. When
   * {@link #activityTracking} is on, the turn-boundary events ({@code UserPromptSubmit}/{@code
   * Stop}/{@code Notification}/{@code SessionEnd}) are added too, so qits can show the live
   * "cooking / idle / waiting" state — plus {@code StopFailure}, which fires <em>instead of</em>
   * {@code Stop} when a turn ends on an API error (its stdin JSON carries {@code error}/{@code
   * error_details}/{@code last_assistant_message} rather than a clean transcript position), wired
   * beside {@code Stop} in the same hook group so a failed turn is reported too.
   */
  private JsonObject activityHookSettings() {
    if (sessionReportingUrl.contains("'")) {
      // Defense in depth: the URL is composed of a fixed loopback host, a port, and a UUID command
      // id, none of which can contain a quote — but it ends up inside a single-quoted argv.
      throw new IllegalArgumentException(
          "Session-reporting URL must not contain quotes: " + sessionReportingUrl);
    }
    String post =
        "curl -fsS -m 5 -X POST -H \"Content-Type: application/json\" --data-binary @- "
            + sessionReportingUrl;
    JsonArray group =
        new JsonArray()
            .add(
                new JsonObject()
                    .put(
                        "hooks",
                        new JsonArray()
                            .add(new JsonObject().put("type", "command").put("command", post))));
    JsonObject hooks = new JsonObject();
    hooks.put("SessionStart", group); // always — session-lineage
    if (activityTracking) {
      hooks.put("UserPromptSubmit", group);
      hooks.put("Stop", group);
      hooks.put("StopFailure", group); // fires instead of Stop when the turn ended on an API error
      hooks.put("Notification", group);
      hooks.put("SessionEnd", group);
    }
    return new JsonObject().put("hooks", hooks);
  }

  /** The hook that turns work keys in the transcript into links; see {@link #withWorkLinks}. */
  static final String WORK_LINKS_HOOK = "qits agents claude hook work-links";

  /** The status line listing the session's work items; see {@link #withWorkLinks}. */
  static final String WORK_ITEMS_STATUS_LINE = "qits agents claude statusline work-items";

  /**
   * Adds the work-item affordances to an interactive launch's settings layer: a {@code
   * MessageDisplay} hook merged into whatever {@code hooks} the layer already holds, a {@code
   * statusLine}, and — when there are project slugs and a domain to point at — one {@code
   * footerLinksRegexes} entry per slug, linking {@code <slug>-<n>} to that work item's detail page.
   * Both commands are the {@code qits} CLI the image carries, so nothing here knows which product
   * it is inside: the slugs and the domain are the host's, through {@link AgentDefaults}.
   *
   * <p>The pattern is evaluated by the harness as a JavaScript regex, so the slug is escaped for
   * JavaScript, not with Java's {@code \Q…\E}. The lookarounds keep a key from matching inside a
   * longer word, a path or a URL that already links it.
   */
  private JsonObject withWorkLinks(JsonObject settings) {
    JsonObject hooks = settings.getJsonObject("hooks");
    if (hooks == null) {
      hooks = new JsonObject();
      settings.put("hooks", hooks);
    }
    hooks.put(
        "MessageDisplay",
        new JsonArray()
            .add(
                new JsonObject()
                    .put(
                        "hooks",
                        new JsonArray()
                            .add(
                                new JsonObject()
                                    .put("type", "command")
                                    .put("command", WORK_LINKS_HOOK)
                                    .put("timeout", 5)))));
    settings.put(
        "statusLine",
        new JsonObject()
            .put("type", "command")
            .put("command", WORK_ITEMS_STATUS_LINE)
            .put("refreshInterval", 30));
    if (platformDomain != null && !workLinkProjects.isEmpty()) {
      JsonArray footer = new JsonArray();
      for (String slug : workLinkProjects) {
        footer.add(
            new JsonObject()
                .put("type", "regex")
                .put(
                    "pattern",
                    "(?<![\\w/.-])(?<key>" + escapeJsRegex(slug) + "-\\d+)(?![\\w-])")
                .put(
                    "url",
                    "https://qits." + platformDomain + "/projects/" + slug + "/work/detail/{key}")
                .put("label", "{key}"));
      }
      settings.put("footerLinksRegexes", footer);
    }
    return settings;
  }

  /**
   * Escapes the JavaScript regex syntax characters, as {@code RegExp.escape} would for a slug. A
   * {@code -} is left alone: it means nothing outside a class, and escaping it is an error under the
   * {@code u} flag.
   */
  static String escapeJsRegex(String literal) {
    return literal.replaceAll("[\\\\^$.*+?()\\[\\]{}|/]", "\\\\$0");
  }

  // --- the capability probe ---------------------------------------------------------------------

  /**
   * Claude Code's report: the version from {@code claude --version}, the effort levels parsed out of
   * {@code claude --help}, and the shipped alias set for models.
   *
   * <p><b>There is no listing command for models</b> — {@code claude} has {@code agents}, {@code
   * auth}, {@code mcp}, {@code plugin}, {@code project}, {@code doctor}, {@code install} and nothing
   * that prints a catalogue — so {@code modelsEnumerated} is false on every Claude report, including
   * a successful one. That is not a probe failure; it is what this harness offers, and it is why the
   * editor leads with the free-text escape.
   *
   * <p>The effort levels do come from the binary, because they are the one thing it will say: the
   * flag's own help text enumerates them. Parsing help output is brittle by nature, which is exactly
   * why the fixture in the suite is a verbatim copy of what the pinned CLI prints — a harness upgrade
   * that rewords that line fails a test here instead of quietly emptying a dropdown.
   */
  @Override
  public HarnessCapabilities capabilities(
      ProcessRunner processes, Path cwd, Map<String, String> environment) {
    ProcessRunner.Result help =
        processes.exec(List.of("claude", "--help"), cwd, environment, PROBE_TIMEOUT);
    if (help.timedOut() || help.exitCode() != 0) {
      return HarnessCapabilities.shipped(
          AgentType.CLAUDE,
          help.timedOut()
              ? "claude --help did not answer within " + PROBE_TIMEOUT.toSeconds() + "s"
              : "claude --help exited " + help.exitCode());
    }
    List<String> levels = parseEffortLevels(help.output());
    return new HarnessCapabilities(
        AgentType.CLAUDE,
        parseVersion(processes.exec(List.of("claude", "--version"), cwd, environment, PROBE_TIMEOUT)),
        HarnessCapabilities.CLAUDE_MODELS,
        // Never enumerated, and this is the honest word for it rather than a failure.
        false,
        true,
        levels.isEmpty() ? HarnessCapabilities.CLAUDE_EFFORT_LEVELS : levels,
        false,
        "",
        levels.isEmpty(),
        levels.isEmpty() ? "claude --help no longer enumerates --effort levels" : "");
  }

  /**
   * The {@code --effort} levels out of {@code claude --help}. The flag's description carries them in
   * parentheses — {@code --effort <level>  Effort level for the current session (low, medium, high,
   * xhigh, max)} — wrapped across lines by the help formatter, so the window after the flag is
   * whitespace-collapsed before the parenthesised list is read out of it.
   */
  static List<String> parseEffortLevels(String help) {
    if (help == null) {
      return List.of();
    }
    int flag = help.indexOf("--effort");
    if (flag < 0) {
      return List.of();
    }
    String window =
        help.substring(flag, Math.min(help.length(), flag + 400)).replaceAll("\\s+", " ");
    java.util.regex.Matcher parenthesised =
        java.util.regex.Pattern.compile("\\(([^)]*)\\)").matcher(window);
    if (!parenthesised.find()) {
      return List.of();
    }
    List<String> levels = new java.util.ArrayList<>();
    for (String candidate : parenthesised.group(1).split(",")) {
      String level = candidate.trim();
      // A level is a bare word. Anything else means the help text has moved on to describing
      // something other than a list, and an invented level is worse than a short one.
      if (level.matches("[a-z][a-z0-9-]*")) {
        levels.add(level);
      }
    }
    return List.copyOf(levels);
  }

  /** {@code claude --version} prints {@code 2.1.226 (Claude Code)}; the version is the first token. */
  static String parseVersion(ProcessRunner.Result result) {
    if (result == null || result.timedOut() || result.exitCode() != 0) {
      return "";
    }
    String output = result.output() == null ? "" : result.output().trim();
    int space = output.indexOf(' ');
    return space < 0 ? output : output.substring(0, space);
  }

  /**
   * Claude Code persists a session's transcript under {@code
   * $CLAUDE_CONFIG_DIR/projects/<escaped-cwd>/<sessionId>.jsonl}, where the escaped cwd replaces
   * every non-alphanumeric character with {@code -} (verified against CLI 2.1.204, the pinned image
   * version).
   */
  @Override
  public Path transcriptPath(String cwd, String sessionId) {
    return Path.of("projects", escapeCwd(cwd), sessionId + ".jsonl");
  }

  /**
   * Task-tool subagents persist beside the main JSONL: {@code
   * projects/<escaped-cwd>/<sessionId>/subagents/agent-<agentId>.jsonl} plus a sibling {@code
   * agent-<agentId>.meta.json} carrying {@code {agentType, description, toolUseId, spawnDepth}}.
   */
  @Override
  public Path subagentsDir(String cwd, String sessionId) {
    return Path.of("projects", escapeCwd(cwd), sessionId, "subagents");
  }

  /**
   * Where a Remote Control launch's debug log goes, relative to the config dir: {@code
   * projects/<escaped-cwd>/<sessionId>.remote.log}, the sibling of {@link #transcriptPath}. The one
   * definition both ends share — {@link #start()} renders it into {@code --debug-file}, and {@link
   * RemoteControlLog#resolve} finds it again at harness exit (qits-1779).
   */
  public static Path remoteControlLogPath(String cwd, String sessionId) {
    return Path.of("projects", escapeCwd(cwd), sessionId + ".remote.log");
  }

  /**
   * The session an interactive launch runs as, which names its {@link #remoteControlLogPath}: the
   * pinned id on a fresh launch, the resumed one when resuming in place, the new id on a fork. Null
   * when the launch lets the harness pick, and then there is nothing to name the file by.
   */
  private String remoteControlLogSessionId() {
    if (resumeSessionId != null && !forkRequested) {
      return resumeSessionId;
    }
    return sessionId;
  }

  private static String escapeCwd(String cwd) {
    return cwd.replaceAll("[^A-Za-z0-9]", "-");
  }

  /**
   * POSIX single-quoting: safe for any content, since only {@code '} is special inside {@code '…'}.
   */
  private static String shellQuote(String value) {
    return "'" + value.replace("'", "'\\''") + "'";
  }
}
