package dev.mcdevloop.example;

import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.gametest.GameTestHolder;

/** Forge 把模板解析为 "<holder>.<template>"（minecraft 命名空间）：data/minecraft/structure/example.empty.nbt */
@GameTestHolder("example")
public final class ExampleGameTests {
    @GameTest(template = "empty")
    public static void greetingIsNotEmpty(GameTestHelper helper) {
        helper.assertTrue(!Greeting.message().isEmpty(), "Greeting 不能为空");
        helper.succeed();
    }

    @GameTest(template = "empty")
    public static void canPlaceBlock(GameTestHelper helper) {
        BlockPos pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, Blocks.DIAMOND_BLOCK);
        helper.assertBlockPresent(Blocks.DIAMOND_BLOCK, pos);
        helper.succeed();
    }
}
