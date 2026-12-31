package ch.so.agi.filegdb.jdbc;

import static ch.so.agi.filegdb.jdbc.DriverTest.*;
import static org.junit.jupiter.api.Assertions.*;

import com.sun.jdi.Bootstrap;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.EventRequest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** Stop the actual JDBC writer between directory moves, without production fault hooks. */
final class CommitInterruptionTest {
  @TempDir Path tmp;

  public static class Writer {
    public static void main(String[] args) throws Exception {
      var options = new Properties();
      options.setProperty("integrityMode", args[1]);
      try (var c = DriverManager.getConnection("jdbc:filegdb:" + args[0], options);
          var s = c.createStatement()) {
        c.setAutoCommit(false);
        if (s.executeUpdate("update sample_row set label='next'") != 1) throw new AssertionError();
        c.commit();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"managed", "strict"})
  void recoveryAfterProcessDeathDuringSwap(String mode) throws Exception {
    for (String point : List.of("assembled", "prepared", "between", "installed", "committed")) {
      Path target = tmp.resolve(point + ".gdb");
      TransactionTest.create(target, "old");
      String prefix = "." + target.getFileName() + ".filegdb4j-";
      Path backup = tmp.resolve(prefix + "backup.gdb");
      Path work = tmp.resolve(prefix + "work.gdb");
      Path journal = tmp.resolve(prefix + "journal");
      interrupt(target, backup, journal, point, mode);
      assertEquals(!point.equals("assembled"), Files.exists(journal), point);
      try (var c = connect(target, false);
          var s = c.createStatement()) {
        assertEquals(
            List.of(point.equals("committed") ? "next" : "old"),
            select(s, "select label from sample_row"),
            point);
        assertEquals(1, s.executeUpdate("update sample_row set label='retry'"));
      }
      for (Path p : List.of(work, journal, backup)) assertFalse(Files.exists(p), p.toString());
      try (var c = connect(target, false);
          var s = c.createStatement()) {
        assertEquals(List.of("retry"), select(s, "select label from sample_row"));
      }
    }
  }

  private static void interrupt(Path target, Path backup, Path journal, String point, String mode)
      throws Exception {
    var connector = Bootstrap.virtualMachineManager().defaultConnector();
    var args = connector.defaultArguments();
    args.get("main").setValue(Writer.class.getName() + " \"" + target + "\" " + mode);
    args.get("options")
        .setValue("-Xmx96m -cp \"" + System.getProperty("filegdb.child.classpath") + "\"");
    var vm = connector.launch(args);
    var process = vm.process();
    try {
      var request = vm.eventRequestManager().createClassPrepareRequest();
      request.addClassFilter("ch.so.agi.filegdb.FileGdbEditSession");
      request.setSuspendPolicy(EventRequest.SUSPEND_ALL);
      request.enable();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
      while (System.nanoTime() < deadline) {
        var events = vm.eventQueue().remove(1000);
        if (events == null) continue;
        for (var event : events) {
          if (event instanceof VMDeathEvent || event instanceof VMDisconnectEvent)
            fail(
                "Writer exited before "
                    + point
                    + ": "
                    + new String(
                        process.getErrorStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8));
          if (event instanceof ClassPrepareEvent prepared) {
            // Use line tables from the actual build. No absolute source line numbers.
            var method = prepared.referenceType().methodsByName("commit", "()V").get(0);
            for (var location : method.allLineLocations()) {
              var stop = vm.eventRequestManager().createBreakpointRequest(location);
              stop.setSuspendPolicy(EventRequest.SUSPEND_ALL);
              stop.enable();
            }
          }
          if (event instanceof BreakpointEvent
              && point.equals("assembled")
              && !Files.exists(journal)
              && Files.exists(
                  target
                      .resolveSibling("." + target.getFileName() + ".filegdb4j-work.gdb")
                      .resolve("gdb"))) {
            return;
          }
          if (event instanceof BreakpointEvent && Files.exists(journal)) {
            String current =
                Files.readString(journal).equals("COMMITTED")
                    ? "committed"
                    : !Files.exists(backup)
                        ? "prepared"
                        : Files.exists(target) ? "installed" : "between";
            if (point.equals(current)) return;
          }
        }
        events.resume();
      }
      fail("Writer never reached " + point);
    } finally {
      process.destroyForcibly();
      assertTrue(process.waitFor(20, TimeUnit.SECONDS));
    }
  }
}
