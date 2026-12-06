package dev.mcdevloop.example;

import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;

public final class ExampleGameTests implements FabricGameTest {
    @GameTest(template = EMPTY_STRUCTURE)
    public void greetingIsNotEmpty(GameTestHelper helper) {
        helper.assertTrue(!Greeting.message().isEmpty(), "Greeting 不能为空");
        helper.succeed();
    }

    @GameTest(template = EMPTY_STRUCTURE)
    public void canPlaceBlock(GameTestHelper helper) {
        BlockPos pos = new BlockPos(0, 1, 0);
        helper.setBlock(pos, Blocks.DIAMOND_BLOCK);
        helper.assertBlockPresent(Blocks.DIAMOND_BLOCK, pos);
        helper.succeed();
    }
}
