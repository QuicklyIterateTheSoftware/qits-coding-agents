import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A stand-in for Claude Code's input line, with the read semantics measured on 2.1.283 (qits-2840),
 * run by {@code java FakeTui.java <stallMillis> <resultFile>} on a PTY in raw mode, no echo.
 *
 * <p>Each read() is one input event, as the TUI sees it. A read that is exactly one carriage return
 * submits the input line: the line is appended to the result file as {@code SUBMIT <line>}. Any
 * other read is typed text: a carriage return inside it is a newline in the input line, as in a
 * paste, and a read of more than 800 characters is recorded as {@code PASTE <length>}. Every read is
 * rendered (echoed) once it is processed, the way a full-screen TUI redraws its input line.
 *
 * <p>{@code stallMillis}: after announcing READY, the event loop blocks that long before it reads
 * anything — the desk's stall under memory pressure, reproduced on purpose.
 */
public class FakeTui {
  public static void main(String[] args) throws Exception {
    long stall = Long.parseLong(args[0]);
    Path result = Path.of(args[1]);
    PrintStream out = new PrintStream(new java.io.FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
    FileInputStream in = new FileInputStream(FileDescriptor.in);
    out.print("READY\r\n");
    out.flush();
    Thread.sleep(stall);
    StringBuilder line = new StringBuilder();
    byte[] buffer = new byte[65536];
    int read;
    while ((read = in.read(buffer)) != -1) {
      String text = new String(buffer, 0, read, StandardCharsets.UTF_8);
      if (text.equals("\r")) {
        record(result, "SUBMIT " + line);
        line.setLength(0);
        out.print("\r\n[submitted]\r\n");
        continue;
      }
      if (text.length() > 800) {
        record(result, "PASTE " + text.length());
      }
      line.append(text.replace('\r', '\n'));
      out.print(text.replace("\r", "\r\n"));
      out.flush();
    }
  }

  private static void record(Path result, String entry) throws Exception {
    Files.writeString(
        result,
        entry.replace("\n", "\\u000a") + "\n",
        StandardCharsets.UTF_8,
        StandardOpenOption.CREATE,
        StandardOpenOption.APPEND);
  }
}
