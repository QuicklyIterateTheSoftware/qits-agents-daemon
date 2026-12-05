package eu.wohlben.qits.agentsdaemon;

/**
 * What a session's exit code says about how it ended, for the keeper's log line (qits-3204). Every
 * one of these ends only the session: the keeper relaunches it in place, and none of them is the
 * daemon's own end.
 */
final class SessionEnd {

  private SessionEnd() {}

  /** {@code code} as a reader of the log needs it; -1 is an exit the harness did not report. */
  static String describe(int code) {
    if (code < 0) {
      return "its exit code is unknown";
    }
    if (code == 0) {
      return "it ended by itself, cleanly (an /exit, or the harness restarting it)";
    }
    if (code > 128 && code < 128 + 65) {
      int signal = code - 128;
      return "it was killed by " + signalName(signal);
    }
    return "it ended by itself with an error";
  }

  private static String signalName(int signal) {
    return switch (signal) {
      case 1 -> "SIGHUP";
      case 2 -> "SIGINT";
      case 6 -> "SIGABRT";
      case 9 -> "SIGKILL: an OOM kill or a kill -9";
      case 11 -> "SIGSEGV";
      case 15 -> "SIGTERM";
      default -> "signal " + signal;
    };
  }
}
