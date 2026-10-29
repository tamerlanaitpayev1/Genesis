package dev.genesis.fabric.uismoke;

import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.equipment.ElectricToolData;
import dev.genesis.fabric.factory.equipment.ElectricToolItem;
import dev.genesis.fabric.industry.IndustryContent;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;

import java.util.ArrayList;
import java.util.List;

/** Development-only gallery: production models and the native item renderer, not a mock image. */
public final class ModelGalleryScreen extends Screen {
    private static final int PER_PAGE = 64;
    private record Entry(String id, ItemStack stack) { }
    private final List<Entry> entries;
    private final int page;

    public ModelGalleryScreen(int page) {
        super(Text.literal("Genesis native models - FIXTURE / NO WORLD"));
        entries = entries(); this.page = page;
        if (page < 0 || page >= (entries.size() + PER_PAGE - 1) / PER_PAGE) throw new IllegalArgumentException("Unknown model gallery page");
    }
    public static int pageCount() { return (entries().size() + PER_PAGE - 1) / PER_PAGE; }
    public int totalEntries() { return entries.size(); }
    public List<String> displayedModels() { return visible().stream().map(Entry::id).toList(); }
    private List<Entry> visible() { return entries.subList(page * PER_PAGE, Math.min(entries.size(), (page + 1) * PER_PAGE)); }
    private static List<Entry> entries() {
        var result = new ArrayList<Entry>();
        FactoryContent.NODES.forEach((name, block) -> result.add(new Entry("genesis:" + name, new ItemStack(block))));
        // Factory nodes are automatic; these six non-factory resources need explicit native rendering too.
        for (var item : List.of(IndustryContent.TIN_ORE.asItem(), IndustryContent.DEEPSLATE_TIN_ORE.asItem(),
                IndustryContent.LEAD_ORE.asItem(), IndustryContent.DEEPSLATE_LEAD_ORE.asItem(), IndustryContent.RAW_TIN, IndustryContent.RAW_LEAD))
            result.add(new Entry(Registries.ITEM.getId(item).toString(), new ItemStack(item)));
        FactoryContent.ITEMS.forEach((name, item) -> {
            if (item instanceof ElectricToolItem) for (int charge : new int[]{0, ElectricToolData.CAPACITY}) {
                var stack = new ItemStack(item); ElectricToolData.charge(stack, charge);
                result.add(new Entry("genesis:" + name + " [synthetic charge=" + charge + "]", stack));
            }
        });
        return List.copyOf(result);
    }
    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(0, 0, width, height, 0xff101b24);
        context.drawCenteredTextWithShadow(textRenderer, Text.literal("Genesis models " + entries.size() + " - "
                + (page + 1) + "/" + ((entries.size() + PER_PAGE - 1) / PER_PAGE) + " - FIXTURE / NO WORLD"), width / 2, 17, 0xffe6be72);
        int cellWidth = width / 8, cellHeight = (height - 38) / 8, index = 0;
        for (var entry : visible()) {
            int column = index % 8, row = index / 8;
            int x = column * cellWidth, y = 36 + row * cellHeight;
            context.fill(x + 2, y + 2, x + cellWidth - 2, y + cellHeight - 2, 0xff1b2c39);
            context.getMatrices().push();
            context.getMatrices().translate(x + cellWidth / 2f - 16, y + 3, 0);
            context.getMatrices().scale(2, 2, 2);
            context.drawItem(entry.stack(), 0, 0);
            context.drawItemInSlot(textRenderer, entry.stack(), 0, 0);
            context.getMatrices().pop();
            var label = textRenderer.wrapLines(entry.stack().getName(), cellWidth - 8);
            for (int line = 0; line < Math.min(2, label.size()); line++)
                context.drawTextWithShadow(textRenderer, label.get(line), x + 4, y + 37 + line * 10, 0xffd4e0e9);
            String detail = entry.stack().getItem() instanceof ElectricToolItem
                    ? ElectricToolData.charge(entry.stack()) + " / " + ElectricToolData.CAPACITY
                    : entry.id().replace("genesis:", "");
            context.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(detail, cellWidth - 8), x + 4, y + 58, 0xff8fa7bc);
            index++;
        }
    }
    @Override public boolean shouldPause() { return false; }
}
