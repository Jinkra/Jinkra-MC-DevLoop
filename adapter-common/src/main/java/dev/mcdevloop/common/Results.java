package dev.mcdevloop.common;

import java.util.LinkedHashMap;
import java.util.Map;

public final class Results {
    private Results() {}

    public static Map<String, Object> ok() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", true);
        return m;
    }

    public static Map<String, Object> error(String msg) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", false);
        m.put("error", msg);
        return m;
    }

    public static Map<String, Object> error(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return error(c.getClass().getSimpleName() + ": " + c.getMessage());
    }
}
