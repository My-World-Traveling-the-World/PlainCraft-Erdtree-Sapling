package local.plaincraft.erdtreesapling;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.fabricmc.fabric.api.itemgroup.v1.ItemGroupEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.PushReaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class GoldenErdtreeSaplingMod implements ModInitializer {
    public static final String MOD_ID = "plaincraft_erdtree_sapling";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    public static final ResourceLocation SAPLING_ID = ResourceLocation.fromNamespaceAndPath(MOD_ID, "golden_erdtree_sapling");

    public static final Block GOLDEN_ERDTREE_SAPLING = new Block(
            BlockBehaviour.Properties.of()
                    .noCollission()
                    .instabreak()
                    .sound(SoundType.GRASS)
                    .pushReaction(PushReaction.DESTROY)
    );

    public static final Item GOLDEN_ERDTREE_SAPLING_ITEM = new CreativeOnlySaplingItem(
            GOLDEN_ERDTREE_SAPLING,
            new Item.Properties()
    );

    @Override
    public void onInitialize() {
        Registry.register(BuiltInRegistries.BLOCK, SAPLING_ID, GOLDEN_ERDTREE_SAPLING);
        Registry.register(BuiltInRegistries.ITEM, SAPLING_ID, GOLDEN_ERDTREE_SAPLING_ITEM);
        ErdtreeGenerationManager.initialize();

        ItemGroupEvents.modifyEntriesEvent(CreativeModeTabs.FUNCTIONAL_BLOCKS)
                .register(entries -> entries.accept(GOLDEN_ERDTREE_SAPLING_ITEM));

        UseBlockCallback.EVENT.register((player, world, hand, hitResult) -> {
            BlockPos pos = hitResult.getBlockPos();
            BlockState state = world.getBlockState(pos);
            if (!state.is(GOLDEN_ERDTREE_SAPLING) || !player.getItemInHand(hand).is(Items.BONE_MEAL)) {
                return InteractionResult.PASS;
            }

            if (!player.getAbilities().instabuild) {
                if (!world.isClientSide()) {
                    player.displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.creative_only"), true);
                }
                return InteractionResult.FAIL;
            }

            if (!player.isShiftKeyDown()) {
                if (!world.isClientSide()) {
                    player.displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.sneak_confirm"), true);
                }
                return InteractionResult.FAIL;
            }

            if (world.isClientSide()) {
                return InteractionResult.SUCCESS;
            }

            ServerLevel serverLevel = (ServerLevel) world;
            ErdtreeGenerationManager.StartResult result = ErdtreeGenerationManager.start(serverLevel, pos, player.getUUID());
            if (result == ErdtreeGenerationManager.StartResult.STARTED) {
                serverLevel.removeBlock(pos, false);
                player.displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.started"), false);
                return InteractionResult.SUCCESS;
            }
            if (result == ErdtreeGenerationManager.StartResult.ALREADY_RUNNING) {
                player.displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.already_running"), false);
            } else if (result == ErdtreeGenerationManager.StartResult.HEIGHT_TOO_LOW) {
                player.displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.height_too_low"), false);
            } else if (result == ErdtreeGenerationManager.StartResult.MULTIPLE_PACKS) {
                player.displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.multiple_packs"), false);
            } else {
                player.displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.pack_missing"), false);
            }
            serverLevel.setBlock(pos, state, Block.UPDATE_ALL);
            return InteractionResult.FAIL;
        });
    }

    private static final class CreativeOnlySaplingItem extends BlockItem {
        private CreativeOnlySaplingItem(Block block, Properties properties) {
            super(block, properties);
        }

        @Override
        public InteractionResult useOn(UseOnContext context) {
            if (context.getPlayer() == null || !context.getPlayer().getAbilities().instabuild) {
                if (context.getPlayer() != null && !context.getLevel().isClientSide()) {
                    context.getPlayer().displayClientMessage(Component.translatable("message.plaincraft_erdtree_sapling.creative_only"), true);
                }
                return InteractionResult.FAIL;
            }
            return super.useOn(context);
        }
    }
}