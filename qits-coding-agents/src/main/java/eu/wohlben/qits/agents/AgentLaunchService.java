package eu.wohlben.qits.agents;

import eu.wohlben.qits.agents.acp.AcpChatProtocol;
import eu.wohlben.qits.agents.acp.AcpSessionConfig;
import eu.wohlben.qits.commands.AgentLaunchMetadata;
import eu.wohlben.qits.commands.AgentSessionRef;
import eu.wohlben.qits.commands.AgentSessionSource;
import eu.wohlben.qits.commands.ChatProtocolFactory;
import eu.wohlben.qits.commands.CheckoutContext;
import eu.wohlben.qits.commands.Command;
import eu.wohlben.qits.commands.CommandExitListener;
import eu.wohlben.qits.commands.InvalidCommandRequestException;
import eu.wohlben.qits.commands.StreamJsonChatProtocol;
import eu.wohlben.qits.id.Ids;
import io.vertx.core.json.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Pattern;

/**
 * Launches a coding agent into this container as a first-class command: rendered by a {@link
 * CodingAgent}, spawned through {@link AgentCommands}, and returned as a {@link Command} — so an
 * agent session shows up in the Commands list and is attachable and terminable like any other.
 *
 * <p>The MCP servers come from the host's {@link AgentMcpServers}: the central {@code qits} server
 * and the host's in-container servers. This class renders whatever it is handed, plus the surface's
 * external catalog servers.
 *
 * <p><strong>What the move into the container removed.</strong> The host version had twelve injected
 * collaborators spanning five sibling domains. Inside the container:
 *
 * <ul>
 *   <li>the owner ids leave every signature — the branch and commit are ambient on {@link
 *       CheckoutContext} and the rest is the host's own business;
 *   <li>{@code WorkspaceService.ensureContainer} is gone at all three call sites: the daemon is the
 *       container, and a running daemon is proof of it;
 *   <li>{@code RepositoryRepository} is gone — the project id is an environment value;
 *   <li>{@code QitsHostResolver} is gone — the daemon dialled qits, so it knows the address;
 *   <li>{@code WorkspacePromptDraftService} is gone — there is no draft store here, so the request
 *       carries the prompt and {@code deliverTaskPrompt} is taken at its word;
 *   <li>{@code ServiceEventSpool} is gone, along with the workspace services it spooled events for
 *       (qits-947): chats no longer open seeded with service events;
 *   <li>{@code SettingsService} becomes {@link AgentDefaults};
 *   <li>the three {@code QuarkusTransaction.requiringNew()} wrappers are gone with the database.
 * </ul>
 *
 * <p>The hook port and the claude mount arrive as constructor arguments rather than configuration
 * reads. This module is framework-free so it could not read them anyway, but the reason it matters is
 * that {@code ControlSocket} passes the very same values to {@code HookWebhook} and to the transcript
 * service: two readers of one setting is how a launch ends up rendering hooks at a port nothing is
 * listening on, which fails invisibly — the agent runs, and simply never reports lineage or activity.
 */
public final class AgentLaunchService {

  /** Session ids are generated UUIDs; only hex and dashes ever appear. */
  private static final Pattern UUID_PATTERN = Pattern.compile("[0-9a-fA-F-]{36}");

  /**
   * The one-sentence bootstrap turn pushed in place of the composed prompt: it carries the user's
   * authority ("do this"), while the work item, read through the {@code qits} server, carries the
   * content. Trivially deliverable in every launch shape — argv for interactive and autonomous, a
   * stream-json turn for chat.
   *
   * <p>The shipped default, and the one place the two copies of this class disagreed on a
   * <em>literal</em>: the projects copy said "for this project", the workspace copy "for this
   * workspace". Neither is wrong for its host and nothing asserts the text, so rather than pick a
   * winner the sentence became a constructor argument with this as the fallback, and each daemon
   * passes its own noun. It is also where this ends up anyway: the configuration epic makes the
   * initial prompt a per-surface stored value, and a host-supplied string is the same seam one step
   * earlier.
   */
  public static final String TASK_PROMPT_BOOTSTRAP =
      "Read the work item this workspace is for with the qits MCP server's work_details tool, then"
          + " implement what it describes.";

  /**
   * The steering the {@code project.tickets} launch used to carry, appended to the harness's own
   * system prompt, before that surface retired (qits-404): it named the desk, the tools it worked
   * through, and the two things a triage session got wrong without being told — that a ticket's
   * description has to say how to <em>see</em> the problem, and that resolving is reversible, so
   * nothing about a ticket needs guarding as if it were final.
   *
   * <p>The last line was the boundary between the two desks: a tickets session that met something
   * plan-shaped had to hand it back rather than file an epic from there.
   *
   * <p>{@link AgentSurface#PROJECT_WORK}, the merged front desk that replaced {@code project.epics}
   * and {@code project.tickets}, ships an empty prompt like every other surface but the two composed
   * runs — retiring the two old keys did not move this text onto it. The constant stays only because
   * a unit test still compares against it byte for byte.
   *
   * <p>A Java text block rather than a classpath resource, because this module is framework-free and
   * has no resources directory — deliberately, see {@link ClaudeCodeAgent}'s class javadoc: a prompt
   * is embedded as a shell-quoted argument, so it can be a literal without a side file, and a
   * literal is what a unit test can assert byte for byte.
   */
  static final String TICKETS_DESK_PROMPT =
      """
      You are this project's tickets front desk: intake and triage for the small-scoped work \
      that sits beside the epic plans — bugs and improvements.

      Work through the repository MCP server's ticket tools. Survey with list_tickets and \
      get_ticket before anything else; a ticket carries its own comment thread, so get_ticket \
      is the whole conversation and not just the fields. File with create_ticket, typed BUG or \
      IMPROVEMENT, and say in the description how to see the problem, not only that it exists. \
      Assign with update_ticket. Discuss on the thread with add_ticket_comment, and correct \
      your own notes with update_ticket_comment rather than posting a second one after the \
      first. Resolve with transition_ticket once the work is confirmed done, and reopen the \
      same way when it turns out not to be: resolving is reversible, and nothing about a ticket \
      freezes.

      When something is too big for a ticket — when it needs a plan rather than a fix — say so \
      and point at the epics desk. Do not file an epic from here.\
      """;

  /**
   * The steering the two composed runs carry — {@link AgentSurface#EPIC_AUTONOMOUS} and {@link
   * AgentSurface#TICKET_DISPATCH}. It says the one thing an unattended session cannot be told later:
   * that the main loop orchestrates rather than types. Read the task prompt and the repository, plan
   * the work as self-contained programming tasks, hand each to a subagent chosen by scope and
   * difficulty — Sonnet for the mechanical and narrow, Opus for the wide, ambiguous or
   * architecturally load-bearing — and then verify it yourself, because a subagent's report is a
   * claim and not a result.
   *
   * <p>These two are the surfaces that need it, and the reason is that nobody is in the conversation.
   * A desk or a chat is corrected turn by turn: an operator watching a session grind through a
   * refactor in the main loop says "delegate that" and it does. A composed run is started and read
   * back at the end, so a main-loop run is only discovered once it has already happened, and the
   * shipped prompt is the only place the instruction can arrive in time.
   *
   * <p><b>One constant for both, deliberately.</b> The instruction does not depend on what the run is
   * scoped to — an epic's task prompt across a project, or a ticket's inside one cut workspace — and
   * nothing in it names either. Two near-identical text blocks would be two places to fix a wording,
   * and the fix would land in one of them; the surfaces differ in their tools, their scope and their
   * first turn, not in how the work is divided. An identical copy is seeded by qits-projects, and a
   * test compares the two literally, which is one more reason there is a single text here to compare
   * against.
   *
   * <p>Data, not behaviour: it is the shipped default a container born without a document falls back
   * to. An operator who clears the box gets an unsteered composed run, the same way {@link
   * AgentSurface#PROJECT_WORK} has always run with nothing.
   */
  static final String COMPOSED_RUN_PROMPT =
      """
      You are orchestrating this run rather than typing it. The task prompt says what to \
      build; the order it is built in, the checking that it works and the report at the end \
      are yours, and the bulk of the code is not.

      Read the task prompt and the repository first, then plan the work as a sequence of \
      self-contained programming tasks and hand each one to a subagent, stated completely — \
      the files, the change, what done looks like. Planning, sequencing and the final report \
      stay in this session. Choose each subagent's model by scope and expected difficulty: \
      Sonnet for mechanical, narrow, well-specified edits, and Opus for anything wide, \
      ambiguous or architecturally load-bearing.

      Delegating the work does not delegate the verification. A subagent's report is a claim \
      and not a result: build the project yourself, run the tests yourself, and read what \
      changed before you say the work is done.\
      """;

  /** Kimi session ids are opaque {@code session_}-prefixed path-safe slugs. */
  private static final String KIMI_SESSION_PATTERN = "session_[A-Za-z0-9_-]{1,128}";

  /**
   * The key the central platform-access MCP server attaches under — see {@link
   * AgentConfigurationDocument#RESERVED_SERVER_KEYS}.
   */
  static final String QITS_MCP_KEY = "qits";

  /**
   * What {@link #QITS_MCP_KEY} is pre-approved for on Claude: every tool it exposes. The credential
   * on the call already decides what the tool may do (owner, qits-630), so the pre-approval names the
   * whole server rather than an enumerated subset.
   */
  static final List<String> QITS_PRE_APPROVED_TOOLS = List.of("mcp__qits__*");

  /**
   * The context size {@link AgentSurface#PROJECT_WORK} auto-compacts at ({@code --autocompact}).
   * The front desk is one long-lived session, resumed across container recreations rather than
   * started afresh, so it is let grow well past the harness's own threshold before it compacts.
   * Every other surface launches without the flag.
   */
  static final String PROJECT_WORK_AUTOCOMPACT = "400k";

  private final AgentCommands commands;
  private final AgentAuthStatus authStatus;
  private final AgentTranscriptService transcripts;
  private final AgentTranscriptTailService transcriptTail;
  private final AgentDefaults defaults;
  private final AgentMcpServers mcpServers;
  private final CheckoutContext checkout;
  private final String claudeMount;
  private final int hooksPort;
  private final String taskPromptBootstrap;

  /**
   * The session key of the container's own entity — the one an unkeyed launch is about, and the one
   * the single-entity {@link #setEntity(EntityFacts)} moves. A key a host cannot pass: a null or
   * blank {@link AgentLaunchRequest#sessionKey()} normalises to it.
   */
  private static final String CONTAINER_KEY = "";

  /**
   * One session key's entity: its qualified id (null when it has none, as a project desk's session
   * does) and its facts. The container key's id is never read from here but from {@link
   * AgentDefaults#entityId()}, which is what it has always been.
   */
  private record SessionEntity(String id, EntityFacts facts) {}

  /**
   * What this container knows about the entities its sessions work on — title, status, blocked —
   * by session key, which every session name rendered from now on is built from ({@link
   * AgentRemoteControl#sessionName(String, EntityFacts, String, String)}). A workspace container
   * has one, under {@link #CONTAINER_KEY}, seeded from {@link AgentDefaults} and moved by {@link
   * #setEntity(EntityFacts)}; a host that multiplexes sessions in one container adds a key per
   * entity, by launch ({@link AgentLaunchRequest#sessionKey()}) or by {@link #setEntity(String,
   * String, EntityFacts)}. One value per key, replaced whole, so a name is never rendered from half
   * of an update.
   */
  private final ConcurrentMap<String, SessionEntity> entities = new ConcurrentHashMap<>();

  /** What a renameable chat was named for: its session key and its surface. */
  private record ChatName(String entityKey, String surfaceKey) {}

  /**
   * The live Claude stream-json chats this service launched with Remote Control on, by command id,
   * holding the session key and surface each was named for — the chats {@link #setEntity} can
   * rename in place, each only by its own key's. Pruned lazily: an entry whose rename answers false
   * has ended, and is dropped then.
   */
  private final ConcurrentMap<String, ChatName> renameableChats = new ConcurrentHashMap<>();

  /**
   * Chats whose named transport has been created but whose launch has not returned yet, by command
   * id, holding the name the transport was given. Two steps rather than one because the transport is
   * created inside the spawn, before the commands layer has registered the chat: a {@link
   * #setEntity} that found it in {@link #renameableChats} then would get false from the rename and
   * forget a session that is just starting. {@link #trackRenameable} promotes the entry once the chat
   * is registered.
   */
  private final ConcurrentMap<String, String> namedAtSpawn = new ConcurrentHashMap<>();

  /**
   * The live interactive Claude sessions this service launched with {@code --remote-control}, by
   * command id — the sessions {@link #setEntity} renames by typing {@code /rename} into their PTY,
   * once {@link #onActivity} says it is safe to. Entered before the spawn, so a hook that fires
   * before the launch returns already has somewhere to land; dropped when the session ends (its exit
   * listener, an {@code ENDED} activity, or a keystroke write that finds no terminal).
   */
  private final ConcurrentMap<String, InteractiveName> renameableInteractive =
      new ConcurrentHashMap<>();

  /**
   * One interactive session's naming state, guarded by its own monitor: the session key and surface
   * it was named for, the name it carries now, the name it should carry once it is safe to type
   * (null when it already does), and the activity state its hooks last reported (null before the
   * first).
   */
  private static final class InteractiveName {
    private final String entityKey;
    private final String surfaceKey;
    private String carried;
    private String pending;
    private String state;

    private InteractiveName(String entityKey, String surfaceKey, String carried) {
      this.entityKey = entityKey;
      this.surfaceKey = surfaceKey;
      this.carried = carried;
    }
  }

  /**
   * @param claudeMount where the shared credential volume mounts. Agent launches point {@code HOME}
   *     here so the in-container {@code claude} reads the operator's one-time OAuth login off the
   *     volume instead of a per-session secret — the one credential that crosses into the sandbox.
   *     Blank leaves {@code HOME} at the image default.
   * @param hooksPort the loopback port this daemon's own hook webhook binds. Must be the value
   *     {@code HookWebhook} was given, not a second read of the same key.
   */
  public AgentLaunchService(
      AgentCommands commands,
      AgentAuthStatus authStatus,
      AgentTranscriptService transcripts,
      AgentTranscriptTailService transcriptTail,
      AgentDefaults defaults,
      AgentMcpServers mcpServers,
      CheckoutContext checkout,
      String claudeMount,
      int hooksPort) {
    this(
        commands,
        authStatus,
        transcripts,
        transcriptTail,
        defaults,
        mcpServers,
        checkout,
        claudeMount,
        hooksPort,
        TASK_PROMPT_BOOTSTRAP);
  }

  /**
   * @param taskPromptBootstrap the sentence a {@code deliverTaskPrompt} launch is seeded with, or
   *     null for {@link #TASK_PROMPT_BOOTSTRAP}. A host with its own noun for the unit of work
   *     passes it here rather than the library guessing which product it is inside.
   */
  public AgentLaunchService(
      AgentCommands commands,
      AgentAuthStatus authStatus,
      AgentTranscriptService transcripts,
      AgentTranscriptTailService transcriptTail,
      AgentDefaults defaults,
      AgentMcpServers mcpServers,
      CheckoutContext checkout,
      String claudeMount,
      int hooksPort,
      String taskPromptBootstrap) {
    this.commands = commands;
    this.authStatus = authStatus;
    this.transcripts = transcripts;
    this.transcriptTail = transcriptTail;
    this.defaults = defaults;
    this.mcpServers = mcpServers;
    this.checkout = checkout;
    this.claudeMount = claudeMount;
    this.hooksPort = hooksPort;
    this.taskPromptBootstrap =
        taskPromptBootstrap == null ? TASK_PROMPT_BOOTSTRAP : taskPromptBootstrap;
    // Null-tolerant like the rest of this constructor: a test that exercises one rendering seam
    // passes no defaults at all, and an absent seed is nothing known.
    this.entities.put(CONTAINER_KEY, new SessionEntity(null, EntityFacts.of(defaults)));
  }

  /**
   * Records what the container's own entity is now — title, status, blocked — and renames the
   * unkeyed sessions that can be renamed in place to match (a keyed launch's are renamed by {@link
   * #setEntity(String, String, EntityFacts)} for its key, never here); answers how many sessions
   * will carry the new name: the live chats renamed now, plus the live interactive sessions that
   * were renamed now, are queued to be renamed at their next idle moment, or already carried it.
   *
   * <p>The facts are stored first, so every launch from here on renders the new name whatever happens
   * below. Then every live Claude chat this service started with Remote Control on is renamed over
   * its own stdin ({@code /rename}, answered locally by the harness, no model call — see {@code
   * StreamJsonChatProtocol.rename}); a chat whose rename answers false has ended and is forgotten. A
   * Kimi chat has no Remote Control and so no list entry to rename.
   *
   * <p><b>Interactive sessions are renamed too, but only when nobody can be hurt by it.</b> qits-614
   * left them alone: an interactive session has no channel but keystrokes into its PTY, and
   * keystrokes land wherever the cursor is — in the middle of a prompt the person is half-way through
   * typing, inside a permission dialog, or into a turn the harness is busy with — which is worse than
   * a stale name. The owner has since verified that {@code /rename <name>} typed into an idle
   * interactive {@code --remote-control} session renames it live, so the remaining problem is the
   * moment, and this answers it by never choosing one. The new name is <em>queued</em> on the
   * session, and typed — {@code /rename <name>} and Enter, through {@link
   * AgentCommands#sendKeystrokesUnlessDraft} — only while both hold:
   *
   * <ul>
   *   <li><b>the TUI is idle</b>: the last activity {@link #onActivity} heard for it is {@code IDLE}
   *       — SessionStart or Stop came last. {@code BUSY} (a turn is running, and typed text would
   *       queue behind it or into it), {@code WAITING} (a permission prompt is open, and the first
   *       keystroke would answer it) and no state at all (nothing is known about the screen) all
   *       defer;
   *   <li><b>the input line is empty</b>: the person's browser terminal left no unsent draft ({@code
   *       CommandRegistry.personInput}), so the command is not glued onto their half-typed prompt
   *       and submitted with it. A draft defers; submitting it does not deliver anything by itself,
   *       because a submit is a turn and the next safe moment is that turn's Stop.
   * </ul>
   *
   * <p>A deferred name is retried on every {@code IDLE} the hooks report, and only the latest is
   * kept: two changes while a turn runs type one rename, not two. A name that would not change what
   * the session carries clears the queue rather than typing a no-op. With activity tracking off for
   * a surface there are no hooks, so there is never an {@code IDLE} and an interactive session there
   * is <b>never renamed live</b>: it takes the new name at its next launch. That is the deliberate
   * cost of refusing to guess the state of a screen.
   *
   * <p>Not synchronised against itself: two calls racing each other each rename with the facts they
   * stored, and the last write to a session wins, which is also the facts left standing unless the
   * two interleave exactly between store and rename. A host calls this from one event consumer,
   * where that cannot happen.
   */
  public int setEntity(EntityFacts facts) {
    return setEntity(CONTAINER_KEY, null, facts);
  }

  /**
   * {@link #setEntity(EntityFacts)} for one session key: records that {@code key}'s entity is now
   * {@code qualifiedId} with {@code facts}, and renames only the live sessions launched for that
   * key — the chats at once, the interactive sessions by the same queue — leaving every other key's
   * sessions, the container's own included, alone. Answers the count {@link
   * #setEntity(EntityFacts)} answers, for this key's sessions.
   *
   * <p>A null {@code qualifiedId} keeps the id already held for the key; null {@code facts} is
   * nothing known. A null or blank {@code key} is the container's own entity, exactly {@link
   * #setEntity(EntityFacts)}: its id is {@link AgentDefaults#entityId()}, and {@code qualifiedId}
   * is ignored. Shares that method's single-consumer assumption.
   */
  public int setEntity(String key, String qualifiedId, EntityFacts facts) {
    String entityKey = keyOf(key);
    EntityFacts stored = facts == null ? EntityFacts.NONE : facts;
    entities.compute(
        entityKey,
        (k, old) -> new SessionEntity(qualifiedId != null ? qualifiedId : idOf(old), stored));
    int renamed = 0;
    for (Map.Entry<String, ChatName> chat : renameableChats.entrySet()) {
      ChatName named = chat.getValue();
      if (!named.entityKey().equals(entityKey)) {
        continue;
      }
      if (commands.chatRename(chat.getKey(), sessionName(entityKey, named.surfaceKey()))) {
        renamed++;
      } else {
        renameableChats.remove(chat.getKey(), named);
      }
    }
    for (Map.Entry<String, InteractiveName> session : renameableInteractive.entrySet()) {
      if (session.getValue().entityKey.equals(entityKey)
          && retarget(session.getKey(), session.getValue())) {
        renamed++;
      }
    }
    return renamed;
  }

  /**
   * Forgets a session key: its entity, and the live sessions launched for it, which no {@link
   * #setEntity} will rename again. For a host whose session for the key has stopped for good; a
   * later launch for the key starts it afresh. The container's own entity cannot be forgotten — a
   * null or blank key is a no-op. Answers whether anything was known for the key.
   */
  public boolean forgetEntity(String key) {
    String entityKey = keyOf(key);
    if (CONTAINER_KEY.equals(entityKey)) {
      return false;
    }
    boolean known = entities.remove(entityKey) != null;
    known |= renameableChats.values().removeIf(named -> named.entityKey().equals(entityKey));
    known |= renameableInteractive.values().removeIf(named -> named.entityKey.equals(entityKey));
    return known;
  }

  /**
   * {@link #setEntity} with only the blocked flag changed — the title and status stay what they
   * were. Kept for a daemon's {@code agents/blocked} door, which a host older than the {@code
   * agents/entity} relay still calls; answers what {@link #setEntity} answers. Reads then writes the
   * facts, so it shares {@link #setEntity}'s single-consumer assumption.
   */
  public int setBlocked(boolean blocked) {
    return setEntity(entity().withBlocked(blocked));
  }

  /**
   * {@link #setBlocked(boolean)} with the block's source — {@code EXPLICIT}, {@link
   * EntityFacts#AGENT_WAITING} or {@code BOTH}, null for explicit — which picks the glyph the name
   * wears (see {@link AgentRemoteControl#AGENT_WAITING_GLYPH}).
   */
  public int setBlocked(boolean blocked, String blockSource) {
    return setEntity(entity().withBlocked(blocked, blockSource));
  }

  /** Whether launches currently render the blocked marker. */
  public boolean blocked() {
    return entity().blocked();
  }

  /** The entity facts unkeyed launches currently render their names from. */
  public EntityFacts entity() {
    return entity(CONTAINER_KEY);
  }

  /**
   * The entity facts {@code key}'s launches currently render their names from; {@link
   * EntityFacts#NONE} for a key nothing is known for, and the container's own for a null or blank
   * key.
   */
  public EntityFacts entity(String key) {
    SessionEntity known = entities.get(keyOf(key));
    return known == null ? EntityFacts.NONE : known.facts();
  }

  /** The session key {@code key} stands for: a null or blank one is the container's own. */
  private static String keyOf(String key) {
    return key == null || key.isBlank() ? CONTAINER_KEY : key;
  }

  private static String idOf(SessionEntity entity) {
    return entity == null ? null : entity.id();
  }

  /**
   * Records what a keyed launch says about its key's entity — the id and the facts, each kept as
   * held when the request leaves it null — and answers the key the launch is named under. An
   * unkeyed launch records nothing and is the container's own.
   */
  private String rememberEntity(AgentLaunchRequest request) {
    String entityKey = keyOf(request.sessionKey());
    if (CONTAINER_KEY.equals(entityKey)
        || (request.entityId() == null && request.entityFacts() == null)) {
      return entityKey;
    }
    entities.compute(
        entityKey,
        (k, old) ->
            new SessionEntity(
                request.entityId() != null ? request.entityId() : idOf(old),
                request.entityFacts() != null
                    ? request.entityFacts()
                    : old == null ? EntityFacts.NONE : old.facts()));
    return entityKey;
  }

  /**
   * What a host's hook webhook heard about an agent command's turn state — the listener that makes
   * interactive renames possible (see {@link #setEntity}). The host calls it for every state it
   * <em>stores</em>, with the vocabulary its hook mapping produces: {@code IDLE} (SessionStart,
   * Stop, StopFailure — a turn that ended on an API error is idle again like any other finished
   * turn), {@code BUSY} (UserPromptSubmit), {@code WAITING} (Notification — a permission prompt) and
   * {@code ENDED} (SessionEnd). Stored, not received: a Stop the webhook drops because a permission
   * prompt is pending must not arrive here as {@code IDLE}, or a rename would be typed into the
   * dialog.
   *
   * <p>{@code IDLE} retries a queued rename; {@code ENDED} forgets the session. Case-insensitive; any
   * other word is stored and, not being {@code IDLE}, defers. A command this service is not tracking
   * — a chat, an interactive session with Remote Control off, a Kimi session, anything already ended
   * — is ignored, so a host may forward every hook without filtering.
   */
  public void onActivity(String commandId, String state) {
    if (commandId == null || state == null) {
      return;
    }
    InteractiveName session = renameableInteractive.get(commandId);
    if (session == null) {
      return;
    }
    String word = state.trim().toUpperCase(java.util.Locale.ROOT);
    if (ENDED.equals(word)) {
      renameableInteractive.remove(commandId, session);
      return;
    }
    synchronized (session) {
      session.state = word;
    }
    deliver(commandId, session);
  }

  /** The activity state that makes a queued interactive rename safe to type. */
  private static final String IDLE = "IDLE";

  /** The activity state that ends an interactive session's tracking. */
  private static final String ENDED = "ENDED";

  /**
   * Queues the name the current facts render for an interactive session, or clears the queue when it
   * already carries it, then tries to deliver; false when the session turned out to have ended.
   */
  private boolean retarget(String commandId, InteractiveName session) {
    String name = sessionName(session.entityKey, session.surfaceKey);
    synchronized (session) {
      session.pending = name.equals(session.carried) ? null : name;
    }
    return deliver(commandId, session);
  }

  /**
   * Types a queued name into an interactive session if it is idle and the person has no draft —
   * see {@link #setEntity} for why both. False only when the terminal is gone, which forgets the
   * session; a deferral is still a live session.
   */
  private boolean deliver(String commandId, InteractiveName session) {
    synchronized (session) {
      if (session.pending == null || !IDLE.equals(session.state)) {
        return true;
      }
      switch (commands.sendKeystrokesUnlessDraft(commandId, "/rename " + session.pending)) {
        case WRITTEN -> {
          session.carried = session.pending;
          session.pending = null;
          return true;
        }
        case HELD_FOR_DRAFT -> {
          return true;
        }
        default -> {
          renameableInteractive.remove(commandId, session);
          return false;
        }
      }
    }
  }

  /** The bootstrap sentence this host seeds a {@code deliverTaskPrompt} launch with. */
  public String taskPromptBootstrap() {
    return taskPromptBootstrap;
  }

  /** Dispatches to {@link #launchChat} or {@link #launchInteractive} on the request's mode. */
  public Command launch(AgentLaunchRequest request) {
    if (request == null || request.scope() == null) {
      throw new InvalidCommandRequestException("scope is required");
    }
    if (request.fork() && (request.resumeSessionId() == null || request.resumeSessionId().isBlank())) {
      throw new InvalidCommandRequestException("fork requires resumeSessionId");
    }
    return request.modeOrDefault() == AgentLaunchMode.INTERACTIVE
        ? launchInteractive(request)
        : launchChat(request);
  }

  /**
   * Launches the coding agent as a <strong>chat</strong> command, with the MCP server(s) for the
   * request's scope attached. Claude drives it over stream-json; Kimi has no stdin chat mode, so its
   * chat rides an in-JVM ACP client with the scoped servers carried on {@code session/new}. Either
   * way the session is rendered as one conversation and tracked in the command registry
   * (re-attachable, logged). Tools run auto-approved.
   */
  public Command launchChat(AgentLaunchRequest request) {
    // A bad request is refused before anything is resolved or probed: the surface is required, and
    // a caller that forgot it gets a 400 rather than somebody's guess at what it meant.
    AgentSurface surface = request.requiredSurface();

    // Resolve the harness once and thread it through every helper, so auth, render, transport and
    // the recorded command all agree. A resume keeps the resumed session's original harness (you
    // cannot resume a Claude session under Kimi); otherwise explicit choice → default → CLAUDE.
    AgentType type = resolveHarness(request.resumeSessionId(), request.agentType());

    // The agent cannot authenticate until an operator has signed in on the shared credential
    // volume. When nobody has, this REFUSES and says so — it does not quietly become a login
    // terminal, which is what it used to do: you asked for a chat about an epic, got a bare REPL,
    // and nothing in the answer said so. The caller knows what it was trying to open and offers
    // launchLogin as a deliberate next step.
    requireSignedIn(type);

    PinnedSession pinned = pinSession(request.resumeSessionId(), request.fork(), type);
    String entityKey = rememberEntity(request);
    Rendered rendered =
        renderedChat(
            request.scope(),
            surface,
            pinned,
            type,
            request.agentConfigDir(),
            request.environment(),
            entityKey);
    LaunchSpec spec = rendered.spec();
    // Claude drives chat over stream-json; Kimi has no stdin chat, so its chat rides an in-JVM ACP
    // client with the scoped MCP servers carried on session/new.
    ChatProtocolFactory protocolFactory =
        type == AgentType.KIMI
            ? process ->
                new AcpChatProtocol(
                    process,
                    buildAcpSessionConfig(
                        request.scope(), surface, pinned, false, request.environment()))
            : claudeChatProtocol(pinned, surface, configurationFor(surface), entityKey);

    Command command =
        commands.launchChat(
            nameFor(request.scope(), surface, type),
            spec.script(),
            spec.environment(),
            pinned.commandId(),
            pinned.ref(),
            liveTranscriptSweep(),
            protocolFactory,
            new AgentLaunchMetadata(
                type.name(),
                surface.key(),
                rendered.record().toJson(),
                rendered.redactions()));
    trackRenameable(command.id(), surface, entityKey);
    // The live transcript import: the durable head a mid-run re-attach replays from.
    transcriptTail.startTail(command.id(), type);
    // Both turns go over stdin, in order: a stream-json chat only speaks over stdin, so neither can
    // be a CLI argument, and the pipe buffers them until the harness starts reading.
    for (String turn : openingTurns(configurationFor(surface), request)) {
      commands.chatSend(command.id(), turn);
    }
    return command;
  }

  /**
   * Spawns an autonomous agent run as a <strong>chat</strong> command that <strong>fetches</strong>
   * its task over MCP: the seed turn is the surface's initial prompt, or the {@link
   * #TASK_PROMPT_BOOTSTRAP}, and the run reads its work item through the {@code qits} server. Riding the chat pipeline — instead of a one-shot {@code claude -p}, which
   * printed nothing until it exited — renders the run as a live conversation on its command page, and
   * a human can follow up in the same session once the autonomous turn finishes.
   */
  public Command launchAutonomous(String name) {
    return launchAutonomous(name, null);
  }

  /**
   * {@link #launchAutonomous(String)} with the run's own agent config checkout, or null for none —
   * see {@link AgentLaunchRequest#agentConfigDir()}.
   */
  public Command launchAutonomous(String name, Path agentConfigDir) {
    // Composed flows carry no per-launch choice, so they resolve the default harness.
    AgentType type = defaults.defaultAgentType();
    // Nobody is watching a composed run, so a login terminal here would be the green-while-dead
    // shape outright: the dispatch reports it started an agent, the container sits at a sign-in
    // screen, and the work never happens. It fails loudly instead.
    requireSignedIn(type);

    PinnedSession pinned = pinSession(null, false, type);
    // Its own surface rather than the epics desk's. This is a different session from a human's
    // epics chat — a bootstrap seed, nobody watching — and it has always
    // deserved its own key; borrowing the desk's was what there was before there were surfaces.
    Rendered rendered =
        renderedAutonomousChat(
            AgentMcpScope.REPOSITORY, AgentSurface.EPIC_AUTONOMOUS, pinned, type, agentConfigDir);
    LaunchSpec spec = rendered.spec();
    ChatProtocolFactory protocolFactory =
        type == AgentType.KIMI
            ? process ->
                new AcpChatProtocol(
                    process,
                    buildAcpSessionConfig(
                        AgentMcpScope.REPOSITORY, AgentSurface.EPIC_AUTONOMOUS, pinned, true))
            : claudeChatProtocol(
                pinned,
                AgentSurface.EPIC_AUTONOMOUS,
                configurationFor(AgentSurface.EPIC_AUTONOMOUS),
                CONTAINER_KEY);
    Command command =
        commands.launchChat(
            name,
            spec.script(),
            spec.environment(),
            pinned.commandId(),
            pinned.ref(),
            liveTranscriptSweep(),
            protocolFactory,
            new AgentLaunchMetadata(
                type.name(),
                AgentSurface.EPIC_AUTONOMOUS.key(),
                rendered.record().toJson(),
                rendered.redactions()));
    trackRenameable(command.id(), AgentSurface.EPIC_AUTONOMOUS, CONTAINER_KEY);
    transcriptTail.startTail(command.id(), type);
    // The bootstrap rides stdin as the first user turn (a chat only speaks over stdin); the agent
    // then reads its work item over MCP. It is this surface's
    // configured initial prompt when the document carries one, and the host's own sentence when it
    // does not — see initialPrompt.
    commands.chatSend(
        command.id(), taskPromptTurn(configurationFor(AgentSurface.EPIC_AUTONOMOUS)));
    return command;
  }

  /**
   * Launches the full interactive agent TUI (the plain {@code claude} or {@code kimi} REPL in
   * xterm.js, kind {@code TERMINAL}) as a first-class agent session: same MCP scope servers,
   * credential overlay and skip-permissions as chat, plus a session id and the session-report hook —
   * so the run is resumable, forkable (Claude only), and its transcript is imported live and on exit
   * like any chat. The PTY byte stream stays terminal-only; the structured conversation comes from
   * the transcript.
   */
  public Command launchInteractive(AgentLaunchRequest request) {
    // As in launchChat: the surface is required, and a request without one is refused before any
    // harness is resolved or any credential volume is read.
    AgentSurface surface = request.requiredSurface();
    AgentType type = resolveHarness(request.resumeSessionId(), request.agentType());
    if (type == AgentType.KIMI && request.fork()) {
      throw new InvalidCommandRequestException("fork is not supported by Kimi Code");
    }
    requireSignedIn(type);

    PinnedSession pinned = pinSession(request.resumeSessionId(), request.fork(), type);
    // The first turn is the argv seed — the REPL opens on it — and anything after it is typed in
    // once the session is up. See openingTurns for why a second turn is the rare shape.
    List<String> turns = openingTurns(configurationFor(surface), request);
    String entityKey = rememberEntity(request);
    Rendered rendered =
        renderedInteractive(
            request.scope(),
            surface,
            turns.isEmpty() ? null : turns.get(0),
            pinned,
            type,
            request.agentConfigDir(),
            request.environment(),
            entityKey);
    LaunchSpec spec = rendered.spec();
    // Renameable when it asked for a bridge under a name: Claude with the knob on. Entered before
    // the spawn so an early hook has somewhere to land, and so a setEntity racing the spawn queues
    // its name here rather than missing the session — retargeted once more below for one that came
    // between the render and this line.
    String rendersAs = rendered.record().remoteControlName();
    InteractiveName tracked = null;
    if (!rendersAs.isBlank()) {
      tracked = new InteractiveName(entityKey, surface.key(), rendersAs);
      renameableInteractive.put(pinned.commandId(), tracked);
    }
    CommandExitListener sweep = liveTranscriptSweep();
    Command command;
    try {
      command =
          commands.launchAgent(
              interactiveNameFor(request.scope(), surface, type),
              spec.script(),
              true,
              spec.environment(),
              pinned.commandId(),
              pinned.ref(),
              (commandId, exitCode, terminatedManually) -> {
                renameableInteractive.remove(commandId);
                sweep.onExit(commandId, exitCode, terminatedManually);
              },
              new AgentLaunchMetadata(
                  type.name(),
                  surface.key(),
                  rendered.record().toJson(),
                  rendered.redactions()));
    } catch (RuntimeException e) {
      renameableInteractive.remove(pinned.commandId());
      throw e;
    }
    if (tracked != null) {
      retarget(pinned.commandId(), tracked);
    }
    // The live transcript import, as for a chat: the PTY is for the person at the terminal, and the
    // transcript is what the host's session log and conversation view read while the run is live.
    transcriptTail.startTail(command.id(), type);
    for (String turn : turns.subList(Math.min(1, turns.size()), turns.size())) {
      commands.sendKeystrokes(command.id(), turn);
    }
    return command;
  }

  /**
   * The turns a session opens with, in order: <b>the surface's configured initial prompt first</b>,
   * then whatever the caller composed.
   *
   * <p>The two are different things and this is where that stops being blurred. The initial prompt
   * belongs to the surface — it is the same sentence every session started from that place opens
   * with, written once in the editor — and the caller's is this one session's. So the configured one
   * goes first, and the caller's follows it as a second turn rather than replacing it.
   *
   * <p><b>They almost never both arrive.</b> The owner settled that a user prompt landing alongside
   * an initial prompt is the failure shape rather than the normal one — a human's prompt arrives
   * later, after reading what came back — so this deliberately does not design for simultaneity: a
   * chat writes both to stdin in order, and an interactive launch seeds the first on argv and types
   * the second into the PTY. Typing into a TUI that is still starting is exactly the race that makes
   * a second opening turn a shape to avoid, and it is avoided by not sending one, not by buffering.
   *
   * <p>{@code deliverTaskPrompt} keeps deciding <em>whether</em> the task-prompt fetch is what this
   * run does. When it is, the fetch instruction is the only opening turn: the caller's composed text
   * is the draft the agent is about to pull over MCP, and pushing it as well would deliver it twice
   * in two shapes.
   */
  private List<String> openingTurns(
      AgentSurfaceConfiguration configuration, AgentLaunchRequest request) {
    if (request.deliverTaskPrompt()) {
      return List.of(taskPromptTurn(configuration));
    }
    List<String> turns = new ArrayList<>();
    String initial = initialPrompt(configuration);
    if (!initial.isBlank()) {
      turns.add(initial);
    }
    String composed = request.initialContext();
    if (composed != null && !composed.isBlank()) {
      turns.add(composed);
    }
    return List.copyOf(turns);
  }

  /**
   * The turn a composed run opens with: <b>the surface's configured initial prompt, and the host's
   * own bootstrap sentence when it has none.</b>
   *
   * <p>This is where {@link #TASK_PROMPT_BOOTSTRAP} and the initial prompt meet, and the resolution
   * is that they are the same field one release apart. The sentence {@code epic.autonomous} and
   * {@code ticket.dispatch} push today <em>is</em> an initial prompt: one line, per surface, carrying
   * the user's authority while the work item carries the content. So the store seeds it as
   * those two surfaces' initial prompt — each with its own daemon's noun, "this project" and "this
   * workspace", because harmonising two live literals would change what one of them pushes on the
   * day the store ships — and a configured value simply wins here.
   *
   * <p>The host's constructor argument does not go away; it becomes the fallback for a container
   * born without a document, which is the same rung every other shipped constant falls back to.
   */
  private String taskPromptTurn(AgentSurfaceConfiguration configuration) {
    String initial = initialPrompt(configuration);
    return initial.isBlank() ? taskPromptBootstrap : initial;
  }

  /**
   * The surface's initial prompt with its placeholders filled in — {@code {{epic}}}, {@code
   * {{repository}}}, {@code {{branch}}} and the rest of {@link AgentPromptTemplate#NAMES}.
   *
   * <p>The checkout answers what it knows and the host answers the rest through {@link
   * AgentDefaults#ambientFacts()}; a name nobody can answer is left literal rather than rendered as
   * {@code null}, so a prompt with a hole in it reads as one.
   */
  private String initialPrompt(AgentSurfaceConfiguration configuration) {
    String template = configuration.initialPrompt();
    if (template == null || template.isBlank()) {
      return "";
    }
    Map<String, String> facts = new HashMap<>(defaults.ambientFacts());
    if (checkout != null) {
      facts.put("branch", checkout.branch());
      facts.put("commit", checkout.commitHash());
    }
    return AgentPromptTemplate.render(template, facts);
  }

  /**
   * Launches an interactive agent login terminal (a normal PTY command, kind {@code TERMINAL}) so an
   * operator can complete the one-time sign-in (Claude: OAuth through the REPL onboarding; Kimi: the
   * device-code flow). Writes to the shared credential volume, so it signs in every container at
   * once.
   *
   * <p><b>A door, not a fallback.</b> It used to be what the three launch paths returned when the
   * harness was signed out, which made every one of them able to answer with a session nobody asked
   * for. They refuse now (see {@link #requireSignedIn}) and this stays exactly where it was, opened
   * deliberately by a caller that tells the user what it is.
   *
   * <p><b>Claude only, one more refusal first.</b> Once qits-egress holds this node's real login, the
   * shared volume's {@code .credentials.json} carries its placeholder rather than a real one (see the
   * dossier page "Claude credential in qits-egress"). A person completing the REPL onboarding against
   * a volume already in that state would type a real OAuth code back into it — overwriting the
   * placeholder with a real credential, which breaks the swap qits-egress's injection depends on and
   * the refresh-token rotation it owns instead. So this checks the file itself, the same one {@code
   * claude} reads and writes, and refuses before rendering anything. Kimi carries no such hand-over
   * and is unchanged.
   *
   * @throws ClaudeLoginHeldByEgressException when the credential volume already holds qits-egress's
   *     placeholder for Claude
   */
  public Command launchLogin(AgentType agentType) {
    if (agentType == AgentType.CLAUDE && claudeLoginHeldByEgress(claudeMount)) {
      throw new ClaudeLoginHeldByEgressException();
    }
    LaunchSpec spec = renderLogin(agentType);
    String name =
        switch (agentType) {
          case CLAUDE -> "Claude sign-in";
          case KIMI -> "Kimi sign-in";
        };
    // No surface: a sign-in terminal is not a session anyone started from anywhere in the product,
    // and giving it one would key it to a configuration it must not render — and so no launch
    // record either, for the same reason: there was no configuration to record.
    return commands.launchAgent(
        name,
        spec.script(),
        true,
        spec.environment(),
        null,
        null,
        null,
        AgentLaunchMetadata.of(agentType.name(), null));
  }

  /**
   * The {@code claudeAiOauth.accessToken} qits-egress writes to the shared credential volume, in
   * place of a real one, once it holds this node's real Claude login (see the dossier page "Claude
   * credential in qits-egress").
   */
  static final String CLAUDE_EGRESS_PLACEHOLDER_TOKEN = "qits-egress-placeholder";

  /**
   * Whether {@code claudeAiOauth.accessToken} in {@code credentialsJson} — the raw contents of
   * {@code $CLAUDE_CONFIG_DIR/.credentials.json} — is qits-egress's placeholder rather than a real
   * login. Answers false for {@code null}, blank or unparseable content, or one with no such field:
   * the broader not-signed-in gate is {@link #requireSignedIn}, and this one additional refusal must
   * not itself misfire over a read race or a shape it does not recognise.
   */
  static boolean isEgressPlaceholderCredentials(String credentialsJson) {
    if (credentialsJson == null || credentialsJson.isBlank()) {
      return false;
    }
    try {
      JsonObject oauth = new JsonObject(credentialsJson).getJsonObject("claudeAiOauth");
      return oauth != null
          && CLAUDE_EGRESS_PLACEHOLDER_TOKEN.equals(oauth.getString("accessToken"));
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  /**
   * {@link #isEgressPlaceholderCredentials(String)} read off the shared credential volume's own
   * file — {@code <claudeMount>/.claude/.credentials.json}, the same one {@code claude} itself reads
   * and writes. False for a blank mount or a missing/unreadable file: nothing to refuse a login
   * over.
   */
  private static boolean claudeLoginHeldByEgress(String claudeMount) {
    if (claudeMount == null || claudeMount.isBlank()) {
      return false;
    }
    Path credentials =
        AgentTranscripts.configDir(claudeMount, AgentType.CLAUDE).resolve(".credentials.json");
    try {
      return isEgressPlaceholderCredentials(Files.readString(credentials));
    } catch (IOException unreadable) {
      return false;
    }
  }

  /**
   * Refuses this launch when nobody has signed the harness in on the shared credential volume.
   *
   * <p>The one place the auth gate is applied, and the change is what it does with the answer: the
   * three call sites used to <em>substitute</em> {@link #launchLogin}'s bare REPL for the session
   * that was asked for. The swap was invisible — the caller received a command and attached to it,
   * exactly as it would for a real session — so a user could not tell a signed-out platform from a
   * working one, and an unattended dispatch reported that it had started an agent when it had
   * started a sign-in prompt nobody would ever look at.
   *
   * <p>Asked at launch, and deliberately not read off the capability report: that report is taken
   * once at container start and an operator can sign in a minute later, so a cached answer is a fine
   * <em>display</em> and a wrong gate.
   *
   * @throws AgentNotSignedInException naming the harness, for a caller to turn into its own answer
   */
  private void requireSignedIn(AgentType agentType) {
    if (!authStatus.isLoggedIn(agentType)) {
      throw new AgentNotSignedInException(agentType);
    }
  }

  /** Renders the interactive login command with the shared-volume credential overlay. */
  LaunchSpec renderLogin(AgentType agentType) {
    Map<String, String> env = new HashMap<>();
    if (claudeMount != null && !claudeMount.isBlank()) {
      switch (agentType) {
        case CLAUDE -> env.put("HOME", claudeMount);
        // Kimi uses KIMI_CODE_HOME, set at the container level; login must run against the real
        // volume home (no per-launch mktemp farm) so credential writes survive.
        case KIMI -> env.put("KIMI_CODE_HOME", claudeMount + "/.kimi-code");
      }
    }
    return switch (agentType) {
      case CLAUDE ->
          // Run the `claude` REPL: its first-run onboarding renders a paste-the-code prompt over
          // the PTY and reads it from stdin, so an operator completes sign-in in the terminal.
          // `claude auth login` works over a PTY too (2.1.283 prints a manual URL and reads the
          // pasted code from stdin; qits-system-runner-daemon's SignIns drives exactly that).
          new LaunchSpec("exec claude" + ClaudeCodeAgent.noAttributionFlag(), true, env);
      case KIMI ->
          // Kimi login is a device-code flow that prints the verification URL + user code and
          // polls, so it works plainly over a TTY.
          new LaunchSpec("exec kimi login", true, env);
    };
  }

  /**
   * A launch's session identity, generated before anything exists: the command id (rendered into the
   * session-report hook URL) and the first {@link AgentSessionRef} of its session list.
   */
  record PinnedSession(String commandId, AgentSessionRef ref) {}

  /**
   * The harness for this launch. A resume is pinned to the resumed session's recorded harness (a
   * Claude session can't be resumed under Kimi, and its transcript layout and auth probe are
   * harness-specific), overriding any explicit choice or default. A fresh launch resolves normally:
   * explicit choice → the configured default → CLAUDE.
   *
   * <p>A resume of a session this container never drove — one an earlier container did, whose
   * transcript survived on the credential volume — has no recorded harness here, and resolves like a
   * fresh launch. That is the harness its transcript is then looked for under (see {@link
   * #pinSession}), so a wrong guess is refused rather than resumed under the other harness.
   */
  private AgentType resolveHarness(String resumeSessionId, AgentType explicit) {
    if (resumeSessionId != null) {
      Optional<AgentType> resumed =
          commands.agentTypeForSession(resumeSessionId).flatMap(AgentType::parse);
      if (resumed.isPresent()) {
        return resumed.get();
      }
    }
    return defaults.resolve(explicit);
  }

  /**
   * Pins the launch's session identity. Fresh launches pin a brand-new UUID ({@code PINNED}); Kimi
   * Code cannot pin a fresh session id, so its fresh launches return a {@code null} ref and the id is
   * learned from the harness's SessionStart hook. Resume reuses {@code resumeSessionId} in place
   * ({@code RESUMED}); fork branches it into a fresh pin ({@code FORKED}, with the origin recorded).
   *
   * <p>Resume and fork require the session to belong to <em>this container</em>, or its transcript
   * to be on the shared credential volume. {@code CommandStore} does not survive a container
   * recreate, so it cannot vouch for a session an earlier container drove; the transcript can, and
   * it is what the harness resumes from anyway ({@link AgentTranscripts#exists(String, AgentType,
   * String)}, under the resolved harness's config dir). Without either the check fails closed: the
   * session is refused.
   */
  PinnedSession pinSession(String resumeSessionId, boolean fork, AgentType agentType) {
    String commandId = Ids.newId().toString();
    if (resumeSessionId == null) {
      if (fork) {
        throw new InvalidCommandRequestException("fork requires resumeSessionId");
      }
      if (agentType == AgentType.KIMI) {
        // Kimi cannot pin a new session id; the SessionStart hook will report it later.
        return new PinnedSession(commandId, null);
      }
      return new PinnedSession(
          commandId,
          new AgentSessionRef(
              Ids.newId().toString(), AgentSessionSource.PINNED, null, null, Instant.now()));
    }
    requireSessionId(resumeSessionId, "session id", agentType);
    if (!commands.ownsSession(resumeSessionId)
        && !AgentTranscripts.exists(claudeMount, agentType, resumeSessionId)) {
      throw new InvalidCommandRequestException(
          "Session "
              + resumeSessionId
              + " was not started in this container and cannot be resumed here");
    }
    if (fork) {
      if (agentType == AgentType.KIMI) {
        throw new InvalidCommandRequestException("fork is not supported by Kimi Code");
      }
      return new PinnedSession(
          commandId,
          new AgentSessionRef(
              Ids.newId().toString(),
              AgentSessionSource.FORKED,
              resumeSessionId,
              null,
              Instant.now()));
    }
    return new PinnedSession(
        commandId,
        new AgentSessionRef(resumeSessionId, AgentSessionSource.RESUMED, null, null, Instant.now()));
  }

  private void requireSessionId(String value, String label, AgentType agentType) {
    if (agentType == AgentType.KIMI) {
      if (value == null || !value.matches(KIMI_SESSION_PATTERN)) {
        throw new InvalidCommandRequestException("Invalid " + label + ": " + value);
      }
      return;
    }
    requireUuid(value, label);
  }

  /** Configures the agent's session flags + report hook from the pinned identity. */
  private CodingAgent withSession(
      CodingAgent agent, PinnedSession pinned, AgentSurfaceConfiguration configuration) {
    AgentSessionRef ref = pinned.ref();
    if (ref != null) {
      switch (ref.source()) {
        case PINNED -> agent.sessionId(ref.sessionId());
        case RESUMED -> agent.resume(ref.sessionId());
        case FORKED -> agent.resume(ref.forkedFromSessionId()).fork(ref.sessionId());
        case SWITCHED, REPORTED ->
            throw new IllegalStateException(
                "SWITCHED/REPORTED are hook-reported, never a launch source");
      }
    }
    agent
        .activityTracking(configuration.activityTracking())
        .sessionReporting(sessionReportUrl(pinned.commandId()));
    // Every launch path is told; the harness decides which shapes render it (Claude: the
    // interactive REPL only). A service built without defaults wires nothing.
    if (defaults != null) {
      agent.workLinks(
          defaults.workLinksEnabled(),
          defaults.workLinkProjects(),
          defaults.platformDomain().orElse(null));
    }
    return agent;
  }

  /**
   * The loopback hook endpoint for {@code commandId} — the agent's lifecycle hooks POST their stdin
   * JSON here, to this daemon's own webhook, which relays it home over the control socket. It targets
   * {@code 127.0.0.1}, so no resolver host is baked into the hook command. The {@code commandId}
   * rides as a query parameter so the webhook stays a dumb forwarder.
   */
  public String sessionReportUrl(String commandId) {
    return "http://127.0.0.1:" + hooksPort + "/hooks/claude-code?commandId=" + commandId;
  }

  /**
   * The exit chain of a chat and of an interactive session: stop the live tail first (so no tail
   * write can race the sweep), then the reconciling sweep, which waits for the harness's JSONL flush
   * to catch up with what the tail already imported before its delete-and-reimport.
   */
  private CommandExitListener liveTranscriptSweep() {
    return (commandId, exitCode, terminatedManually) -> {
      long importedLive = transcriptTail.stopAndDrain(commandId);
      transcripts.onChatExit(commandId, importedLive);
    };
  }

  /**
   * Renders the stream-json chat launch for {@code scope} with its MCP servers attached, {@code
   * desk}'s steering appended to the system prompt, and {@code HOME} pointed at the shared
   * credential volume. Package-visible so the credential overlay is assertable without spawning
   * anything.
   */
  LaunchSpec renderChat(
      AgentMcpScope scope, AgentSurface surface, PinnedSession pinned, AgentType agentType) {
    return renderedChat(scope, surface, pinned, agentType).spec();
  }

  /**
   * A rendered launch and the record of what it was rendered from — the pair every launch path needs,
   * because the command carries both.
   */
  record Rendered(LaunchSpec spec, AgentLaunchRecord record, List<String> redactions) {}

  /** {@link #renderChat} with the launch record beside it. */
  Rendered renderedChat(
      AgentMcpScope scope, AgentSurface surface, PinnedSession pinned, AgentType agentType) {
    return renderedChat(scope, surface, pinned, agentType, null);
  }

  /** {@link #renderedChat} with the agent's own config checkout, or null for none. */
  Rendered renderedChat(
      AgentMcpScope scope,
      AgentSurface surface,
      PinnedSession pinned,
      AgentType agentType,
      Path agentConfigDir) {
    return renderedChat(scope, surface, pinned, agentType, agentConfigDir, Map.of());
  }

  /** {@link #renderedChat} with this launch's environment overlay — see {@link #overlaid}. */
  Rendered renderedChat(
      AgentMcpScope scope,
      AgentSurface surface,
      PinnedSession pinned,
      AgentType agentType,
      Path agentConfigDir,
      Map<String, String> environment) {
    return renderedChat(
        scope, surface, pinned, agentType, agentConfigDir, environment, CONTAINER_KEY);
  }

  /** {@link #renderedChat} named from {@code entityKey}'s entity — see {@link #sessionName}. */
  Rendered renderedChat(
      AgentMcpScope scope,
      AgentSurface surface,
      PinnedSession pinned,
      AgentType agentType,
      Path agentConfigDir,
      Map<String, String> environment,
      String entityKey) {
    return render(
        scope,
        surface,
        pinned,
        agentType,
        false,
        false,
        null,
        agentConfigDir,
        environment,
        entityKey);
  }

  /**
   * The Claude chat transport, carrying the Remote Control enable when the surface's knob is on.
   *
   * <p>The enable rides the transport rather than the command line because {@code --remote-control}
   * is dropped by the harness under {@code --print} — see {@link StreamJsonChatProtocol} — which is
   * why remote control is a chat-side mechanism here and a flag on the interactive shape, the
   * opposite way round from the intuition. It used to be unconditional and named after the branch;
   * it is now the configured knob, named by {@link AgentRemoteControl#sessionName}, and a surface
   * with the knob off gets no bridge.
   */
  private ChatProtocolFactory claudeChatProtocol(
      PinnedSession pinned,
      AgentSurface surface,
      AgentSurfaceConfiguration configuration,
      String entityKey) {
    if (!configuration.remoteControl()) {
      return process -> new StreamJsonChatProtocol(process, pinned.commandId(), null);
    }
    return process -> {
      // Named at spawn rather than when the factory was built, with the name noted for
      // trackRenameable to compare against once the chat is registered.
      String name = sessionName(entityKey, surface.key());
      namedAtSpawn.put(pinned.commandId(), name);
      return new StreamJsonChatProtocol(process, pinned.commandId(), name);
    };
  }

  /**
   * Makes a just-launched chat renameable by {@link #setEntity}, if its transport was a named Claude
   * one — a Kimi chat or one with Remote Control off left nothing in {@link #namedAtSpawn}, and this
   * is then a no-op.
   *
   * <p>The order closes the window between spawn and registration. The entry is published first and
   * the name re-rendered after: a {@code setEntity} whose store came later iterates after the publish
   * and renames the chat itself; one whose store came earlier is seen here, and the chat is renamed
   * from here. Either way no session keeps a name rendered from facts that have since moved.
   */
  private void trackRenameable(String commandId, AgentSurface surface, String entityKey) {
    String named = namedAtSpawn.remove(commandId);
    if (named == null) {
      return;
    }
    renameableChats.put(commandId, new ChatName(entityKey, surface.key()));
    String current = sessionName(entityKey, surface.key());
    if (!current.equals(named)) {
      commands.chatRename(commandId, current);
    }
  }

  /**
   * The one place a session name is computed: the session key's entity id and facts as they stand
   * right now — for the container's own key, its {@link AgentDefaults#entityId()} — the surface and
   * the checkout branch. The chat transport, the launch record, the interactive flag and every live
   * rename all ask here, so the name a launch records is the name it was given.
   */
  private String sessionName(String entityKey, String surfaceKey) {
    SessionEntity known = entities.get(entityKey);
    return AgentRemoteControl.sessionName(
        CONTAINER_KEY.equals(entityKey)
            ? defaults == null ? null : defaults.entityId().orElse(null)
            : idOf(known),
        known == null ? EntityFacts.NONE : known.facts(),
        surfaceKey,
        checkout == null ? null : checkout.branch());
  }

  /**
   * Builds the ACP session inputs for a Kimi chat: the same scoped MCP servers {@link
   * AgentMcpServers} produces (carried protocol-native on {@code session/new}, no {@code mcp.json}), with per-server
   * bare {@code enabledTools} (the shared prefix-strip); the resumed session id when this launch
   * resumes; and the session-id sink that records the id kimi returns from {@code session/new} on the
   * command (kimi can't pin a fresh id, so the id is learned, not pinned).
   */
  AcpSessionConfig buildAcpSessionConfig(
      AgentMcpScope scope, AgentSurface surface, PinnedSession pinned) {
    return buildAcpSessionConfig(scope, surface, pinned, false);
  }

  /**
   * {@link #buildAcpSessionConfig} with the autonomous read-only marking: {@code readOnly} appends
   * the {@code agentReadOnly} marker to each server URL — the ACP counterpart of {@link
   * #renderAutonomousChat}'s URL marking. See {@link #markReadOnly}.
   */
  AcpSessionConfig buildAcpSessionConfig(
      AgentMcpScope scope, AgentSurface surface, PinnedSession pinned, boolean readOnly) {
    return buildAcpSessionConfig(scope, surface, pinned, readOnly, Map.of());
  }

  /**
   * {@link #buildAcpSessionConfig} with this launch's environment overlay, whose {@code QITS_TOKEN}
   * becomes the platform servers' bearer — see {@link #withLaunchBearer}.
   */
  AcpSessionConfig buildAcpSessionConfig(
      AgentMcpScope scope,
      AgentSurface surface,
      PinnedSession pinned,
      boolean readOnly,
      Map<String, String> environment) {
    AgentSurfaceConfiguration configuration = configurationFor(surface);
    List<AcpSessionConfig.AcpMcpServer> servers = new ArrayList<>();
    List<ScopedMcp> attached =
        attachedServers(scope, configuration, readOnly, environment).servers();
    for (ScopedMcp server : attached) {
      // The central qits server only with fixed headers (qits-625): Kimi has no headers helper, so
      // without a header the server would only ever answer 401 — a dead tool, not a missing one.
      if (QITS_MCP_KEY.equals(server.key()) && server.headers().isEmpty()) {
        continue;
      }
      servers.add(
          new AcpSessionConfig.AcpMcpServer(
              server.key(),
              server.url(),
              KimiCodeAgent.stripServerPrefix(server.key(), server.allowedTools()),
              server.headers()));
    }
    // Kimi carries servers protocol-native on session/new — (key, url, tools) and now headers — so
    // an external catalog server rides here rather than through a config file, which is also why the
    // catalog is url-transport only: there is no place on this message for a stdio command.
    for (AgentExternalMcpServer server : externalServers(configuration, attached)) {
      servers.add(
          new AcpSessionConfig.AcpMcpServer(
              server.key(),
              server.url(),
              // An operator's list, so either form of tool name is honoured — the same entry
              // pre-approves the same tools on both harnesses.
              KimiCodeAgent.stripServerPrefix(server.key(), server.allowedTools(), true),
              server.hasCredential()
                  ? Map.of(server.headerName(), server.headerValue())
                  : Map.of()));
    }
    AgentSessionRef ref = pinned.ref();
    String resumeSessionId =
        ref != null && ref.source() == AgentSessionSource.RESUMED ? ref.sessionId() : null;
    String commandId = pinned.commandId();
    return new AcpSessionConfig(
        AgentTranscriptService.CONTAINER_CWD,
        servers,
        resumeSessionId,
        id -> commands.reportAgentSession(commandId, id, null));
  }

  /**
   * Renders the autonomous run as a stream-json chat — like {@link #renderChat}, but with each
   * server URL read-only marked.
   */
  LaunchSpec renderAutonomousChat(
      AgentMcpScope scope, AgentSurface surface, PinnedSession pinned, AgentType agentType) {
    return renderedAutonomousChat(scope, surface, pinned, agentType).spec();
  }

  /** {@link #renderAutonomousChat} with the launch record beside it. */
  Rendered renderedAutonomousChat(
      AgentMcpScope scope, AgentSurface surface, PinnedSession pinned, AgentType agentType) {
    return renderedAutonomousChat(scope, surface, pinned, agentType, null);
  }

  /** {@link #renderedAutonomousChat} with the agent's own config checkout, or null for none. */
  Rendered renderedAutonomousChat(
      AgentMcpScope scope,
      AgentSurface surface,
      PinnedSession pinned,
      AgentType agentType,
      Path agentConfigDir) {
    return render(
        scope,
        surface,
        pinned,
        agentType,
        false,
        true,
        null,
        agentConfigDir,
        Map.of(),
        CONTAINER_KEY);
  }

  /**
   * Renders the interactive TUI launch: the same scope servers and overlays as chat, but the full
   * REPL ({@code start()}) with an optional seed prompt embedded. No {@code flatOutput} — xterm.js
   * renders the TUI; the readable conversation is the imported transcript.
   */
  LaunchSpec renderInteractive(
      AgentMcpScope scope,
      AgentSurface surface,
      String initialContext,
      PinnedSession pinned,
      AgentType agentType) {
    return renderedInteractive(scope, surface, initialContext, pinned, agentType).spec();
  }

  /** {@link #renderInteractive} with the launch record beside it. */
  Rendered renderedInteractive(
      AgentMcpScope scope,
      AgentSurface surface,
      String initialContext,
      PinnedSession pinned,
      AgentType agentType) {
    return renderedInteractive(scope, surface, initialContext, pinned, agentType, null);
  }

  /** {@link #renderedInteractive} with the agent's own config checkout, or null for none. */
  Rendered renderedInteractive(
      AgentMcpScope scope,
      AgentSurface surface,
      String initialContext,
      PinnedSession pinned,
      AgentType agentType,
      Path agentConfigDir) {
    return renderedInteractive(
        scope, surface, initialContext, pinned, agentType, agentConfigDir, Map.of());
  }

  /** {@link #renderedInteractive} with this launch's environment overlay — see {@link #overlaid}. */
  Rendered renderedInteractive(
      AgentMcpScope scope,
      AgentSurface surface,
      String initialContext,
      PinnedSession pinned,
      AgentType agentType,
      Path agentConfigDir,
      Map<String, String> environment) {
    return renderedInteractive(
        scope,
        surface,
        initialContext,
        pinned,
        agentType,
        agentConfigDir,
        environment,
        CONTAINER_KEY);
  }

  /**
   * {@link #renderedInteractive} named from {@code entityKey}'s entity — see {@link #sessionName}.
   */
  Rendered renderedInteractive(
      AgentMcpScope scope,
      AgentSurface surface,
      String initialContext,
      PinnedSession pinned,
      AgentType agentType,
      Path agentConfigDir,
      Map<String, String> environment,
      String entityKey) {
    return render(
        scope,
        surface,
        pinned,
        agentType,
        true,
        false,
        initialContext,
        agentConfigDir,
        environment,
        entityKey);
  }

  /**
   * The one render, and the one place a launch record is built from what it rendered.
   *
   * <p>A chat calls {@code chat()}; an interactive launch calls {@code start()} and carries an argv
   * seed. One render means one launch record, so the record cannot disagree with what ran.
   *
   * <p>{@code unattended} is the autonomous run's fence: nobody watches a composed run's first turn
   * under skip-permissions, so every server url is read-only marked. The fence is the union of the
   * run's shape and the configuration's own {@code readOnly} flag. See {@link #markReadOnly}.
   *
   * <p>{@code environment} is the request's overlay: laid over the rendered process environment
   * last ({@link #overlaid}), and its {@code QITS_TOKEN}, when there is one, is the bearer on every
   * platform server ({@link #withLaunchBearer}).
   */
  private Rendered render(
      AgentMcpScope scope,
      AgentSurface surface,
      PinnedSession pinned,
      AgentType agentType,
      boolean interactive,
      boolean unattended,
      String initialContext,
      Path agentConfigDir,
      Map<String, String> environment,
      String entityKey) {
    AgentSurfaceConfiguration configuration = configurationFor(surface);
    CodingAgent agent = CodingAgentFactory.ofType(agentType);
    // The launch's own overlay, visible to the agent before it is asked to render anything from it.
    // ClaudeCodeAgent's qits-egress proxy injection (qits-2658) reads QITS_EGRESS_PROXY and
    // QITS_TOKEN off its own `environment` field while it renders — a value this overlay applied
    // only through overlaid() below, after start()/chat() already ran, would never be seen there.
    // overlaid() still applies the very same map again, last, so every existing guarantee of the
    // overlay (it wins over what the library itself sets, an empty value removes a variable) is
    // exactly what it was; this is additional visibility for the harness, not a different rule.
    if (environment != null) {
      environment.forEach(
          (key, value) -> {
            if (value != null && !value.isEmpty()) {
              agent.environment(key, value);
            }
          });
    }
    Attached resolved = attachedServers(scope, configuration, unattended, environment);
    List<ScopedMcp> attached = resolved.servers();
    for (ScopedMcp server : attached) {
      // Two rules for the central `qits` platform server (qits-630, owner-decided), Claude only —
      // Kimi gets this server only with fixed headers (qits-625), see buildAcpSessionConfig:
      if (agentType == AgentType.CLAUDE && QITS_MCP_KEY.equals(server.key())) {
        if (server.headers().isEmpty()) {
          // No fixed bearer from the host (qits-876): every live container now carries a
          // non-expiring QITS_TOKEN, so a host with none left to give has no way to authenticate
          // this server at all, and an unauthenticated entry would only ever answer 401 — a dead
          // tool, not a missing one. Left out entirely, same as Kimi above.
          continue;
        }
        // it carries the host's fixed headers (a workspace's non-expiring runner-issued token,
        // qits-625);
        agent.mcpServer(server.key(), McpServers.httpMcp(server.url(), server.headers()));
        // and it is pre-approved on every surface, skip-permissions or not — the bearer on each call
        // is the session's own credential, so the server can already refuse anything the caller may
        // not do, and a surface that prompts should not stop a session on its first qits tool call.
        agent.allowedTools(QITS_PRE_APPROVED_TOOLS);
      } else {
        // Any other platform server a host may still hand over, with its fixed headers (qits-625).
        // Its list reaches Kimi through enabledTools; on Claude every shape skips permissions.
        agent.mcpServer(server.key(), McpServers.httpMcp(server.url(), server.headers()));
      }
    }
    // The host's in-container servers (a browser, say), after the url servers. Claude only: Kimi's
    // ACP session has no place for a stdio command. Pre-approved like the qits server, because a
    // prompting surface should not stop on its first call to a tool the image ships for it.
    if (agentType == AgentType.CLAUDE) {
      for (LocalMcp server : mcpServers.localServers()) {
        agent.mcpServer(server.key(), McpServers.stdioMcp(server.command()));
        agent.allowedTools(server.allowedTools());
      }
    }
    // The catalog's servers, after the platform's own: the key order is deliberate, because both
    // harnesses interpolate the serialized object into a shell argument the suites assert literally.
    // Their pre-approval lists DO render, because an external server is the first case where the
    // permission mode is likely to be anything but skip — and a prompting session with an
    // unapproved third-party tool would stop on its first call.
    for (AgentExternalMcpServer server : externalServers(configuration, attached)) {
      agent.mcpServer(
          server.key(),
          McpServers.httpMcp(
              server.url(),
              server.hasCredential() ? Map.of(server.headerName(), server.headerValue()) : Map.of()));
      agent.allowedTools(server.allowedTools());
    }
    if (interactive && initialContext != null && !initialContext.isBlank()) {
      agent.initialContext(initialContext);
    }
    CodingAgent rendered =
        configured(
            agent, agentType, pinned, configuration, interactive, agentConfigDir, entityKey);
    LaunchSpec spec = overlaid(interactive ? rendered.start() : rendered.chat(), environment);
    return new Rendered(
        spec,
        launchRecord(configuration, agentType, rendered, resolved, interactive, entityKey),
        // The header values this render carries — the host's fixed headers on its own servers and
        // the catalog's credentials. Neither harness's script carries them any more: both take the
        // values through the launch environment (Claude since qits-3028, Kimi since qits-3097). The
        // command is still stored with them replaced, as a guard should one ever reach a script.
        java.util.stream.Stream.concat(
                attached.stream().flatMap(server -> server.headers().values().stream()),
                externalServers(configuration, attached).stream()
                    .filter(AgentExternalMcpServer::hasCredential)
                    .map(AgentExternalMcpServer::headerValue))
            .distinct()
            .toList());
  }

  /**
   * What the harness could not render, plus the attachments this launch skipped — a retired server
   * a stored surface still names, or {@code qits} in a container with no address for it. Recorded
   * rather than silent, because "which servers did this session have" is what a launch record is
   * for.
   */
  private static List<String> notes(CodingAgent rendered, Attached attached) {
    if (attached.notes().isEmpty()) {
      return rendered.renderNotes();
    }
    List<String> notes = new ArrayList<>(rendered.renderNotes());
    notes.addAll(attached.notes());
    return List.copyOf(notes);
  }

  /**
   * What this launch ran with, as a record on the command. Built from the agent that was just
   * rendered rather than from the configuration alone, so it says what the harness <em>did</em> —
   * including the knobs it could not honour, which is the difference between a record and a copy of
   * the row.
   */
  private AgentLaunchRecord launchRecord(
      AgentSurfaceConfiguration configuration,
      AgentType agentType,
      CodingAgent rendered,
      Attached attached,
      boolean interactive,
      String entityKey) {
    List<AgentLaunchRecord.AttachedServer> servers = new ArrayList<>();
    for (ScopedMcp server : attached.servers()) {
      servers.add(
          new AgentLaunchRecord.AttachedServer(
              server.key(), server.url().contains(READ_ONLY_MARKER)));
    }
    if (agentType == AgentType.CLAUDE) {
      for (LocalMcp server : mcpServers.localServers()) {
        servers.add(new AgentLaunchRecord.AttachedServer(server.key(), false));
      }
    }
    // Claude only: Kimi has no remote-control mechanism, so a Kimi session asked for no bridge and
    // records no name — the knob it was configured with is still recorded, and the note says why
    // nothing came of it.
    String remoteControlName =
        configuration.remoteControl() && agentType == AgentType.CLAUDE
            ? sessionName(entityKey, configuration.surface())
            : "";
    return new AgentLaunchRecord(
        configuration.surface(),
        agentType,
        configuration.model(),
        // What the harness took, not what the row held: a Kimi launch records no effort because it
        // rendered none, and the note beside it says the configuration asked for one.
        agentType == AgentType.CLAUDE ? configuration.effort() : "",
        configuration.permissionMode(),
        configuration.remoteControl(),
        remoteControlName,
        configuration.activityTracking(),
        servers,
        // By key. The record is stored, answered by the API and read by whoever can see a session,
        // and a header value has no business in any of those.
        configuration.externalMcpServerKeys(),
        !configuration.shipped(),
        notes(rendered, attached));
  }

  /**
   * Everything a surface's configuration puts on the agent, in one place: the credential overlay,
   * the session lineage, the steering, the harness knobs and the permission mode.
   *
   * <p>{@code interactive} decides only where remote control attaches. The knob itself is the
   * surface's and is <b>not</b> validated against the launch shape — when it is on the mechanism is
   * used, and which mechanism that is depends on what the shape has: a flag for the REPL, the SDK
   * control channel for a chat (wired on the transport, not here). See {@link AgentRemoteControl}.
   */
  private CodingAgent configured(
      CodingAgent agent,
      AgentType agentType,
      PinnedSession pinned,
      AgentSurfaceConfiguration configuration,
      boolean interactive,
      Path agentConfigDir,
      String entityKey) {
    CodingAgent configured =
        withPermissions(
            withSteering(
                withSession(
                    withAgentConfig(
                        withAgentHome(agent, agentType),
                        agentType,
                        agentConfigDir,
                        configuration.disabledPlugins()),
                    pinned,
                    configuration),
                configuration),
            configuration);
    // Every surface can set these; before this epic only one refinement flow could set a model and
    // nothing at all could set an effort level. Empty is the harness's own choice, which is what
    // every launch has always taken.
    if (!configuration.model().isBlank()) {
      configured.model(configuration.model());
    }
    if (!configuration.effort().isBlank()) {
      configured.effort(configuration.effort());
    }
    // The front desk is one long-lived session that is resumed rather than restarted, so it is the
    // one surface let run to a large context before it compacts. Every other surface keeps the
    // harness's own threshold.
    if (configuration.surface().equals(AgentSurface.PROJECT_WORK.key())) {
      configured.autocompact(PROJECT_WORK_AUTOCOMPACT);
    }
    if (interactive && configuration.remoteControl()) {
      configured.remoteControl(sessionName(entityKey, configuration.surface()));
    }
    return configured;
  }

  /**
   * Appends the surface configuration's steering to the agent's system prompt, if it has any. An
   * <em>empty</em> appendix is a first-class value and not an absence: {@link
   * AgentSurface#PROJECT_WORK} steers with nothing on purpose, which is the reason a steering axis
   * could be added without touching a single running launch.
   *
   * <p>This is where the {@code switch} over the desk went. The prompt is now whatever the surface's
   * configuration holds — an operator's edit, or the shipped constant when the container was born
   * without a document.
   */
  private CodingAgent withSteering(CodingAgent agent, AgentSurfaceConfiguration configuration) {
    String prompt = configuration.systemPromptAppendix();
    return prompt == null ? agent : agent.appendSystemPrompt(prompt);
  }

  /**
   * The system-prompt appendix a surface <em>ships</em> with, or {@code null} for one that steers
   * with nothing — the fallback for a container born without a configuration document. Three
   * surfaces have one. The tickets desk has to say what it is, because it shares every one of its
   * tools with the desk beside it; the two composed runs carry {@link #COMPOSED_RUN_PROMPT}, because
   * an unattended session is the one nobody can tell mid-run to stop coding in the main loop and
   * delegate. The epics desk and the four workspace surfaces are steered by the tools they were
   * given and by the container they run in, which is how this worked before there was a second desk.
   */
  static String systemPromptFor(AgentSurface surface) {
    String shipped = AgentSurfaceConfigurations.shippedSystemPrompt(surface);
    return shipped.isEmpty() ? null : shipped;
  }

  /**
   * Applies the configured permission mode.
   *
   * <p>Every launch shape in both daemons rendered {@code --dangerously-skip-permissions}
   * unconditionally, which made it an invariant nobody chose — and the amplifier that would make an
   * attached third-party MCP server dangerous inside a container holding the platform's own
   * credentials. It is now a choice, seeded as what it was, so nothing moves until somebody moves
   * it.
   */
  private CodingAgent withPermissions(
      CodingAgent agent, AgentSurfaceConfiguration configuration) {
    return configuration.permissionMode() == AgentPermissionMode.SKIP_PERMISSIONS
        ? agent.skipPermissions()
        : agent;
  }

  /**
   * What this surface runs as: the mounted document's row, or the shipped constants for a container
   * created before the document existed. Resolved once per launch and threaded through every
   * renderer, so one launch cannot render half of one configuration and half of another.
   */
  private AgentSurfaceConfiguration configurationFor(AgentSurface surface) {
    return defaults
        .surfaceConfigurations()
        .resolve(surface, defaults.defaultAgentType(), defaults.activityTrackingEnabled());
  }

  /** The platform servers a launch attaches, and why any the surface named were left out. */
  record Attached(List<ScopedMcp> servers, List<String> notes) {}

  /**
   * The platform MCP servers this launch attaches. The host says how a key becomes a url; the
   * surface's configuration says which keys attach, in what order, with which pre-approval.
   *
   * <p>A configuration that names no servers takes the host's whole list. One that names servers
   * gets them in its order, with two exceptions that skip rather than refuse, each noted in the
   * launch record:
   *
   * <ul>
   *   <li>a retired server ({@link AgentConfigurationDocument#RETIRED_SERVER_KEYS}): stored surfaces
   *       still name them until qits-projects-service cleans them up, and that must not stop
   *       launches;
   *   <li>{@code qits} when the host has no address for it ({@code QITS_PLATFORM_MCP_URL} unset):
   *       it is the only platform server, so refusing would stop every launch on that host.
   * </ul>
   *
   * <p>Any other key the host does not serve still refuses the launch: a session missing a server it
   * was configured with looks normal and simply cannot do its job.
   *
   * <p>An attachment with an empty pre-approval list takes the host's shipped one.
   *
   * <p>{@code unattended}, or an attachment's own {@code readOnly}, read-only marks the url — see
   * {@link #markReadOnly}.
   */
  private Attached attachedServers(
      AgentMcpScope scope,
      AgentSurfaceConfiguration configuration,
      boolean unattended,
      Map<String, String> environment) {
    // The launch's bearer, when its overlay carries one, on every platform server it attaches —
    // and only on those: the catalog's external servers are resolved apart and never see it.
    Attached attached = attachedServers(scope, configuration, unattended);
    Optional<String> token = launchToken(environment);
    if (token.isEmpty()) {
      return attached;
    }
    return new Attached(
        attached.servers().stream().map(server -> withLaunchBearer(server, token.get())).toList(),
        attached.notes());
  }

  /**
   * The platform servers as the host and the configuration resolve them, before a launch's own
   * {@code QITS_TOKEN} replaces their bearer.
   */
  private Attached attachedServers(
      AgentMcpScope scope, AgentSurfaceConfiguration configuration, boolean unattended) {
    if (!configuration.attachesConfiguredServers()) {
      List<ScopedMcp> hosted = mcpServers.serversFor(scope);
      return new Attached(
          unattended
              ? hosted.stream().map(AgentLaunchService::markReadOnly).toList()
              : List.copyOf(hosted),
          List.of());
    }
    List<ScopedMcp> attached = new ArrayList<>();
    List<String> notes = new ArrayList<>();
    for (AgentMcpAttachment attachment : configuration.mcpServers()) {
      String key = attachment.server();
      if (AgentConfigurationDocument.RETIRED_SERVER_KEYS.contains(
          key.toLowerCase(java.util.Locale.ROOT))) {
        notes.add(
            "Skipped the '" + key + "' MCP server: it is retired, and 'qits' replaces it.");
        continue;
      }
      Optional<ScopedMcp> hosted = mcpServers.serverFor(key, scope);
      if (hosted.isEmpty() && QITS_MCP_KEY.equals(key)) {
        notes.add(
            "Skipped the 'qits' MCP server: this container has no address for it"
                + " (QITS_PLATFORM_MCP_URL is not set).");
        continue;
      }
      ScopedMcp server =
          hosted.orElseThrow(
              () ->
                  new InvalidCommandRequestException(
                      "The "
                          + configuration.surface()
                          + " configuration attaches the '"
                          + key
                          + "' MCP server, which this daemon does not serve"));
      ScopedMcp resolved =
          new ScopedMcp(
              server.key(),
              server.url(),
              attachment.allowedTools().isEmpty()
                  ? server.allowedTools()
                  : attachment.allowedTools(),
              server.headers());
      attached.add(unattended || attachment.readOnly() ? markReadOnly(resolved) : resolved);
    }
    return new Attached(List.copyOf(attached), List.copyOf(notes));
  }

  /** The query parameter that read-only marks a platform server's url. */
  static final String READ_ONLY_MARKER = "agentReadOnly=true";

  /**
   * The same server with its url read-only marked: {@code agentReadOnly=true} appended. The fence
   * lives in the central {@code qits} server: with the marker it lists and runs only commands marked
   * as reads, and fails closed. On Claude the marked url is what the headers-helper entry carries
   * too; on Kimi it is the ACP server url.
   */
  private static ScopedMcp markReadOnly(ScopedMcp server) {
    return new ScopedMcp(
        server.key(), readOnlyMarked(server.url()), server.allowedTools(), server.headers());
  }

  private static String readOnlyMarked(String url) {
    return url + (url.contains("?") ? "&" : "?") + READ_ONLY_MARKER;
  }

  /**
   * The catalog servers this launch attaches, <b>with the reserved keys checked again at render</b>.
   *
   * <p>The store validates this on write, and this is not a second opinion about it: a document can
   * reach a container from an older service, from a hand-edited mount, or from a store that learned
   * the rule after the row was written. The failure it prevents is the one that is invisible — both
   * harnesses render <em>one</em> key-to-config object, so an external entry keyed {@code
   * qits} does not attach twice, it displaces the platform's own server, and the session looks
   * entirely normal while talking to somebody else's. That is worth refusing a launch over.
   *
   * <p>It also refuses a key that collides with a built-in this launch is actually attaching, which
   * is the same failure arriving from the other side.
   */
  private List<AgentExternalMcpServer> externalServers(
      AgentSurfaceConfiguration configuration, List<ScopedMcp> attached) {
    List<AgentExternalMcpServer> external = configuration.externalMcpServers();
    if (external.isEmpty()) {
      return external;
    }
    for (AgentExternalMcpServer server : external) {
      String key = server.key() == null ? "" : server.key().toLowerCase(java.util.Locale.ROOT);
      boolean displacesBuiltIn =
          AgentConfigurationDocument.RESERVED_SERVER_KEYS.contains(key)
              || attached.stream().anyMatch(builtIn -> builtIn.key().equalsIgnoreCase(key));
      if (displacesBuiltIn) {
        throw new InvalidCommandRequestException(
            "The "
                + configuration.surface()
                + " configuration attaches an external MCP server keyed '"
                + server.key()
                + "', which is one of this platform's own ("
                + String.join(", ", AgentConfigurationDocument.RESERVED_SERVER_KEYS)
                + "). It would displace it silently and the session would look normal while talking"
                + " to somebody else's server.");
      }
    }
    return external;
  }

  /** The overlay variable whose value becomes this launch's platform bearer. */
  static final String QITS_TOKEN = "QITS_TOKEN";

  /** The overlay's non-blank {@code QITS_TOKEN}, or empty when the launch carries none. */
  private static Optional<String> launchToken(Map<String, String> environment) {
    String token = environment == null ? null : environment.get(QITS_TOKEN);
    return token == null || token.isBlank() ? Optional.empty() : Optional.of(token.trim());
  }

  /**
   * The same platform server with {@code Authorization: Bearer <token>} in place of the host's
   * {@link AgentMcpServers#platformHeaders()} {@code Authorization}, for this launch only. A launch
   * whose overlay hands the process its own {@code QITS_TOKEN} acts as that token's principal in its
   * shell; its tools must act as the same one, not as the host. Any other host header is kept.
   * Applied to platform servers only — the catalog's external servers are never handed a platform
   * credential.
   */
  private static ScopedMcp withLaunchBearer(ScopedMcp server, String token) {
    Map<String, String> headers = new HashMap<>();
    server.headers().forEach(
        (name, value) -> {
          if (!"Authorization".equalsIgnoreCase(name)) {
            headers.put(name, value);
          }
        });
    headers.put("Authorization", "Bearer " + token);
    return new ScopedMcp(server.key(), server.url(), server.allowedTools(), headers);
  }

  /**
   * Lays the request's environment overlay over a rendered launch — last, so after {@link
   * #withAgentHome} and after anything the harness set itself, and a value in the overlay wins.
   *
   * <p>A key mapped to an empty string removes that variable from the child: it is dropped from the
   * overlay the process is spawned with, and the script opens with an {@code unset} of it, because
   * the spawned shell inherits the daemon's own environment and a variable the daemon has would
   * otherwise come through regardless. The names are shell identifiers, which {@link
   * AgentLaunchRequest} enforces. No overlay returns {@code spec} as it was.
   */
  static LaunchSpec overlaid(LaunchSpec spec, Map<String, String> environment) {
    if (environment == null || environment.isEmpty()) {
      return spec;
    }
    Map<String, String> env = new HashMap<>(spec.environment());
    List<String> removed = new ArrayList<>();
    environment.forEach(
        (name, value) -> {
          if (value.isEmpty()) {
            env.remove(name);
            removed.add(name);
          } else {
            env.put(name, value);
          }
        });
    if (removed.isEmpty()) {
      return new LaunchSpec(spec.script(), spec.interactive(), env);
    }
    removed.sort(null);
    return new LaunchSpec(
        "unset " + String.join(" ", removed) + "; " + spec.script(), spec.interactive(), env);
  }

  /**
   * Points the agent's {@code HOME} at the shared credential volume so the in-container {@code
   * claude} reads the operator's one-time OAuth login. CWD stays {@code /workspace}, so project
   * detection (the repo's own {@code .claude/}, {@code CLAUDE.md}) is unaffected. Kimi Code uses the
   * container-level {@code KIMI_CODE_HOME} and its own per-launch symlink farm, so no {@code HOME}
   * overlay is needed.
   */
  private CodingAgent withAgentHome(CodingAgent agent, AgentType agentType) {
    if (agentType == AgentType.CLAUDE && claudeMount != null && !claudeMount.isBlank()) {
      agent.environment("HOME", claudeMount);
    }
    return agent;
  }

  /**
   * Layers the agent's own config checkout over the shared volume: its memory, its skills and its
   * plugin set, the last merged against the shared {@code settings.json} by {@link
   * AgentPluginService#launchEnabledPlugins}, then the configuration's {@link
   * AgentSurfaceConfiguration#disabledPlugins} turned off over it. Claude only — Kimi has none of these seams, and a
   * launch without a checkout renders exactly what it did before there was one.
   */
  private CodingAgent withAgentConfig(
      CodingAgent agent, AgentType agentType, Path agentConfigDir, List<String> disabledPlugins) {
    if (agentType == AgentType.CLAUDE && agentConfigDir != null) {
      agent.agentConfig(
          agentConfigDir, AgentPluginService.launchEnabledPlugins(claudeMount, agentConfigDir));
    }
    if (agentType == AgentType.CLAUDE && !disabledPlugins.isEmpty()) {
      // The surface's own exclusions (qits-2967): rendered false over the layer above.
      agent.disabledPlugins(disabledPlugins);
    }
    return agent;
  }

  private String nameFor(AgentMcpScope scope, AgentSurface surface, AgentType agentType) {
    return harnessName(
        scope,
        surface,
        switch (agentType) {
          case CLAUDE -> "Claude Code";
          case KIMI -> "Kimi Code";
        });
  }

  private String interactiveNameFor(AgentMcpScope scope, AgentSurface surface, AgentType agentType) {
    return harnessName(
        scope,
        surface,
        switch (agentType) {
          case CLAUDE -> "Claude Code terminal";
          case KIMI -> "Kimi Code terminal";
        });
  }

  /**
   * The command's name — <strong>a label, and nothing more</strong>.
   *
   * <p>It used to be a cross-repo contract: the projects frontend segregated a project's sessions
   * into its two desks by matching {@code " (tickets desk)"} in this string, because a command
   * carried no surface field of its own, and renaming the label here would silently have moved every
   * ticket session into the epics list. That agreement is gone — a command reports {@code
   * agentSurface} and the frontend sorts by it (task 46e32cb3 deleted the match) — so <b>nothing
   * parses this name any more and it is free to change</b>. The {@code " (tickets desk)"} branch
   * this method special-cased for {@code project.tickets} is gone with the key itself (qits-404).
   * The scope suffix ("(repository MCP)") went with the per-service servers (qits-1174): every
   * surface now renders the plain harness label.
   */
  private static String harnessName(
      AgentMcpScope scope, AgentSurface surface, String harnessLabel) {
    return harnessLabel;
  }

  private String requireUuid(String value, String label) {
    if (value == null || !UUID_PATTERN.matcher(value).matches()) {
      throw new InvalidCommandRequestException("Invalid " + label + ": " + value);
    }
    return value;
  }
}
