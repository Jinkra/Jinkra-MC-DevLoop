package dev.mcdevloop.example;

/** 修改这里的返回值，然后执行 devloop reload，/example 的输出会立即变化。 */
public final class Greeting {
    private Greeting() {}

    public static String message() {
        return "Hello from DevLoop v1";
    }

    public static int number() {
        return 1;
    }
}
