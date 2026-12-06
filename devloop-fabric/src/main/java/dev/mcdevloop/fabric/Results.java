package dev.mcdevloop.fabric;

import java.util.LinkedHashMap;
import java.util.Map;

final class Results {
    private Results() {}

    static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }

    static Map<String, Object> error(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }

    static Map<String, Object> error(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return error(c.getClass().getSimpleName() + ": " + c.getMessage());
    }
}
