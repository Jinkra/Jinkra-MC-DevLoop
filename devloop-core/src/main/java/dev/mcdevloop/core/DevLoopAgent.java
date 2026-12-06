package dev.mcdevloop.core;

import java.lang.instrument.Instrumentation;
import java.util.HashMap;
import java.util.Map;

/**
 * Java agent 入口。用法：
 * <pre>-javaagent:devloop-agent.jar[=port=25599,watch=dir1;dir2,session=.devloop/session.json]</pre>
 * 也可用系统属性 -Ddevloop.port / -Ddevloop.watch / -Ddevloop.resources / -Ddevloop.session 配置。
 */
public final class DevLoopAgent {
    private DevLoopAgent() {}

    public static void premain(String args, Instrumentation inst) { boot(args, inst); }

    public static void agentmain(String args, Instrumentation inst) { boot(args, inst); }

    private static void boot(String args, Instrumentation inst) {
        Map<String, String> opts = new HashMap<>();
        for (String key : new String[] {"port", "watch", "resources", "session"}) {
            String v = System.getProperty("devloop." + key);
            if (v != null) opts.put(key, v);
        }
        if (args != null) {
            for (String kv : args.split(",")) {
                int i = kv.indexOf('=');
                if (i > 0) opts.put(kv.substring(0, i).trim(), kv.substring(i + 1).trim());
            }
        }
        try {
            DevLoop.start(inst, opts);
        } catch (Throwable t) {
            System.err.println("[DevLoop] 探针启动失败: " + t);
            t.printStackTrace();
        }
    }
}
