package t24if;

import java.io.File;
import java.util.logging.*;

/** Tiny logging setup: console + rotating file (logs/t24-if-consumer.N.log), one line per record. */
final class Log {
    static final Logger L = Logger.getLogger("t24if");

    static void init(Config cfg) {
        L.setUseParentHandlers(false);
        for (Handler h : L.getHandlers()) L.removeHandler(h);
        Formatter f = new Formatter() {
            @Override public String format(LogRecord r) {
                String t = String.format("%1$tF %1$tT.%1$tL", r.getMillis());
                StringBuilder sb = new StringBuilder();
                sb.append(t).append(' ').append(String.format("%-7s", r.getLevel().getName()))
                  .append(" [").append(Thread.currentThread().getName()).append("] ")
                  .append(formatMessage(r)).append('\n');
                if (r.getThrown() != null) {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    r.getThrown().printStackTrace(new java.io.PrintWriter(sw));
                    sb.append(sw);
                }
                return sb.toString();
            }
        };
        Level lvl = Level.parse(cfg.get("log.level", "INFO"));
        ConsoleHandler ch = new ConsoleHandler();
        ch.setFormatter(f); ch.setLevel(lvl);
        L.addHandler(ch);
        try {
            String dir = cfg.get("log.dir", "logs");
            new File(dir).mkdirs();
            FileHandler fh = new FileHandler(dir + "/t24-if-consumer.%g.log", 10_000_000, 10, true);
            fh.setFormatter(f); fh.setLevel(lvl);
            L.addHandler(fh);
        } catch (Exception e) {
            System.err.println("Cannot open log file, console only: " + e);
        }
        L.setLevel(lvl);
    }

    private Log() {}
}
