package eu.wohlben.qits.agents;

import java.util.List;

/**
 * What one session surface runs as: the row the editor holds, as a container reads it back out of
 * its mounted document.
 *
 * <p>The library-side twin of {@code AgentSurfaceConfigurationDto} in qits-projects-service. Every
 * value here was a constant, a {@code switch} arm or a text block inside {@link AgentLaunchService}
 * a release ago, and the shipped constants are still there — see {@link
 * AgentSurfaceConfigurations#shipped} — because a container created before this epic shipped has no
 * document and must render exactly what it rendered then.
 *
 * <p>{@code model}, {@code effort}, {@code systemPrompt} and {@code initialPrompt} are never null:
 * empty is a first-class value. {@link AgentSurface#PROJECT_WORK} steers with an empty system
 * prompt <em>on purpose</em>, and an empty model is the harness's own default.
 *
 * @param surface the surface key this configures. A key outside {@link AgentSurface#KNOWN} is kept
 *     as it was read rather than refused: a document written by a newer service may name a ninth
 *     surface, and a daemon that does not know it simply never looks it up
 * @param harness the coding-agent harness. Read and validated; not yet the resolution source for
 *     {@link AgentLaunchService}, which still takes the request parameter then {@link
 *     AgentDefaults}, because the checkout's own {@code .qits-config.yml} rung sits between them and
 *     is the host's to order
 * @param model the model to pass, or empty for the harness's own. Rendered on both harnesses
 *     ({@code --model} / {@code -m}); every surface can set one, where before this only prompt
 *     refinement could
 * @param effort the effort level, or empty. Claude's {@code --effort}; Kimi has no effort concept at
 *     all and reports the drop rather than passing an unknown flag — see {@link
 *     KimiCodeAgent#effort}
 * @param remoteControl whether this surface's remote-control mechanism is enabled. <b>Not validated
 *     against the launch shape</b> — when the knob is on, the flag is set. The seed has it on for
 *     the chat surfaces and off for the interactive ones, which is the opposite of the intuition and
 *     is what the code does: {@code --remote-control} is dropped under {@code --print}, so a chat
 *     enables it over the SDK control channel instead ({@code StreamJsonChatProtocol}) and an
 *     interactive launch takes {@code --remote-control "<name>"}. See {@link AgentRemoteControl}
 * @param permissionMode auto-approve or prompt
 * @param activityTracking whether to wire the turn-boundary activity hooks, per surface rather than
 *     per daemon
 * @param systemPrompt the appendix to the harness's own system prompt; empty for a surface that
 *     steers with nothing
 * @param initialPrompt the turn pushed at session start; delivered by task d517c81a
 * @param externalMcpServers the catalog entries this surface attaches, <b>fully rendered</b> — url
 *     and header value already resolved by the service that built the document. The one shape in
 *     this library that carries a credential; see {@link AgentExternalMcpServer}. Empty for every
 *     shipped default, and there never can be one: the catalog is operator-defined and starts empty,
 *     so a shipped configuration naming an entry would name a row nobody has created
 * @param mcpServers the built-in servers this surface attaches, in render order. {@code null} means
 *     <em>whatever the host attaches for the launch's scope</em> — the shipped fallback, and the
 *     only honest answer for a container with no document, since the constants this library ships
 *     cannot know which of two products' mappings it is inside
 * @param shipped true when this is the library's shipped default rather than a row that was read out
 *     of a document
 * @param disabledPlugins the Claude Code plugins this surface runs without, as {@code
 *     <plugin>@<marketplace>} ids; each is rendered {@code false} in the launch's {@code
 *     enabledPlugins}, over whatever the shared volume and an agent config checkout enable. Set by a
 *     host that knows its agent (qits-agents-daemon, from its roster declaration, qits-2967); a
 *     configuration document does not carry it, so every shipped and read configuration has none.
 *     Kimi has no plugins and ignores it
 */
public record AgentSurfaceConfiguration(
    String surface,
    AgentType harness,
    String model,
    String effort,
    boolean remoteControl,
    AgentPermissionMode permissionMode,
    boolean activityTracking,
    String systemPrompt,
    String initialPrompt,
    List<AgentMcpAttachment> mcpServers,
    List<AgentExternalMcpServer> externalMcpServers,
    boolean shipped,
    List<String> disabledPlugins) {

  public AgentSurfaceConfiguration {
    model = model == null ? "" : model;
    effort = effort == null ? "" : effort;
    systemPrompt = systemPrompt == null ? "" : systemPrompt;
    initialPrompt = initialPrompt == null ? "" : initialPrompt;
    mcpServers = mcpServers == null ? null : List.copyOf(mcpServers);
    externalMcpServers =
        externalMcpServers == null ? List.of() : List.copyOf(externalMcpServers);
    disabledPlugins = disabledPlugins == null ? List.of() : List.copyOf(disabledPlugins);
  }

  /** A configuration that disables no plugin — the shape every caller had before the field existed. */
  public AgentSurfaceConfiguration(
      String surface,
      AgentType harness,
      String model,
      String effort,
      boolean remoteControl,
      AgentPermissionMode permissionMode,
      boolean activityTracking,
      String systemPrompt,
      String initialPrompt,
      List<AgentMcpAttachment> mcpServers,
      List<AgentExternalMcpServer> externalMcpServers,
      boolean shipped) {
    this(
        surface,
        harness,
        model,
        effort,
        remoteControl,
        permissionMode,
        activityTracking,
        systemPrompt,
        initialPrompt,
        mcpServers,
        externalMcpServers,
        shipped,
        List.of());
  }

  /**
   * The catalog entries this surface attaches, by key — what a launch record says, because a record
   * must have no shape a credential could travel in.
   */
  public List<String> externalMcpServerKeys() {
    return externalMcpServers.stream().map(AgentExternalMcpServer::key).toList();
  }

  /** The system-prompt appendix, or null when this surface steers with nothing. */
  public String systemPromptAppendix() {
    return systemPrompt.isEmpty() ? null : systemPrompt;
  }

  /** Whether the servers to attach are this configuration's rather than the host's whole mapping. */
  public boolean attachesConfiguredServers() {
    return mcpServers != null;
  }
}
