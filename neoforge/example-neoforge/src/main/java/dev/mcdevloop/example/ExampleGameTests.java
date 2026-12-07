package dev.mcdevloop.example;

import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/** 结构模板 example:empty 位于 data/example/structure/empty.nbt（3x3x3 空结构）。 */
@GameTestHolder("example")
@PrefixGameTestTemplate(false)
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
