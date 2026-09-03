package local.plaincraft.erdtreesapling;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.blockrenderlayer.v1.BlockRenderLayerMap;
import net.minecraft.client.renderer.RenderType;

public final class GoldenErdtreeSaplingClient implements ClientModInitializer {
    @Override
    public void onInitializeClient() {
        BlockRenderLayerMap.INSTANCE.putBlock(GoldenErdtreeSaplingMod.GOLDEN_ERDTREE_SAPLING, RenderType.cutout());
    }
}
