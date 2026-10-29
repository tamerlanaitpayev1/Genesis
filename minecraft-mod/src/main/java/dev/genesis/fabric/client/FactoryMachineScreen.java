package dev.genesis.fabric.client;

import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.ResearchCatalog;
import dev.genesis.core.factory.power.VoltageRules;
import dev.genesis.fabric.factory.FactoryChestRoles;
import dev.genesis.fabric.factory.FactoryMachineScreenHandler;
import dev.genesis.fabric.factory.FactoryNodeState;
import net.fabricmc.api.EnvType;
import net.fabricmc.api.Environment;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.ingame.HandledScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Compact procedural panel: no texture atlas, inventory polling, background ticker or client state mutation. */
@Environment(EnvType.CLIENT)
public final class FactoryMachineScreen extends HandledScreen<FactoryMachineScreenHandler> {
    private static final int PAPER = 0xff17252b, EDGE = 0xff3c5960, TEXT = 0xffe3eeea, MUTED = 0xffa5bbb9;
    private static final int PAGE_SIZE = 7;
    private final List<ButtonWidget> widgets = new ArrayList<>();
    private final Map<ButtonWidget, String> entries = new LinkedHashMap<>();
    private ButtonWidget choose, clearSelection;
    private boolean selecting, voltageItems;
    private String buttonKind = "";
    private int page;

    public FactoryMachineScreen(FactoryMachineScreenHandler handler, PlayerInventory inventory, Text title) {
        super(handler, inventory, title); backgroundWidth = FactoryMachineScreenHandler.WIDTH; backgroundHeight = FactoryMachineScreenHandler.HEIGHT;
    }
    @Override protected void init() { super.init(); buildButtons(); }
    private Text tr(String key, Object... values) { return Text.translatable("gui.genesis.machine." + key, values); }
    private ButtonWidget button(int left, int top, int width, Text label, Runnable action) {
        var button = ButtonWidget.builder(label, ignored -> action.run()).dimensions(x + left, y + top, width, 20).build();
        widgets.add(button); addDrawableChild(button); return button;
    }
    private void buildButtons() {
        clearChildren(); widgets.clear(); entries.clear();
        buttonKind = handler.kind();
        handler.setMachineSlotsVisible(!voltageDevice() || voltageItems);
        if (voltageDevice()) {
            selecting = false;
            button(194, 144, 108, tr(voltageItems ? "voltage.network" : "voltage.items"), () -> {
                voltageItems = !voltageItems;
                // A mode change must not leave a drag target or keyboard focus on a hidden device slot.
                cursorDragSlots.clear(); cursorDragging = false; focusedSlot = null;
                buildButtons();
            });
            return;
        }
        if (!selecting) { choose = button(194, 130, 108, tr("choose"), () -> { selecting = true; page = 0; buildButtons(); }); return; }
        var choices = handler.choices(); int pages = Math.max(1, (choices.size() + PAGE_SIZE - 1) / PAGE_SIZE); page = Math.min(page, pages - 1);
        for (int i = 0; i < PAGE_SIZE && page * PAGE_SIZE + i < choices.size(); i++) {
            String id = choices.get(page * PAGE_SIZE + i);
            var entry = button(8, 30 + i * 24, 294, shortText(choiceName(id), 269), () -> select(id)); entries.put(entry, id);
        }
        var previous = button(8, 204, 28, Text.literal("<"), () -> { page--; buildButtons(); }); previous.active = page > 0;
        button(42, 204, 90, tr("back"), () -> { selecting = false; buildButtons(); });
        clearSelection = button(138, 204, 130, tr("clear"), () -> { send(FactoryMachineScreenHandler.CLEAR); selecting = false; buildButtons(); }); clearSelection.active = handler.editable();
        var next = button(274, 204, 28, Text.literal(">"), () -> { page++; buildButtons(); }); next.active = page + 1 < pages;
    }
    private void send(int button) { if (client != null && client.interactionManager != null) client.interactionManager.clickButton(handler.syncId, button); }
    private void select(String id) { if (handler.editable() && handler.selectable(id)) { send(FactoryMachineScreenHandler.buttonFor(id)); selecting = false; buildButtons(); } }
    private Text shortText(Text value, int width) { String full = value.getString(); return Text.literal(textRenderer.getWidth(full) <= width ? full : textRenderer.trimToWidth(full, width - 10) + "…"); }
    private void text(DrawContext context, Text value, int left, int top, int color, int width) { context.drawText(textRenderer, shortText(value, width), left, top, color, false); }
    private void panel(DrawContext context) {
        context.fill(x, y, x + backgroundWidth, y + backgroundHeight, EDGE);
        context.fill(x + 1, y + 1, x + backgroundWidth - 1, y + backgroundHeight - 1, PAPER);
        context.fill(x + 1, y + 1, x + backgroundWidth - 1, y + 24, 0xff223a40);
    }
    private boolean voltageDevice() {
        return handler.kind().equals("mv_cable") || handler.kind().equals("hv_cable") || VoltageRules.isTransformer(handler.kind());
    }
    private boolean voltageNetworkView() { return voltageDevice() && !voltageItems; }
    private Text voltageTier(VoltageRules.Tier tier) {
        return tr("voltage.tier." + tier.name().toLowerCase(java.util.Locale.ROOT), tier.volts());
    }
    private int voltageColor(VoltageRules.Tier tier) {
        return switch (tier) { case LOW -> 0xff86d99f; case MEDIUM -> 0xff73d7e5; case HIGH -> 0xffc1a0ee; };
    }
    private void playerSlots(DrawContext context) {
        for (int row = 0; row < 3; row++) for (int column = 0; column < 9; column++) slot(context, x + 7 + column * 18, y + 143 + row * 18, EDGE);
        for (int column = 0; column < 9; column++) slot(context, x + 7 + column * 18, y + 203, EDGE);
    }
    @Override protected void drawBackground(DrawContext context, float delta, int mouseX, int mouseY) {
        panel(context);
        if (voltageDevice()) {
            if (voltageItems) for (int group = 0; group < 3; group++) for (int cell = 0; cell < 9; cell++)
                slot(context, x + 7 + group * 60 + cell % 3 * 18, y + 43 + cell / 3 * 18, EDGE);
            else if (VoltageRules.isTransformer(handler.kind()))
                bar(context, 8, 84, 294, handler.energy(), FactoryNodeState.ENERGY_CAPACITY, 0xffd5b969);
            playerSlots(context);
            context.fill(x + 186, y + 133, x + 187, y + 224, EDGE);
            return;
        }
        for (int row = 0; row < 3; row++) {
            int color = row == 0 ? 0xff456c79 : row == 1 ? 0xff4f7763 : 0xff8a754e;
            for (int cell = 0; cell < 9; cell++) slot(context, x + 7 + row * 60 + cell % 3 * 18, y + 43 + cell / 3 * 18, color);
        }
        playerSlots(context);
        context.fill(x + 186, y + 30, x + 187, y + 224, EDGE);
        bar(context, 194, 46, 108, handler.energy(), FactoryNodeState.ENERGY_CAPACITY, 0xffd5b969);
        bar(context, 194, 84, 108, handler.totalFluid(), FactoryNodeState.FLUID_CAPACITY, 0xff60b4c1);
        if (handler.kind().equals("lab") && handler.totalScience() > 0) bar(context, 8, 124, 162, handler.paidScience(), handler.totalScience(), 0xffa38ed5);
    }
    private void slot(DrawContext context, int left, int top, int edge) { context.fill(left, top, left + 18, top + 18, edge); context.fill(left + 1, top + 1, left + 17, top + 17, 0xff101d23); }
    private void bar(DrawContext context, int left, int top, int width, int value, int maximum, int color) {
        context.fill(x + left, y + top, x + left + width, y + top + 6, 0xff0d191e);
        int fill = (int) Math.min(width, (long) Math.max(0, value) * width / Math.max(1, maximum));
        if (fill > 0) context.fill(x + left, y + top, x + left + fill, y + top + 6, color);
    }
    @Override protected void drawForeground(DrawContext context, int mouseX, int mouseY) {
        text(context, title, 8, 9, TEXT, 294);
        if (voltageDevice()) { drawVoltageForeground(context); return; }
        boolean storage = FactoryChestRoles.CHESTS.contains(handler.kind()) || handler.kind().equals("train_station");
        text(context, tr(storage ? "storage" : handler.kind().equals("lab") ? "science" : handler.kind().contains("inserter") || handler.kind().equals("roboport") ? "cargo" : "input"), 8, 32, MUTED, 54);
        text(context, tr(storage ? "storage" : "output"), 68, 32, MUTED, 54); text(context, tr(storage ? "storage" : "aux"), 128, 32, MUTED, 54);
        text(context, tr("energy"), 194, 33, MUTED, 108); text(context, Text.literal(handler.energy() + " / 128000"), 194, 56, TEXT, 108);
        text(context, tr("fluids"), 194, 71, MUTED, 108); text(context, Text.literal(handler.totalFluid() + " / 16000"), 194, 94, TEXT, 108);
        text(context, handler.heat() > 0 ? tr("heat", handler.heat()) : tr("damage", handler.damage()), 194, 110, MUTED, 108);
        text(context, tr("status." + handler.reason()), 8, 105, handler.editable() ? TEXT : 0xffe0a487, 170);
        Text work = handler.kind().equals("lab") && handler.totalScience() > 0 ? tr("paid", handler.paidScience(), handler.totalScience())
                : handler.remainingTicks() > 0 ? tr("remaining", (handler.remainingTicks() + 19) / 20) : tr(handler.working() ? "queued" : "idle");
        text(context, work, 8, 116, MUTED, 170); text(context, playerInventoryTitle, 8, 133, MUTED, 174);
        text(context, tr("selected"), 194, 158, MUTED, 108); text(context, choiceName(handler.selection()), 194, 170, TEXT, 108);
        context.drawTextWrapped(textRenderer, tr(handler.choices().isEmpty() ? "guide_hint" : handler.kind().equals("lab") ? "lab_hint" : "recipe_hint"), 194, 187, 108, MUTED);
    }
    private void drawVoltageForeground(DrawContext context) {
        var converter = VoltageRules.converter(handler.kind()).orElse(null);
        if (voltageItems) {
            text(context, tr("voltage.device_items"), 8, 32, MUTED, 174);
            context.drawTextWrapped(textRenderer, tr("voltage.no_recipe"), 194, 32, 108, MUTED);
        } else if (converter != null) {
            context.drawTextWrapped(textRenderer, tr("voltage.input", voltageTier(converter.input())), 8, 30, 143, voltageColor(converter.input()));
            context.drawTextWrapped(textRenderer, tr("voltage.output", voltageTier(converter.output())), 159, 30, 143, voltageColor(converter.output()));
            context.drawTextWrapped(textRenderer, tr("voltage.conversion", converter.inputEnergy(), converter.outputEnergy(), converter.ticks()), 8, 51, 294, MUTED);
            text(context, tr("voltage.buffer", handler.energy(), FactoryNodeState.ENERGY_CAPACITY), 8, 72, TEXT, 294);
        } else {
            var tier = VoltageRules.conductorTier(handler.kind());
            text(context, tr("voltage.cable_class", voltageTier(tier)), 8, 32, voltageColor(tier), 294);
            context.drawTextWrapped(textRenderer, tr("voltage.cable_faces"), 8, 50, 294, MUTED);
        }
        // Status gets the whole panel width; no ellipsis can hide why power is blocked.
        context.drawTextWrapped(textRenderer, tr("status." + handler.reason()), 8, voltageItems ? 103 : 94, 294, handler.editable() ? TEXT : 0xffe0a487);
        text(context, playerInventoryTitle, 8, 133, MUTED, 174);
        context.drawTextWrapped(textRenderer, tr(voltageItems ? "voltage.items_hint" : "voltage.network_hint"), 194, 172, 108, MUTED);
    }
    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        // Kind telemetry may arrive after init() in a real multiplayer menu.
        if (!buttonKind.equals(handler.kind())) { selecting = false; voltageItems = false; focusedSlot = null; cursorDragSlots.clear(); cursorDragging = false; buildButtons(); }
        if (selecting) {
            context.fill(0, 0, width, height, 0x99000000); panel(context);
            text(context, tr(handler.kind().equals("lab") ? "research_list" : "recipe_list"), x + 8, y + 9, TEXT, 252);
            text(context, Text.literal((page + 1) + "/" + Math.max(1, (handler.choices().size() + PAGE_SIZE - 1) / PAGE_SIZE)), x + 269, y + 9, MUTED, 34);
            entries.forEach((button, id) -> button.active = handler.editable() && handler.selectable(id));
            clearSelection.active = handler.editable();
            for (var widget : widgets) widget.render(context, mouseX, mouseY, delta);
            for (var entry : entries.entrySet()) if (entry.getKey().isMouseOver(mouseX, mouseY)) context.drawTooltip(textRenderer, tooltip(entry.getValue()), mouseX, mouseY);
            return;
        }
        if (!voltageDevice()) { choose.active = handler.editable() && !handler.choices().isEmpty(); choose.setMessage(tr(handler.kind().equals("lab") ? "choose_research" : "choose")); }
        super.render(context, mouseX, mouseY, delta); drawMouseoverTooltip(context, mouseX, mouseY);
        if (voltageDevice()) return;
        if (inside(mouseX, mouseY, 194, 70, 108, 33)) {
            var lines = new ArrayList<Text>(); lines.add(tr("fluids"));
            for (int i = 0; i < FactoryMachineScreenHandler.FLUIDS.size(); i++) if (handler.fluid(i) > 0) lines.add(tr("amount", fluidName("genesis:" + FactoryMachineScreenHandler.FLUIDS.get(i)), handler.fluid(i)));
            if (lines.size() == 1) lines.add(tr("empty")); context.drawTooltip(textRenderer, lines, mouseX, mouseY);
        } else if (inside(mouseX, mouseY, 8, 103, 170, 20)) context.drawTooltip(textRenderer, tr("status." + handler.reason()), mouseX, mouseY);
        else if (inside(mouseX, mouseY, 194, 156, 108, 27) && !handler.selection().isEmpty()) context.drawTooltip(textRenderer, tooltip(handler.selection()), mouseX, mouseY);
        else if (inside(mouseX, mouseY, 128, 30, 54, 12)) context.drawTooltip(textRenderer, tr("aux_hint"), mouseX, mouseY);
    }
    private boolean inside(int mouseX, int mouseY, int left, int top, int width, int height) { return mouseX >= x + left && mouseX < x + left + width && mouseY >= y + top && mouseY < y + top + height; }
    @Override public boolean mouseClicked(double mouseX, double mouseY, int button) {
        if (!selecting) return super.mouseClicked(mouseX, mouseY, button);
        for (var widget : List.copyOf(widgets)) if (widget.mouseClicked(mouseX, mouseY, button)) return true;
        return true; // Never click the machine's hidden slots through the selection panel.
    }
    @Override public boolean keyPressed(int key, int scanCode, int modifiers) {
        if (selecting) {
            if (key == 256) { selecting = false; buildButtons(); return true; }
            if (key == 258) {
                int current = -1; for (int i = 0; i < widgets.size(); i++) if (widgets.get(i).isFocused()) current = i;
                int step = (modifiers & 1) != 0 ? -1 : 1;
                for (int i = 1; i <= widgets.size(); i++) {
                    int index = Math.floorMod(current + i * step, widgets.size()); var next = widgets.get(index);
                    if (next.active) { widgets.forEach(button -> button.setFocused(false)); next.setFocused(true); setFocused(next); break; }
                }
                return true;
            }
            if (key == 257 || key == 32) {
                for (var widget : List.copyOf(widgets)) if (widget.isFocused() && widget.active) { widget.onPress(); break; }
            } else if (key == 266 && page > 0) { page--; buildButtons(); }
            else if (key == 267 && (page + 1) * PAGE_SIZE < handler.choices().size()) { page++; buildButtons(); }
            return true; // Hotbar/drop keys must not act on the previous, now hidden focusedSlot.
        }
        return super.keyPressed(key, scanCode, modifiers);
    }
    @Override public boolean mouseReleased(double mouseX, double mouseY, int button) {
        return selecting || super.mouseReleased(mouseX, mouseY, button);
    }
    @Override public boolean mouseDragged(double mouseX, double mouseY, int button, double deltaX, double deltaY) {
        return selecting || super.mouseDragged(mouseX, mouseY, button, deltaX, deltaY);
    }
    @Override protected void onMouseClick(Slot slot, int slotId, int button, SlotActionType action) {
        // Shift transfer and double-click collection can visit slots the player cannot see.
        // Hidden slots are also excluded by vanilla isEnabled() from drawing, hover and drag targets.
        if (voltageNetworkView() && ((slotId >= 0 && slotId < 27) || (slot != null && slot.id >= 0 && slot.id < 27)
                || action == SlotActionType.QUICK_MOVE || action == SlotActionType.PICKUP_ALL)) return;
        super.onMouseClick(slot, slotId, button, action);
    }
    private Text itemName(String id) { return Registries.ITEM.get(Identifier.of(id)).getName(); }
    private Text fluidName(String id) { return tr("fluid." + Identifier.of(id).getPath()); }
    private Text technologyName(String id) { return Text.translatable("gui.genesis.technology." + Identifier.of(id).getPath()); }
    private Text choiceName(String id) {
        if (id.isEmpty()) return tr("none");
        if (ResearchCatalog.technology(id).isPresent()) return technologyName(id);
        var recipe = FactoryCatalog.recipe(id).orElse(null); if (recipe == null) return tr("none");
        String label = "recipe.genesis." + Identifier.of(id).getPath();
        if (net.minecraft.client.resource.language.I18n.hasTranslation(label)) return Text.translatable(label);
        if (!recipe.outputs().isEmpty()) { var output = recipe.outputs().entrySet().iterator().next(); return tr("amount", itemName(output.getKey()), output.getValue()); }
        var output = recipe.fluidOutputs().entrySet().iterator().next(); return tr("amount", fluidName(output.getKey()), output.getValue());
    }
    private List<Text> tooltip(String id) {
        var lines = new ArrayList<Text>(); lines.add(choiceName(id));
        var technology = ResearchCatalog.technology(id).orElse(null);
        if (technology != null) {
            technology.scienceCost().forEach((item, count) -> lines.add(tr("cost_item", itemName(item), count)));
            lines.add(tr("research_energy"));
            for (String prerequisite : technology.prerequisites()) lines.add(tr("requires", technologyName(prerequisite)));
            if (handler.unlocked(id)) lines.add(tr("researched")); else if (!handler.selectable(id)) lines.add(tr("locked"));
            return lines;
        }
        var recipe = FactoryCatalog.recipe(id).orElse(null); if (recipe == null) return lines;
        recipe.inputs().forEach((item, count) -> lines.add(tr("cost_item", itemName(item), count)));
        recipe.fluidInputs().forEach((fluid, count) -> lines.add(tr("cost_item", fluidName(fluid), count)));
        recipe.outputs().forEach((item, count) -> lines.add(tr("result_item", itemName(item), count)));
        recipe.fluidOutputs().forEach((fluid, count) -> lines.add(tr("result_item", fluidName(fluid), count)));
        lines.add(tr("cost_energy", recipe.energy(), (recipe.ticks() + 19) / 20));
        if (recipe.requiredTechnology() != null) lines.add(tr("requires", technologyName(recipe.requiredTechnology())));
        if (!handler.selectable(id)) lines.add(tr("locked")); return lines;
    }
}
