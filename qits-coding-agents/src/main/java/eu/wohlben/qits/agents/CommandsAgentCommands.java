package eu.wohlben.qits.agents;

import eu.wohlben.qits.commands.AgentLaunchMetadata;
import eu.wohlben.qits.commands.AgentSessionRef;
import eu.wohlben.qits.commands.ChatProtocolFactory;
import eu.wohlben.qits.commands.Command;
import eu.wohlben.qits.commands.CommandExitListener;
import eu.wohlben.qits.commands.CommandRegistry;
import eu.wohlben.qits.commands.CommandService;
import eu.wohlben.qits.commands.CommandStore;
import eu.wohlben.qits.commands.GuardedInput;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** The production {@link AgentCommands}: a thin adapter over the commands module's three owners. */
public final class CommandsAgentCommands implements AgentCommands {

  private final CommandService commands;
  private final CommandRegistry registry;
  private final CommandStore store;

  public CommandsAgentCommands(
      CommandService commands, CommandRegistry registry, CommandStore store) {
    this.commands = commands;
    this.registry = registry;
    this.store = store;
  }

  @Override
  public Command launchAgent(
      String name,
      String script,
      boolean interactive,
      Map<String, String> environment,
      String commandId,
      AgentSessionRef agentSession,
      CommandExitListener onExit,
      AgentLaunchMetadata agent) {
    return commands.launchAgent(
        name, script, interactive, environment, commandId, agentSession, onExit, agent);
  }

  @Override
  public Command launchChat(
      String name,
      String script,
      Map<String, String> environment,
      String commandId,
      AgentSessionRef agentSession,
      CommandExitListener onExit,
      ChatProtocolFactory protocolFactory,
      AgentLaunchMetadata agent) {
    return commands.launchChat(
        name, script, environment, commandId, agentSession, onExit, protocolFactory, agent);
  }

  @Override
  public boolean chatSend(String commandId, String text) {
    return registry.chatSend(commandId, text);
  }

  @Override
  public boolean chatRename(String commandId, String name) {
    return registry.chatRename(commandId, name);
  }

  @Override
  public boolean sendKeystrokes(String commandId, String text) {
    return type(commandId, text, false) == GuardedInput.WRITTEN;
  }

  @Override
  public boolean hasDraft(String commandId) {
    return registry.hasDraft(commandId);
  }

  @Override
  public GuardedInput sendKeystrokesUnlessDraft(String commandId, String text) {
    return type(commandId, text, true);
  }

  /**
   * Types one turn: its newlines become a literal "\n", so it stays one turn, and it is written in
   * {@link TerminalTurns#CHUNK_CHARS} pieces, then a lone Enter (TerminalTurns). Every write after
   * the first waits, beyond its fixed pause, until the terminal produced output after the write
   * before it ({@link #consumed}): a TUI whose event loop stalls does not read, and everything
   * written meanwhile reaches it as one read — a paste, whose carriage return is a newline in the
   * input line rather than a submit (qits-2840). {@code guarded}: the first chunk goes through the
   * draft check; the rest of the turn follows it regardless, as the turn is begun.
   */
  private GuardedInput type(String commandId, String text, boolean guarded) {
    List<byte[]> chunks = TerminalTurns.chunks(text);
    for (int i = 0; i < chunks.size(); i++) {
      byte[] chunk = chunks.get(i);
      if (i > 0 && !pause(TerminalTurns.CHUNK_PAUSE)) {
        return GuardedInput.NOT_RUNNING;
      }
      long mark = registry.outputMark(commandId);
      if (i == 0 && guarded) {
        GuardedInput typed = registry.inputUnlessDraft(commandId, chunk);
        if (typed != GuardedInput.WRITTEN) {
          return typed;
        }
      } else if (!registry.input(commandId, chunk)) {
        return GuardedInput.NOT_RUNNING;
      }
      if (chunk.length > 0 && !consumed(commandId, mark)) {
        return GuardedInput.NOT_RUNNING;
      }
    }
    return submit(commandId) ? GuardedInput.WRITTEN : GuardedInput.NOT_RUNNING;
  }

  /**
   * Waits up to {@link TerminalTurns#CONSUME_TIMEOUT} for output after {@code mark}: the TUI's render
   * of the write, the sign that it read it. On timeout the turn goes on anyway — a TUI that renders
   * nothing must not hold a turn forever — and the worst case is today's: the next write may merge.
   * False only when the session is gone.
   */
  private boolean consumed(String commandId, long mark) {
    if (registry.awaitOutput(commandId, mark, TerminalTurns.CONSUME_TIMEOUT)) {
      return true;
    }
    return !Thread.currentThread().isInterrupted() && registry.isRunning(commandId);
  }

  /**
   * The Enter after a typed turn, {@link TerminalTurns#SUBMIT_PAUSE} after the text was consumed.
   * Read together with the text, a TUI takes it as part of a paste and leaves the turn in the input
   * line. False when the session ended in between.
   */
  private boolean submit(String commandId) {
    return pause(TerminalTurns.SUBMIT_PAUSE) && registry.input(commandId, TerminalTurns.enter());
  }

  /** A fixed pause between two writes of the same turn. False if interrupted. */
  private static boolean pause(java.time.Duration pause) {
    try {
      Thread.sleep(pause);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @Override
  public void reportAgentSession(String commandId, String sessionId, String transcriptPath) {
    commands.reportAgentSession(commandId, sessionId, transcriptPath);
  }

  @Override
  public boolean ownsSession(String sessionId) {
    return store.ownsSession(sessionId);
  }

  @Override
  public Optional<String> agentTypeForSession(String sessionId) {
    return store.agentTypeForSession(sessionId);
  }
}
