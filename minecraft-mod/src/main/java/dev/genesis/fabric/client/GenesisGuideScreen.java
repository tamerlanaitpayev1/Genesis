package dev.genesis.fabric.client;

import com.google.gson.JsonObject;
import dev.genesis.core.factory.FactoryCatalog;
import dev.genesis.core.factory.FactoryRecipe;
import dev.genesis.fabric.live.LiveResidentAppearance;
import dev.genesis.fabric.live.ResidentNames;
import dev.genesis.fabric.ui.ColonyPanelPayloads;
import dev.genesis.fabric.ui.GenesisUiContent;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.tooltip.Tooltip;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.item.ItemStack;
import net.minecraft.registry.Registries;
import net.minecraft.text.Text;
import net.minecraft.text.OrderedText;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** In-game guide and colony dashboard. All actions go through validated server endpoints. */
public final class GenesisGuideScreen extends Screen {
    private static final int INK = 0xFFE8EDF2, MUTED = 0xFFA7B5C5, GOLD = 0xFFE6BE72, GREEN = 0xFF82CE9B;
    private static final String[] PAGES = {"start", "food", "power", "voltage", "materials", "electric_tools", "transport", "building", "engineering", "circuits", "experiment"};
    private JsonObject data = new JsonObject();
    private int left, top, panelWidth, panelHeight, bodyTop, bodyBottom, tab, page, scroll, contentHeight, ticks, latestSequence;
    private int lastActionTick = -100, messageUntil;
    private String message = "", search = "";
    private BlockPos target = BlockPos.ORIGIN;
    private boolean targetPresent, assigning;
    private final List<ButtonWidget> controls = new ArrayList<>();
    private TextFieldWidget searchBox;
    private record RecipeLine(OrderedText text, int offset, int color) {}
    private final List<RecipeLine> recipeLines = new ArrayList<>();
    private boolean recipesDirty = true;
    private int recipesHeight;

    public GenesisGuideScreen() { super(Text.translatable("genesis.guide.title")); }
    @Override protected void init() {
        recipesDirty = true;
        panelWidth = Math.min(500, width - 12); panelHeight = Math.min(330, height - 12);
        left = (width - panelWidth) / 2; top = (height - panelHeight) / 2;
        bodyTop = top + 60; bodyBottom = top + panelHeight - 66;
        if (client != null && client.crosshairTarget instanceof BlockHitResult block && block.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
            target = block.getBlockPos().toImmutable(); targetPresent = true;
        }
        controls.clear(); searchBox = null;
        button("×", left + panelWidth - 26, top + 7, 19, b -> close());
        int tabWidth = (panelWidth - 24) / 4;
        for (int i = 0; i < 4; i++) {
            final int next = i;
            var button = button(Text.translatable("genesis.guide.tab." + i), left + 12 + i * tabWidth, top + 34, tabWidth - 3,
                    b -> { tab = next; scroll = 0; assigning = false; clearAndInit(); });
            button.active = tab != i;
        }
        int row = top + panelHeight - 57, third = (panelWidth - 30) / 3;
        if (tab == 0) {
            if (assigning) {
                int[] actions = {ColonyPanelPayloads.INPUT, ColonyPanelPayloads.OUTPUT, ColonyPanelPayloads.QUARRY,
                        ColonyPanelPayloads.SAWMILL, ColonyPanelPayloads.SMELTER};
                String[] keys = {"input", "output", "quarry", "sawmill", "smelter"};
                for (int i = 0; i < actions.length; i++) {
                    int action = actions[i];
                    controls.add(button(Text.translatable("genesis.guide.button." + keys[i]), left + 12 + (i % 3) * (third + 3),
                            row + (i / 3) * 23, third, b -> request(action)));
                }
                button(Text.translatable("gui.back"), left + 12 + 2 * (third + 3), row + 23, third,
                        b -> { assigning = false; clearAndInit(); });
            } else {
                controls.add(button(Text.translatable(flag("exists") ? "genesis.guide.button.pause" : "genesis.guide.button.establish"),
                        left + 12, row, third, b -> request(flag("exists") ? ColonyPanelPayloads.PAUSE : ColonyPanelPayloads.ESTABLISH)));
                if (flag("exists")) controls.getLast().setTooltip(Tooltip.of(Text.translatable("genesis.guide.pause_world_warning")));
                else controls.getLast().setTooltip(Tooltip.of(Text.translatable("genesis.guide.found.establish_hint")));
                controls.add(button(Text.translatable(flag("exists") ? "genesis.guide.button.resume" : "genesis.guide.button.start"),
                        left + 15 + third, row, third, b -> request(flag("exists") ? ColonyPanelPayloads.RESUME : ColonyPanelPayloads.START)));
                if (!flag("exists")) controls.getLast().setTooltip(Tooltip.of(Text.translatable("genesis.guide.found.camp_hint")));
                controls.add(button(Text.translatable("genesis.guide.button.develop"), left + 18 + 2 * third, row, third,
                        b -> request(flag("developing") ? ColonyPanelPayloads.AUTONOMY : ColonyPanelPayloads.DEVELOP)));
                controls.add(button(Text.translatable("genesis.guide.button.save"), left + 12, row + 23, third, b -> request(ColonyPanelPayloads.SAVE)));
                button(Text.translatable("genesis.guide.button.bind"), left + 15 + third, row + 23, third, b -> { assigning = true; clearAndInit(); });
                button(Text.translatable("genesis.guide.button.help"), left + 18 + 2 * third, row + 23, third,
                        b -> { tab = 3; page = 0; scroll = 0; clearAndInit(); });
            }
        } else if (tab == 2) {
            searchBox = new TextFieldWidget(textRenderer, left + 13, top + 62, panelWidth - 26, 18, Text.translatable("genesis.guide.search"));
            searchBox.setMaxLength(64); searchBox.setPlaceholder(Text.translatable("genesis.guide.search"));
            searchBox.setText(search); searchBox.setChangedListener(value -> { search = value; scroll = 0; recipesDirty = true; });
            addDrawableChild(searchBox); bodyTop += 25; bodyBottom += 40;
        } else if (tab == 3) {
            bodyBottom += 20;
            button("<", left + 12, row + 23, 30, b -> { page = Math.floorMod(page - 1, PAGES.length); scroll = 0; });
            button(">", left + panelWidth - 42, row + 23, 30, b -> { page = (page + 1) % PAGES.length; scroll = 0; });
        } else bodyBottom += 40;
        if (ticks == 0) request(ColonyPanelPayloads.READ);
        updateControls();
    }
    private ButtonWidget button(String text, int x, int y, int w, ButtonWidget.PressAction action) { return button(Text.literal(text), x, y, w, action); }
    private ButtonWidget button(Text text, int x, int y, int w, ButtonWidget.PressAction action) {
        return addDrawableChild(ButtonWidget.builder(text, action).dimensions(x, y, w, 20).build());
    }
    private void request(int action) {
        if (action != ColonyPanelPayloads.READ && ticks - lastActionTick < 10) return;
        int sequence = GenesisGuideClient.request(action, target);
        if (sequence < 0) { message = "genesis.guide.error.connection"; messageUntil = ticks + 120; return; }
        latestSequence = sequence;
        if (action != ColonyPanelPayloads.READ) lastActionTick = ticks;
    }
    public void receive(int sequence, JsonObject next) {
        if (sequence != 0 && sequence < latestSequence) return;
        boolean existed = flag("exists"); data = next;
        String incoming = string("message");
        if (!incoming.isEmpty()) { message = incoming; messageUntil = ticks + 120; }
        if (existed != flag("exists") && tab == 0) clearAndInit();
        updateControls();
    }
    private void updateControls() {
        boolean allowed = flag("canControl") && flag("sameDimension") && !data.has("failure") && ticks - lastActionTick >= 10;
        for (int i = 0; i < controls.size(); i++) {
            boolean active = allowed;
            if (assigning) active &= flag("exists") && targetPresent;
            else if (i == 0) active &= flag("exists") ? !flag("paused") : targetPresent;
            else if (i == 1) active &= flag("exists") ? flag("paused") : targetPresent;
            else if (i == 2) {
                active &= flag("exists") && (!flag("developing")
                        || flag("paused") && !flag("stockFrozen") && !flag("experimentRunning"));
                controls.get(i).setMessage(Text.translatable(!flag("developing") ? "genesis.guide.button.develop"
                        : flag("autonomousDevelopment") ? "genesis.guide.button.autonomy_on" : "genesis.guide.button.autonomy_off"));
                controls.get(i).setTooltip(flag("developing") ? Tooltip.of(Text.translatable("genesis.guide.autonomy.hint")) : null);
            }
            else active &= flag("exists");
            controls.get(i).active = active;
        }
    }
    @Override public void tick() { ticks++; if (tab < 2 && ticks % 40 == 0) request(ColonyPanelPayloads.READ); updateControls(); }
    @Override public boolean shouldPause() { return false; }
    /** The panel already draws its dimmed backdrop before its text. Screen.render calls this later. */
    @Override public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) { }
    @Override public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (x >= left && x < left + panelWidth && y >= bodyTop && y < bodyBottom) {
            scroll = Math.max(0, Math.min(Math.max(0, contentHeight - (bodyBottom - bodyTop)), scroll - (int) (vertical * 24)));
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }
    @Override public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        context.fill(0, 0, width, height, 0xA0080E16);
        context.fill(left, top, left + panelWidth, top + panelHeight, 0xFF172330);
        context.fill(left, top, left + panelWidth, top + 2, GOLD);
        context.fill(left + 8, bodyTop - 2, left + panelWidth - 8, bodyBottom + 2, 0xFF0E1823);
        context.drawItem(new ItemStack(GenesisUiContent.GUIDE), left + 12, top + 10);
        context.drawTextWithShadow(textRenderer, title, left + 34, top + 10, GOLD);
        context.drawTextWithShadow(textRenderer, Text.translatable("genesis.guide.subtitle"), left + 34, top + 22, MUTED);
        context.enableScissor(left + 9, bodyTop, left + panelWidth - 9, bodyBottom);
        int origin = bodyTop + 5 - scroll;
        int end = switch (tab) {
            case 1 -> residents(context, origin);
            case 2 -> recipes(context, origin);
            case 3 -> guide(context, origin);
            default -> colony(context, origin);
        };
        contentHeight = Math.max(0, end - origin + 10);
        context.disableScissor();
        if (contentHeight > bodyBottom - bodyTop) {
            int track = bodyBottom - bodyTop;
            int thumb = Math.max(12, track * track / contentHeight);
            int offset = scroll * (track - thumb) / Math.max(1, contentHeight - track);
            context.fill(left + panelWidth - 7, bodyTop, left + panelWidth - 5, bodyBottom, 0xFF344457);
            context.fill(left + panelWidth - 7, bodyTop + offset, left + panelWidth - 5, bodyTop + offset + thumb, GOLD);
        }
        if (tab == 3) context.drawCenteredTextWithShadow(textRenderer,
                Text.literal((page + 1) + " / " + PAGES.length), left + panelWidth / 2, top + panelHeight - 28, MUTED);
        if (ticks < messageUntil) context.drawTextWithShadow(textRenderer,
                textRenderer.trimToWidth(Text.translatable(message).getString(), panelWidth - 24), left + 12, top + panelHeight - 11, GOLD);
        super.render(context, mouseX, mouseY, delta);
    }
    private int colony(DrawContext c, int y) {
        if (flag("viewUnavailable")) return paragraph(c, Text.translatable("genesis.guide.error.view"), y, GOLD);
        if (!flag("canControl")) {
            String reason = flag("spectator") ? "genesis.guide.error.spectator" : string("readOnlyReason");
            y = paragraph(c, Text.translatable(reason.isEmpty() ? "genesis.guide.read_only" : reason), y, GOLD);
        }
        if (!flag("sameDimension") && flag("exists")) y = paragraph(c, Text.translatable("genesis.guide.error.dimension"), y, GOLD);
        if (data.has("failure")) y = paragraph(c, Text.translatable("genesis.guide.error.stopped"), y, 0xFFFF8A82);
        if (!flag("exists")) {
            y = paragraph(c, Text.translatable("genesis.guide.found.title"), y, GOLD);
            y = paragraph(c, Text.translatable("genesis.guide.found.body"), y + 4, INK);
            y = paragraph(c, Text.translatable("genesis.guide.found.establish_hint"), y + 4, GOLD);
        } else {
            y = stateBanner(c, y);
            if (string("needsProfile").equals("NATIVE_LONG"))
                y = paragraph(c, Text.translatable("genesis.guide.needs_profile.native_long"), y, GOLD);
            else if (string("needsProfile").equals("LEGACY"))
                y = paragraph(c, Text.translatable("genesis.guide.needs_profile.legacy"), y, MUTED);
            y = paragraph(c, Text.translatable("genesis.guide.stock_at", string("stockpile")), y, MUTED);
            y = paragraph(c, Text.translatable("genesis.guide.build_progress", number("shelterPlaced"), number("shelterPlanned"), number("developmentPlaced"), number("developmentPlanned")), y, INK);
            y = paragraph(c, Text.translatable(flag("developing") ? "genesis.guide.development.on" : "genesis.guide.development.off", number("farmPlots")), y, MUTED);
            if (flag("developing")) y = paragraph(c, Text.translatable(flag("autonomousDevelopment")
                    ? "genesis.guide.autonomy.on" : "genesis.guide.autonomy.off"), y, MUTED);
            if (!string("waiting").isEmpty()) y = paragraph(c, Text.translatable("genesis.guide.waiting", decisionText(string("waiting"))), y + 4, GOLD);
            y = paragraph(c, Text.translatable("genesis.guide.stock.title"), y + 7, GOLD);
            if (!flag("stockAvailable")) y = paragraph(c, Text.translatable(flag("stockFrozen") ? "genesis.guide.stock.frozen" : "genesis.guide.stock.unavailable"), y, MUTED);
            else if (data.has("stock")) {
                var stock = data.getAsJsonObject("stock");
                if (stock.isEmpty()) y = paragraph(c, Text.translatable("genesis.guide.stock.empty"), y, MUTED);
                for (var entry : stock.entrySet()) y = paragraph(c, Text.literal(entry.getValue().getAsString() + " × ").append(itemName(entry.getKey())), y, INK);
            }
            if (data.has("observerContext") && data.get("observerContext").isJsonObject())
                y = observerContext(c, data.getAsJsonObject("observerContext"), y + 7);
            if (data.has("environment")) y = environment(c, data.getAsJsonObject("environment"), y + 7);
            y = paragraph(c, Text.translatable("genesis.guide.colony_hint"), y + 7, MUTED);
        }
        y = paragraph(c, Text.translatable("genesis.guide.target", targetPresent ? target.toShortString() : "—"), y + 7, GOLD);
        if (assigning) y = paragraph(c, Text.translatable("genesis.guide.bind_hint"), y, INK);
        return y;
    }
    private int observerContext(DrawContext c, JsonObject context, int y) {
        if (!context.has("nearbyNonSpectatorPlayers") || !context.has("nearbySpectatorPlayers")
                || !context.has("nonSpectatorPlayersInDimension")) return y;
        int nearby = context.get("nearbyNonSpectatorPlayers").getAsInt();
        if (nearby == 0) y = paragraph(c, Text.translatable("genesis.guide.observer.growth_warning"), y, GOLD);
        y = paragraph(c, Text.translatable("genesis.guide.observer.players", nearby,
                context.get("nearbySpectatorPlayers").getAsInt(),
                context.get("nonSpectatorPlayersInDimension").getAsInt()), y, MUTED);
        return y + 4;
    }
    private int residents(DrawContext c, int y) {
        if (flag("viewUnavailable")) return paragraph(c, Text.translatable("genesis.guide.error.view"), y, GOLD);
        if (!data.has("residents")) return paragraph(c, Text.translatable("genesis.guide.no_residents"), y, MUTED);
        if (flag("paused")) y = stateBanner(c, y);
        y = paragraph(c, Text.translatable("genesis.guide.needs_hint"), y, MUTED) + 4;
        for (var entry : data.getAsJsonArray("residents")) {
            var person = entry.getAsJsonObject();
            boolean profile = person.has("ageMonths");
            boolean memory = person.has("resourceMemories");
            int baseHeight = (profile ? 108 : 55) + (memory ? 12 : 0);
            String decision = person.has("lastDecision") ? person.get("lastDecision").getAsString() : "";
            Text reason = decisionText(decision);
            List<OrderedText> decisions = decision.isEmpty() ? List.of()
                    : textRenderer.wrapLines(Text.translatable("genesis.guide.resident.decision", reason), panelWidth - 40);
            int decisionLines = Math.min(3, decisions.size());
            int height = baseHeight + (decisionLines == 0 ? 0 : 3 + decisionLines * 11);
            if (y + height < bodyTop || y >= bodyBottom) { y += height + 5; continue; }
            boolean alive = person.has("alive") ? person.get("alive").getAsBoolean() : person.get("health").getAsInt() > 0;
            String id = person.has("id") ? person.get("id").getAsString() : "";
            int identityColor = 0xFF000000 | LiveResidentAppearance.color(id);
            c.fill(left + 12, y, left + panelWidth - 12, y + height, alive ? 0xFF213143 : 0xFF302B31);
            c.fill(left + 12, y, left + 14, y + height, identityColor);
            Text name = Text.translatable(person.get("name").getAsString()).copy().append(" · " + id);
            Text task = Text.translatable(alive ? person.get("task").getAsString() : "genesis.guide.resident.deceased");
            int nameWidth = (panelWidth - 40) * 3 / 5;
            c.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(name.getString(), nameWidth), left + 18, y + 4, identityColor);
            String taskText = textRenderer.trimToWidth(task.getString(), panelWidth - 40 - nameWidth);
            c.drawTextWithShadow(textRenderer, taskText, left + panelWidth - 18 - textRenderer.getWidth(taskText), y + 4, alive ? GOLD : 0xFFE78972);
            int needsY = profile ? y + 32 : y + 19;
            if (profile) {
                int months = person.get("ageMonths").getAsInt();
                Text age = Text.translatable("genesis.guide.resident.age", months / 12, months % 12,
                        Text.translatable(person.has("child") && person.get("child").getAsBoolean()
                                ? "genesis.guide.resident.child" : "genesis.guide.resident.adult"));
                c.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(age.getString(), panelWidth - 40), left + 18, y + 18, MUTED);
            }
            int cell = (panelWidth - 40) / 4;
            String[] needs = {"health", "hunger", "thirst", "fatigue"};
            for (int i = 0; i < 4; i++) {
                int value = Math.max(0, Math.min(100, person.get(needs[i]).getAsInt()));
                int x = left + 18 + i * cell;
                c.drawTextWithShadow(textRenderer, Text.translatable("genesis.guide.need." + needs[i], value), x, needsY, MUTED);
                c.fill(x, needsY + 14, x + cell - 8, needsY + 17, 0xFF0C1520);
                c.fill(x, needsY + 14, x + (cell - 8) * value / 100, needsY + 17, i == 0 ? GREEN : value > 75 ? 0xFFE78972 : GOLD);
            }
            String destination = person.has("destination") ? person.get("destination").getAsString() : "";
            cardLine(c, Text.translatable("genesis.guide.destination", destination.isEmpty() ? "—" : destination), needsY + 23, MUTED);
            if (profile) {
                cardLine(c, Text.translatable("genesis.guide.resident.parents", relatives(person, "parents")), y + 68, MUTED);
                cardLine(c, Text.translatable("genesis.guide.resident.caregivers", relatives(person, "caregivers")), y + 80, MUTED);
                int stress = person.has("stress") ? (int) Math.round(100 * person.get("stress").getAsDouble()) : 0;
                Text readiness = Text.translatable("genesis.guide.family." + (person.has("familyReadiness")
                        ? person.get("familyReadiness").getAsString().toLowerCase(Locale.ROOT) : "unknown"));
                cardLine(c, Text.translatable("genesis.guide.resident.state", stress, readiness), y + 94, GOLD);
            }
            if (memory) cardLine(c, Text.translatable("genesis.guide.resident.resource_memory",
                    Math.max(0, Math.min(64, person.get("resourceMemories").getAsInt()))), y + (profile ? 108 : 55), MUTED);
            for (int line = 0; line < decisionLines; line++)
                c.drawTextWithShadow(textRenderer, decisions.get(line), left + 18, y + baseHeight + 2 + line * 11, MUTED);
            y += height + 5;
        }
        return y;
    }
    private void cardLine(DrawContext c, Text text, int y, int color) {
        c.drawTextWithShadow(textRenderer, textRenderer.trimToWidth(text.getString(), panelWidth - 40), left + 18, y, color);
    }
    private static Text decisionText(String reason) {
        // Preserve existing explicit controller keys and unknown dynamic text verbatim.
        if (reason.startsWith("genesis.")) return Text.translatable(reason);
        String key = ResidentNames.decisionTextKey(reason);
        return key.isEmpty() ? Text.literal(reason) : Text.translatable(key);
    }
    private int stateBanner(DrawContext c, int y) {
        if (!flag("paused")) return paragraph(c, Text.translatable("genesis.guide.running", number("tick")), y, GREEN);
        c.fill(left + 12, y - 2, left + panelWidth - 12, y + 11, 0xFF624B20);
        y = paragraph(c, Text.translatable("genesis.guide.paused", number("tick")), y, GOLD);
        return paragraph(c, Text.translatable("genesis.guide.pause_explained"), y, INK) + 5;
    }
    private static Text relatives(JsonObject person, String field) {
        var text = Text.empty();
        if (person.has(field) && person.get(field).isJsonArray()) for (var value : person.getAsJsonArray(field)) {
            if (!text.getString().isEmpty()) text.append(", ");
            String id = value.getAsString();
            text.append(Text.translatable(ResidentNames.key(id))).append(" (" + id + ")");
        }
        return text.getString().isEmpty() ? Text.literal("—") : text;
    }
    private int environment(DrawContext c, JsonObject environment, int y) {
        y = paragraph(c, Text.translatable("genesis.guide.environment.title"), y, GOLD);
        if (!environment.has("loaded") || !environment.get("loaded").getAsBoolean())
            return paragraph(c, Text.translatable("genesis.guide.environment.unloaded"), y, MUTED);
        String biome = environment.get("biome").getAsString();
        Identifier biomeId = Identifier.tryParse(biome);
        Text biomeName = biomeId == null ? Text.literal(biome)
                : Text.translatable("biome." + biomeId.getNamespace() + "." + biomeId.getPath());
        y = paragraph(c, Text.translatable("genesis.guide.environment.biome", biomeName,
                String.format(Locale.ROOT, "%.2f", environment.get("temperature").getAsDouble())), y, INK);
        boolean precipitation = environment.get("raining").getAsBoolean()
                && !environment.get("precipitation").getAsString().equals("NONE");
        String weather = !precipitation ? "clear" : environment.get("thundering").getAsBoolean() ? "storm"
                : environment.get("precipitation").getAsString().equals("SNOW") ? "snow" : "rain";
        y = paragraph(c, Text.translatable("genesis.guide.environment.weather",
                Text.translatable("genesis.guide.weather." + weather),
                Text.translatable(environment.get("day").getAsBoolean() ? "genesis.guide.weather.day" : "genesis.guide.weather.night")), y, MUTED);
        y = paragraph(c, Text.translatable("genesis.guide.environment.resources", environment.get("waterBlocks").getAsInt(),
                environment.get("foodPlants").getAsInt(), environment.get("logs").getAsInt()), y, INK);
        return paragraph(c, Text.translatable(environment.get("complete").getAsBoolean()
                ? "genesis.guide.environment.observed" : "genesis.guide.environment.discovering"), y, MUTED);
    }
    private int recipes(DrawContext c, int y) {
        if (recipesDirty) rebuildRecipes();
        for (RecipeLine line : recipeLines) {
            int drawY = y + line.offset();
            if (drawY + 10 >= bodyTop && drawY < bodyBottom)
                c.drawTextWithShadow(textRenderer, line.text(), left + 16, drawY, line.color());
        }
        return y + recipesHeight;
    }
    private void rebuildRecipes() {
        recipeLines.clear();
        int y = 0;
        String query = search.strip().toLowerCase(Locale.ROOT);
        int matches = 0;
        for (FactoryRecipe recipe : FactoryCatalog.all().values()) {
            String title = recipe.outputs().isEmpty() ? amounts(recipe.fluidOutputs()).getString() : amounts(recipe.outputs()).getString();
            String searchable = title + " " + recipe.id() + " " + itemName(recipe.machineId()).getString() + " " + amounts(recipe.inputs()).getString();
            if (!searchable.toLowerCase(Locale.ROOT).contains(query)) continue;
            matches++;
            y = cacheRecipeText(Text.literal(title), y + 4, GOLD);
            y = cacheRecipeText(Text.translatable("genesis.guide.recipe.machine", itemName(recipe.machineId())), y, MUTED);
            y = cacheRecipeText(Text.translatable("genesis.guide.recipe.inputs", amounts(recipe.inputs()), amounts(recipe.fluidInputs())), y, INK);
            if (!recipe.outputs().isEmpty() && !recipe.fluidOutputs().isEmpty())
                y = cacheRecipeText(Text.translatable("genesis.guide.recipe.fluids", amounts(recipe.fluidOutputs())), y, INK);
            y = cacheRecipeText(Text.translatable("genesis.guide.recipe.cost", recipe.energy(), recipe.ticks()), y, MUTED);
            if (recipe.requiredTechnology() != null) y = cacheRecipeText(Text.translatable("genesis.guide.recipe.research", technologyName(recipe.requiredTechnology())), y, MUTED);
            y += 8;
        }
        if (matches == 0) y = cacheRecipeText(Text.translatable("genesis.guide.search.empty"), y, MUTED);
        recipesHeight = y;
        recipesDirty = false;
    }
    private int cacheRecipeText(Text text, int y, int color) {
        for (var line : textRenderer.wrapLines(text, panelWidth - 32)) {
            recipeLines.add(new RecipeLine(line, y, color));
            y += 11;
        }
        return y + 2;
    }
    private int guide(DrawContext c, int y) {
        y = paragraph(c, Text.translatable("genesis.guide.page." + PAGES[page] + ".title"), y, GOLD);
        for (int i = 1; i <= 4; i++) y = paragraph(c, Text.translatable("genesis.guide.page." + PAGES[page] + "." + i), y + 8, INK);
        return y;
    }
    private int paragraph(DrawContext c, Text text, int y, int color) {
        for (var line : textRenderer.wrapLines(text, panelWidth - 32)) {
            if (y + 10 >= bodyTop && y < bodyBottom) c.drawTextWithShadow(textRenderer, line, left + 16, y, color);
            y += 11;
        }
        return y + 2;
    }
    private static Text itemName(String id) {
        Identifier identifier = Identifier.tryParse(id);
        if (identifier != null && Registries.ITEM.containsId(identifier)) return Registries.ITEM.get(identifier).getName();
        return identifier != null && identifier.getNamespace().equals("genesis") ? Text.translatable("genesis.fluid." + identifier.getPath()) : Text.literal(id);
    }
    private static Text technologyName(String id) { return Text.translatable("genesis.technology." + id.substring(id.indexOf(':') + 1)); }
    private static Text amounts(Map<String, Integer> items) {
        var text = Text.empty();
        for (var entry : items.entrySet()) {
            if (!text.getString().isEmpty()) text.append(", ");
            text.append(Text.literal(entry.getValue() + " × ")).append(itemName(entry.getKey()));
        }
        return items.isEmpty() ? Text.literal("—") : text;
    }
    private boolean flag(String key) { return data.has(key) && data.get(key).getAsBoolean(); }
    private String string(String key) { return data.has(key) ? data.get(key).getAsString() : ""; }
    private int number(String key) { return data.has(key) ? data.get(key).getAsInt() : 0; }
}
