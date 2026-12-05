package eu.wohlben.qits.agentsdaemon;

import io.quarkus.runtime.Quarkus;
import io.quarkus.runtime.QuarkusApplication;
import io.quarkus.runtime.annotations.QuarkusMain;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

/** The container's entrypoint: start the daemon, then live until the container stops. */
@QuarkusMain
public class Main {

  private static final Logger LOG = Logger.getLogger(Main.class);

  public static void main(String... args) {
    Quarkus.run(DaemonApplication.class, args);
  }

  public static class DaemonApplication implements QuarkusApplication {

    @Inject AgentDaemon daemon;

    @Override
    public int run(String... args) {
      // A throwable no thread catches is logged, never lost with the thread (qits-3204).
      Thread.setDefaultUncaughtExceptionHandler(
          (thread, e) -> LOG.errorf(e, "Uncaught on thread %s; the daemon goes on", thread.getName()));
      daemon.start();
      // The daemon's only way out: it returns once the process was asked to stop. Nothing in it
      // asks: a session that ends is relaunched by the keeper, never the daemon's end.
      Quarkus.waitForExit();
      LOG.infof("qits-agents-daemon ending: %s", AgentDaemon.STOP_REASON);
      return 0;
    }
  }
}
