package t24if;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Reads consumer.properties. Any key can be overridden by an environment variable named
 * T24IF_ + key in upper case with '.' replaced by '_' (e.g. db.password -> T24IF_DB_PASSWORD).
 * Use that for passwords so they never sit in a file.
 */
final class Config {
    private final Properties p = new Properties();

    static Config load(String file) throws IOException {
        Config c = new Config();
        try (InputStream in = Files.newInputStream(Paths.get(file))) {
            c.p.load(in);
        }
        return c;
    }

    static Config empty() { return new Config(); }

    String get(String key, String def) {
        String env = System.getenv("T24IF_" + key.toUpperCase().replace('.', '_'));
        if (env != null && !env.isEmpty()) return env;
        String v = p.getProperty(key);
        return (v == null || v.trim().isEmpty()) ? def : v.trim();
    }

    String require(String key) {
        String v = get(key, null);
        if (v == null) throw new IllegalStateException("Missing required setting: " + key);
        return v;
    }

    int getInt(String key, int def) {
        String v = get(key, String.valueOf(def));
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Setting " + key + " must be a whole number, not '" + v + "'");
        }
    }

    /** Sets a value in memory only (unit tests: AdapterTest). An environment variable for the key still wins, as for the file. */
    Config set(String key, String value) {
        p.setProperty(key, value);
        return this;
    }

    boolean getBool(String key, boolean def) {
        return Boolean.parseBoolean(get(key, String.valueOf(def)));
    }

    List<String> getList(String key) {
        List<String> out = new ArrayList<>();
        String v = get(key, "");
        for (String s : v.split(",")) if (!s.trim().isEmpty()) out.add(s.trim());
        return out;
    }
}
