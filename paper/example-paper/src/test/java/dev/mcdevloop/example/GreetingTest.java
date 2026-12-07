package dev.mcdevloop.example;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Paper 没有 GameTest，纯逻辑用 JUnit 测试（需要服务器环境的可引入 MockBukkit）。 */
class GreetingTest {
    @Test
    void messageIsNotEmpty() {
        assertFalse(Greeting.message().isEmpty());
    }

    @Test
    void numberIsPositive() {
        assertTrue(Greeting.number() > 0);
    }
}
