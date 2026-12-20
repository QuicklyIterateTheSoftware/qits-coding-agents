package eu.wohlben.qits.agents;

import eu.wohlben.qits.commands.InvalidCommandRequestException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Where in the product a session was started from — the key everything a session is configured with
 * hangs off. It replaces {@code AgentDesk}, the two-valued enum that was this epic's proof of
 * concept: the desk added a steering axis to exactly one surface, with the prompt inlined, because
 * there was nowhere to put a prompt. {@link #PROJECT_WORK} is what both of the enum's values folded
 * into once the estate turned over onto the one merged front desk.
 *
 * <p>The ten the platform has today:
 *
 * <ul>
 *   <li>{@link #PROJECT_WORK} — the one project desk's surface, at {@code :project/work}: the merged
 *       epics+tickets front desk. It replaced {@code project.epics} and {@code project.tickets},
 *       which retired once the estate turned over onto it.
 *   <li>{@link #PROJECT_DELIVERY} — the delivery desk, the session that runs the project's delivery
 *       loop beside the front desk.
 *   <li>{@link #EPIC_CHAT} / {@link #EPIC_AGENT} — the refining route's chat and agent tabs.
 *   <li>{@link #WORKSPACE_CHAT} / {@link #WORKSPACE_AGENT} — the workspace detail route's chat and
 *       agents tabs.
 *   <li>{@link #EPIC_AUTONOMOUS} — the composed task-prompt run, which no human presses a button
 *       for.
 *   <li>{@link #TICKET_DISPATCH} — the agent a ticket dispatch starts in a freshly cut workspace.
 *   <li>{@link #PROJECT_UI_BUILDER} — the named agent {@code ui-builder}, a second kept session in
 *       the desk's container, beside the front desk rather than on its surface.
 *   <li>{@link #PROJECT_AGENT} — the main session of a project's long-running agent, launched by
 *       qits-workspace-daemon as an interactive, {@code REPOSITORY}-scoped session in the agent's
 *       own wrapper checkout (qits-4213).
 * </ul>
 *
 * <p><b>The four workspace-daemon surfaces send byte-identical launch requests today.</b> {@link
 * #EPIC_CHAT} and {@link #WORKSPACE_CHAT} differ only in which container the request reaches; the
 * daemon cannot tell them apart and neither can anything downstream. That is what this type is for:
 * until the surface is a value that travels there is nothing to key a configuration by, and the
 * frontend's {@code " (tickets desk)"} string match stays the only way to tell two sessions apart.
 *
 * <p><b>A record over a key rather than an enum, because the vocabulary stays open.</b> Adding a
 * ninth surface is a constant here and a shipped default beside it — not a migration, not a schema
 * change — and the store in qits-projects answers an unknown surface with a neutral default rather
 * than a 404 for exactly the same reason. Open does not mean unchecked: {@link #of} refuses a key
 * outside {@link #KNOWN} with an {@link InvalidCommandRequestException}, the way an unknown {@link
 * AgentMcpScope} is refused, because a misspelled surface that silently fell through to a default
 * would be a misconfigured caller that looks like a working one.
 *
 * <p>Separate from {@link AgentMcpScope}, which callers still send but which no longer picks any
 * servers (qits-1174). The surface is <em>what the session is for</em>.
 */
public record AgentSurface(String key) {

  /**
   * The one project desk's surface — the merged epics+tickets desk at {@code :project/work}.
   * Projects daemon, {@code PROJECT} scope. It replaced {@code project.epics} and {@code
   * project.tickets}, which retired once the estate turned over onto this one.
   */
  public static final AgentSurface PROJECT_WORK = new AgentSurface("project.work");

  /**
   * The delivery desk — the session that runs the project's delivery loop (qits-1440). Projects
   * daemon, {@code REPOSITORY} scope, interactive. A surface of its own rather than a second {@link
   * #PROJECT_WORK} session, because the daemon tells its live sessions apart by surface.
   */
  public static final AgentSurface PROJECT_DELIVERY = new AgentSurface("project.delivery");

  /** The refining route's chat tab. Workspace daemon, {@code REPOSITORY} scope. */
  public static final AgentSurface EPIC_CHAT = new AgentSurface("epic.chat");

  /** The refining route's agent tab. Workspace daemon, {@code REPOSITORY} scope, interactive. */
  public static final AgentSurface EPIC_AGENT = new AgentSurface("epic.agent");

  /** The workspace detail route's chat tab. Workspace daemon, {@code REPOSITORY} scope. */
  public static final AgentSurface WORKSPACE_CHAT = new AgentSurface("workspace.chat");

  /** The workspace detail route's agents tab. Workspace daemon, interactive. */
  public static final AgentSurface WORKSPACE_AGENT = new AgentSurface("workspace.agent");

  /** The composed task-prompt run nobody presses a button for. Read-only marked servers. */
  public static final AgentSurface EPIC_AUTONOMOUS = new AgentSurface("epic.autonomous");

  /** The agent a ticket dispatch starts in a freshly cut workspace. */
  public static final AgentSurface TICKET_DISPATCH = new AgentSurface("ticket.dispatch");

  /**
   * A project's named agent {@code ui-builder} (qits-2154): a kept session in the desk's container,
   * tied to no entity, beside the front desk but never on the desk's {@link #PROJECT_WORK} surface,
   * because {@code FrontDeskKeeper} holds the desk's launch while any live {@code project.work}
   * session exists.
   */
  public static final AgentSurface PROJECT_UI_BUILDER = new AgentSurface("project.ui-builder");

  /**
   * The main session of a project's long-running agent (qits-2519): launched by
   * qits-workspace-daemon as an interactive, {@code REPOSITORY}-scoped session in the agent's own
   * wrapper checkout (qits-4213).
   */
  public static final AgentSurface PROJECT_AGENT = new AgentSurface("project.agent");

  /**
   * The vocabulary, in the order the editor lists it: the one project desk, the four a human opens
   * in a workspace container, the two composed runs, the delivery desk, the ui-builder named agent,
   * then the project agent's main session.
   *
   * <p>The same order and the same keys as {@code AgentSurfaceDefaults.SURFACES} in
   * qits-projects-service. The two lists are copies rather than a shared type — that service depends
   * on no daemon library and this library reads no service — so what crosses between them is the
   * <em>key</em>, character for character. A rename on either side is a wire break neither
   * repository's suite would notice.
   */
  public static final List<AgentSurface> KNOWN =
      List.of(
          PROJECT_WORK,
          EPIC_CHAT,
          EPIC_AGENT,
          WORKSPACE_CHAT,
          WORKSPACE_AGENT,
          EPIC_AUTONOMOUS,
          TICKET_DISPATCH,
          PROJECT_DELIVERY,
          PROJECT_UI_BUILDER,
          PROJECT_AGENT);

  public AgentSurface {
    key = key == null ? null : key.trim().toLowerCase(Locale.ROOT);
  }

  /**
   * The surface named by {@code raw}, or empty when it is blank or outside {@link #KNOWN}. The
   * lenient half of the parser, for a caller reading an optional field off a wire body: "nobody
   * named one" is empty here and becomes the refusal at {@link
   * AgentLaunchRequest#requiredSurface()}, so the 400 says which of the two went wrong.
   */
  public static Optional<AgentSurface> parse(String raw) {
    if (raw == null || raw.isBlank()) {
      return Optional.empty();
    }
    AgentSurface candidate = new AgentSurface(raw);
    return KNOWN.contains(candidate) ? Optional.of(candidate) : Optional.empty();
  }

  /**
   * The surface named by {@code raw}, refusing the launch when it is blank or unknown.
   *
   * <p>The message shape is load-bearing: it is what a daemon's API reports as a 400 rather than
   * "Internal error", the same way an unparseable {@link AgentMcpScope} is reported.
   */
  public static AgentSurface of(String raw) {
    return parse(raw)
        .orElseThrow(() -> new InvalidCommandRequestException("Unknown agent surface: " + raw));
  }

  @Override
  public String toString() {
    return key;
  }
}
