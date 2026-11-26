package t24if;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

/** Opens one Oracle connection per worker thread (autocommit off). Credentials come from Config / env vars. */
final class Db {
    private final String url, user, password;

    Db(Config c) {
        this.url = c.require("db.url");
        this.user = c.require("db.user");
        String pw = c.get("db.password", null);        // never stored in files: environment variable T24IF_DB_PASSWORD
        if (pw == null) throw new IllegalStateException("Database password not set. In this cmd window run:  set \"T24IF_DB_PASSWORD=your_password\"");
        this.password = pw;
    }

    Connection open() throws SQLException {
        Properties p = new Properties();
        p.setProperty("user", user);
        p.setProperty("password", password);
        p.setProperty("oracle.net.CONNECT_TIMEOUT", "10000");
        p.setProperty("v$session.program", "t24-if-consumer");
        Connection c;
        try {
            c = DriverManager.getConnection(url, p);
        } catch (SQLException e) {
            if (String.valueOf(e.getMessage()).contains("No suitable driver"))
                throw new SQLException("Oracle JDBC driver not found on the classpath: copy ojdbc8.jar (or ojdbc11.jar) "
                        + "from your Oracle client/database home (jdbc\\lib) into the lib folder. " + e.getMessage(), e);
            throw e;
        }
        c.setAutoCommit(false);
        return c;
    }

    static void closeQuietly(Connection c) {
        if (c != null) try { c.close(); } catch (Exception ignored) { }
    }

    static void rollbackQuietly(Connection c) {
        if (c != null) try { c.rollback(); } catch (Exception ignored) { }
    }

    String describe() { return url + " as " + user; }
}
