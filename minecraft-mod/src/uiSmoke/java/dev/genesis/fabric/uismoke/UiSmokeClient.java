package dev.genesis.fabric.uismoke;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.genesis.fabric.client.FactoryMachineScreen;
import dev.genesis.fabric.client.GenesisGuideScreen;
import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryMachineScreenHandler;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.screen.TitleScreen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.option.NarratorMode;
import net.minecraft.client.util.ScreenshotRecorder;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.screen.slot.Slot;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;

/** Native framebuffer screenshots of production screens with explicit, synthetic display data. */
public final class UiSmokeClient implements ClientModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("GenesisUiSmoke");
    private static final long TIMEOUT = Duration.ofMinutes(3).toNanos();
    // Build after common registration, not from a mixin-triggered early class initialization.
    private List<Scene> scenes = List.of();
    private static volatile boolean active;
    private record Scene(String name, String language, int width, int height, int scale,
                         int tab, int page, String machine, boolean selecting, boolean bottom) {
        Scene(String name, String language, int width, int height, int scale,
              int tab, int page, String machine, boolean selecting) {
            this(name, language, width, height, scale, tab, page, machine, selecting, false);
        }
    }
    private final JsonArray captures = new JsonArray();
    private Path runDirectory, output;
    private MinecraftClient client;
    private volatile String status = "RUNNING", error = "";
    private volatile boolean finished;
    private long started;
    private int sceneIndex = -1, settleTicks, frames, titleTicks, resizeStableTicks, lastFramebufferWidth, lastFramebufferHeight;
    private Screen expectedScreen;
    private CompletableFuture<Void> reload;
    private boolean capturePending, advance, resizing, scrolled;

    public static boolean active() { return active && Boolean.getBoolean("genesis.uiSmoke"); }

    @Override public void onInitializeClient() {
        if (!Boolean.getBoolean("genesis.uiSmoke")) return;
        if (!FabricLoader.getInstance().isDevelopmentEnvironment()) throw new IllegalStateException("UI fixtures are development-only");
        client = MinecraftClient.getInstance();
        try {
            runDirectory = client.runDirectory.toPath().toRealPath();
            String configured = System.getProperty("genesis.uiSmoke.expectedRunDir", "");
            if (configured.isBlank() || !runDirectory.equals(Path.of(configured).toRealPath())
                    || !runDirectory.endsWith(Path.of("build", "ui-smoke")))
                throw new IllegalStateException("UI fixtures require the isolated build/ui-smoke run directory");
            String stamp = DateTimeFormatter.ofPattern("uuuuMMdd-HHmmss-SSS").withZone(ZoneOffset.UTC).format(Instant.now());
            output = Files.createDirectories(runDirectory.resolve("captures").resolve(stamp));
            started = System.nanoTime(); scenes = scenes(); active = true; writeReport();
        } catch (IOException e) { throw new IllegalStateException("Cannot initialize isolated UI fixture output", e); }
        ScreenEvents.AFTER_INIT.register((mc, screen, width, height) -> {
            ScreenEvents.afterRender(screen).register(this::afterRender);
        });
        ClientTickEvents.END_CLIENT_TICK.register(this::tick);
        Thread.ofPlatform().daemon().name("Genesis UI fixture deadline").start(() -> {
            LockSupport.parkNanos(TIMEOUT);
            if (!finished) {
                status = "FAIL"; error = "UI fixture process exceeded its three-minute deadline";
                try { writeReport(); } catch (IOException e) { LOG.error("Cannot write UI timeout report", e); }
                LOG.error(error);
                // Only this explicitly opted-in, world-free development JVM is terminated.
                System.exit(3);
            }
        });
        LOG.info("UI fixture harness ready: {} scenes, no world, output {}", scenes.size(), output);
    }

    private void tick(MinecraftClient mc) {
        if (!active() || finished) return;
        try {
            if (mc.world != null || mc.player != null || mc.getNetworkHandler() != null)
                throw new IllegalStateException("A world or connection appeared in the world-free UI fixture process");
            if (System.nanoTime() - started > TIMEOUT) throw new IllegalStateException("UI fixture deadline exceeded");
            if (sceneIndex < 0) {
                if (mc.getOverlay() != null) return;
                if (mc.currentScreen != null && mc.currentScreen.getClass().getSimpleName().equals("AccessibilityOnboardingScreen")) {
                    mc.setScreen(new TitleScreen()); return;
                }
                if (!(mc.currentScreen instanceof TitleScreen) || ++titleTicks < 8) return;
                mc.options.getNarrator().setValue(NarratorMode.OFF);
                mc.options.getMaxFps().setValue(60); mc.options.pauseOnLostFocus = false;
                beginNext(); return;
            }
            if (reload != null) {
                if (!reload.isDone() || mc.getOverlay() != null) return;
                reload.join(); reload = null; prepareScene(); return;
            }
            if (advance) { advance = false; beginNext(); return; }
            if (resizing) {
                int width = mc.getWindow().getFramebufferWidth(), height = mc.getWindow().getFramebufferHeight();
                if (width == lastFramebufferWidth && height == lastFramebufferHeight) resizeStableTicks++;
                else { lastFramebufferWidth = width; lastFramebufferHeight = height; resizeStableTicks = 0; }
                if (resizeStableTicks >= 3) {
                    // GLFW's framebuffer callback can arrive after setWindowedSize; scaling must use the new size.
                    resizing = false; mc.options.getGuiScale().setValue(scenes.get(sceneIndex).scale());
                    mc.onResolutionChanged(); showScene();
                }
                return;
            }
            if (mc.currentScreen != expectedScreen) throw new IllegalStateException("Fixture screen was unexpectedly replaced");
            if (settleTicks > 0) settleTicks--;
        } catch (Throwable failure) { fail(failure); }
    }

    private void beginNext() throws ReflectiveOperationException, IOException {
        if (++sceneIndex >= scenes.size()) {
            status = "COMPLETE_FIXTURES"; finished = true; active = false; writeReport();
            LOG.info("UI fixture screenshots complete: {}. These are render fixtures, not a gameplay test.", captures.size());
            client.scheduleStop(); return;
        }
        Scene scene = scenes.get(sceneIndex);
        if (!client.getLanguageManager().getLanguage().equals(scene.language())) {
            client.options.language = scene.language(); client.getLanguageManager().setLanguage(scene.language());
            reload = client.reloadResources(); return;
        }
        prepareScene();
    }

    private void prepareScene() {
        Scene scene = scenes.get(sceneIndex);
        expectedScreen = null; resizing = true; resizeStableTicks = 0;
        lastFramebufferWidth = -1; lastFramebufferHeight = -1;
        client.getWindow().setTitle("Genesis UI FIXTURE - no world - " + scene.name());
        client.options.getGuiScale().setValue(scene.scale());
        client.getWindow().setWindowedSize(scene.width(), scene.height());
    }

    private void showScene() throws ReflectiveOperationException {
        Scene scene = scenes.get(sceneIndex);
        if (scene.machine().equals("__gallery__")) {
            var gallery = new ModelGalleryScreen(scene.page()); client.setScreen(gallery); expectedScreen = gallery;
        } else if (scene.machine().isEmpty()) {
            var guide = new GenesisGuideScreen();
            field(guide, "tab", scene.tab()); field(guide, "page", scene.page());
            if (scene.tab() == 3 && List.of("voltage", "materials", "electric_tools").contains(guidePages().get(scene.page())))
                translatedGuideParagraphs(guidePages().get(scene.page()), scene.language());
            if (scene.tab() == 2) field(guide, "search", "genesis:assembler");
            client.setScreen(guide); guide.receive(0, colonyFixture()); expectedScreen = guide;
        } else {
            var inventory = new PlayerInventory(null);
            var handler = new FactoryMachineScreenHandler(41, inventory);
            String selection = scene.machine().equals("lab") ? "genesis:steel_processing" : "genesis:iron_plate";
            handler.setProperty(0, FactoryMachineScreenHandler.KINDS.indexOf(scene.machine()) + 1);
            handler.setProperty(1, FactoryMachineScreenHandler.CHOICES.indexOf(selection) + 1);
            handler.setProperty(2, (1 << FactoryMachineScreenHandler.TECHNOLOGIES.size()) - 1);
            handler.setProperty(3, FactoryMachineScreenHandler.REASONS.indexOf("processing"));
            handler.setProperty(4, 24000); handler.setProperty(5, 0); handler.setProperty(7, 160);
            handler.setProperty(19, 1); handler.setProperty(22, 1);
            handler.inventory().setStack(0, scene.machine().equals("lab")
                    ? new ItemStack(FactoryContent.ITEMS.get("science_red"), 10) : new ItemStack(Items.IRON_INGOT, 24));
            handler.inventory().setStack(9, new ItemStack(FactoryContent.ITEMS.get("iron_plate"), 8));
            handler.inventory().setStack(18, new ItemStack(FactoryContent.ITEMS.get("efficiency_module")));
            inventory.setStack(0, new ItemStack(Items.IRON_PICKAXE)); inventory.setStack(1, new ItemStack(Items.BREAD, 12));
            if (scene.machine().equals("lab")) { handler.setProperty(20, 7); handler.setProperty(21, 15); }
            if (scene.machine().equals("lv_mv_transformer") || scene.machine().equals("hv_cable")) {
                handler.inventory().clear(); handler.setProperty(1, 0); handler.setProperty(7, 0);
                // Existing device contents must remain reachable through the explicit items view.
                handler.inventory().setStack(0, new ItemStack(Items.IRON_INGOT, 3));
                handler.setProperty(3, FactoryMachineScreenHandler.REASONS.indexOf(
                        scene.machine().equals("hv_cable") ? "voltage_mismatch" : "transformer_ready"));
            }
            var screen = new FactoryMachineScreen(handler, inventory,
                    Text.literal("FIXTURE - ").append(FactoryContent.block(scene.machine()).getName()));
            field(screen, "selecting", scene.selecting());
            client.setScreen(screen); expectedScreen = screen;
            if (scene.machine().equals("lv_mv_transformer") || scene.machine().equals("hv_cable"))
                verifyVoltageView(screen, handler, scene.name().equals("transformer-items-small"));
        }
        settleTicks = 8; frames = 0; capturePending = false; scrolled = false;
        LOG.info("UI fixture scene {}/{}: {} ({})", sceneIndex + 1, scenes.size(), scene.name(), scene.language());
    }

    private void afterRender(Screen screen, DrawContext context, int mouseX, int mouseY, float delta) {
        if (!active() || finished || screen != expectedScreen || client.getOverlay() != null || reload != null) return;
        context.fill(1, 1, 124, 12, 0xff2b1515);
        context.drawText(client.textRenderer, "FIXTURE / NO WORLD", 3, 2, 0xffffc1a8, false);
        if (settleTicks > 0 || capturePending || advance) return;
        try {
            Scene scene = scenes.get(sceneIndex);
            if (scene.bottom() && !scrolled && screen instanceof GenesisGuideScreen) {
                field(screen, "scroll", maximumGuideScroll(screen));
                scrolled = true; settleTicks = 2; frames = 0; return;
            }
            if (++frames < 3) return;
            context.draw(); capturePending = true;
            if (Math.abs(client.getWindow().getScaleFactor() - scene.scale()) > 0.001
                    || screen.width != client.getWindow().getScaledWidth() || screen.height != client.getWindow().getScaledHeight())
                throw new IllegalStateException("Fixture GUI scale or screen size did not settle after the native window resize");
            String filename = String.format("fixture-%02d-%s-%s.png", sceneIndex + 1, scene.language(), scene.name());
            var record = new JsonObject(); record.addProperty("scene", scene.name()); record.addProperty("language", scene.language());
            record.addProperty("screenClass", screen.getClass().getName()); record.addProperty("requestedWindowWidth", scene.width());
            record.addProperty("requestedWindowHeight", scene.height()); record.addProperty("requestedGuiScale", scene.scale());
            record.addProperty("actualGuiScale", client.getWindow().getScaleFactor());
            record.addProperty("screenWidth", screen.width); record.addProperty("screenHeight", screen.height);
            record.addProperty("framebufferWidth", client.getWindow().getFramebufferWidth());
            record.addProperty("framebufferHeight", client.getWindow().getFramebufferHeight());
            record.addProperty("fixtureResidents", 10); record.addProperty("path", "screenshots/" + filename);
            if (screen instanceof GenesisGuideScreen && scene.tab() == 3) {
                String pageKey = guidePages().get(scene.page());
                record.addProperty("guidePage", pageKey); record.addProperty("scrollOffset", (int) field(screen, "scroll"));
                record.addProperty("maximumScroll", maximumGuideScroll(screen)); record.addProperty("requestedBottom", scene.bottom());
                if (scene.bottom() && (int) field(screen, "scroll") != maximumGuideScroll(screen))
                    throw new IllegalStateException("Guide fixture did not reach the actual final paragraph");
                if (List.of("voltage", "materials", "electric_tools").contains(pageKey))
                    record.add("localizedParagraphs", translatedGuideParagraphs(pageKey, scene.language()));
            }
            if (screen instanceof ModelGalleryScreen gallery) {
                record.addProperty("catalogEntries", gallery.totalEntries()); record.addProperty("galleryPage", scene.page() + 1);
                var models = new JsonArray(); gallery.displayedModels().forEach(models::add); record.add("displayedModels", models);
            }
            if (screen instanceof FactoryMachineScreen machine &&
                    (scene.machine().equals("lv_mv_transformer") || scene.machine().equals("hv_cable"))) {
                record.addProperty("voltageItemsView", (boolean) field(machine, "voltageItems"));
                record.addProperty("enabledDeviceSlots", machine.getScreenHandler().slots.stream().limit(27).filter(Slot::isEnabled).count());
                record.addProperty("retainedFixtureItems", machine.getScreenHandler().inventory().getStack(0).getCount());
                record.addProperty("compactTransferGuardsChecked", true);
            }
            ScreenshotRecorder.saveScreenshot(output.toFile(), filename, client.getFramebuffer(), message -> client.execute(() -> {
                try {
                    Path screenshot = output.resolve("screenshots").resolve(filename);
                    if (!Files.isRegularFile(screenshot) || Files.size(screenshot) == 0) throw new IOException("Native screenshot was not written: " + message.getString());
                    var png = ImageIO.read(screenshot.toFile());
                    if (png == null || png.getWidth() != record.get("framebufferWidth").getAsInt()
                            || png.getHeight() != record.get("framebufferHeight").getAsInt()) throw new IOException("Native screenshot dimensions differ from the captured framebuffer");
                    record.addProperty("bytes", Files.size(screenshot)); record.addProperty("result", "CAPTURED_FIXTURE");
                    synchronized (this) { captures.add(record); writeReport(); }
                    capturePending = false; advance = true;
                } catch (Throwable failure) { fail(failure); }
            }));
        } catch (Throwable failure) { fail(failure); }
    }

    private static void verifyVoltageView(FactoryMachineScreen screen, FactoryMachineScreenHandler handler,
                                          boolean showItems) throws ReflectiveOperationException {
        assertVoltageSlots(handler, false);
        // No world/network exists. A wrongly forwarded action fails here instead of publishing a packet.
        var click = FactoryMachineScreen.class.getDeclaredMethod("onMouseClick", Slot.class, int.class, int.class, SlotActionType.class);
        click.setAccessible(true);
        for (SlotActionType action : List.of(SlotActionType.PICKUP, SlotActionType.SWAP, SlotActionType.THROW, SlotActionType.QUICK_CRAFT))
            click.invoke(screen, handler.slots.get(0), 0, 0, action);
        for (SlotActionType action : List.of(SlotActionType.QUICK_MOVE, SlotActionType.PICKUP_ALL))
            click.invoke(screen, handler.slots.get(27), 27, 0, action);
        voltageButton(screen, "items").onPress(); assertVoltageSlots(handler, true);
        voltageButton(screen, "network").onPress(); assertVoltageSlots(handler, false);
        if (showItems) { voltageButton(screen, "items").onPress(); assertVoltageSlots(handler, true); }
    }
    private static ButtonWidget voltageButton(Screen screen, String suffix) {
        String label = Text.translatable("gui.genesis.machine.voltage." + suffix).getString();
        return screen.children().stream().filter(ButtonWidget.class::isInstance).map(ButtonWidget.class::cast)
                .filter(button -> button.getMessage().getString().equals(label)).findFirst()
                .orElseThrow(() -> new IllegalStateException("Missing voltage view button: " + suffix));
    }
    private static void assertVoltageSlots(FactoryMachineScreenHandler handler, boolean visible) {
        for (int index = 0; index < handler.slots.size(); index++)
            if (handler.slots.get(index).isEnabled() != (index >= 27 || visible))
                throw new IllegalStateException("Wrong device/player slot visibility: " + index);
        ItemStack stored = handler.inventory().getStack(0);
        if (!stored.isOf(Items.IRON_INGOT) || stored.getCount() != 3)
            throw new IllegalStateException("Switching voltage views changed existing items");
    }

    private static void field(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); field.set(target, value);
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name); field.setAccessible(true); return field.get(target);
    }
    private static int maximumGuideScroll(Screen guide) throws ReflectiveOperationException {
        return Math.max(0, (int) field(guide, "contentHeight") - ((int) field(guide, "bodyBottom") - (int) field(guide, "bodyTop")));
    }
    private static List<String> guidePages() {
        try {
            Field pages = GenesisGuideScreen.class.getDeclaredField("PAGES"); pages.setAccessible(true);
            return List.of((String[]) pages.get(null));
        } catch (ReflectiveOperationException error) { throw new IllegalStateException("Production guide page list is unavailable", error); }
    }
    private static JsonArray translatedGuideParagraphs(String page, String language) {
        var result = new JsonArray();
        for (String suffix : List.of("title", "1", "2", "3", "4")) {
            String key = "genesis.guide.page." + page + "." + suffix, translated = Text.translatable(key).getString();
            boolean cyrillic = translated.codePoints().anyMatch(code -> Character.UnicodeScript.of(code) == Character.UnicodeScript.CYRILLIC);
            if (translated.isBlank() || translated.equals(key) || language.equals("ru_ru") && !cyrillic
                    || language.equals("en_us") && cyrillic) throw new IllegalStateException("Missing or wrong-language guide paragraph: " + language + " / " + key);
            result.add(translated);
        }
        return result;
    }

    private static JsonObject colonyFixture() {
        var data = new JsonObject();
        data.addProperty("exists", true); data.addProperty("sameDimension", true); data.addProperty("canControl", false);
        data.addProperty("paused", false); data.addProperty("tick", 2400); data.addProperty("stockpile", "FIXTURE: 12, 64, 12");
        data.addProperty("shelterPlaced", 21); data.addProperty("shelterPlanned", 30); data.addProperty("developmentPlaced", 6);
        data.addProperty("developmentPlanned", 20); data.addProperty("developing", true); data.addProperty("farmPlots", 9);
        data.addProperty("waiting", "FIXTURE"); data.addProperty("stockAvailable", true); data.addProperty("message", "FIXTURE / NO WORLD");
        var stock = new JsonObject(); stock.addProperty("minecraft:oak_log", 48); stock.addProperty("minecraft:wheat", 21); stock.addProperty("minecraft:bread", 12); data.add("stock", stock);
        var residents = new JsonArray(); String[] tasks = {"harvest", "haul", "build", "farm", "eat", "drink", "rest", "craft", "repair", "idle"};
        for (int i = 0; i < 10; i++) {
            var person = new JsonObject(); person.addProperty("name", "genesis.resident.name." + i); person.addProperty("task", "genesis.activity." + tasks[i]);
            person.addProperty("health", 100 - i * 3); person.addProperty("hunger", 10 + i * 8); person.addProperty("thirst", 12 + i * 7);
            person.addProperty("fatigue", 8 + i * 9); person.addProperty("destination", (12 + i) + ", 64, " + (14 + i)); residents.add(person);
        }
        data.add("residents", residents); return data;
    }

    private synchronized void writeReport() throws IOException {
        var result = new JsonObject(); result.addProperty("schemaVersion", 1); result.addProperty("status", status);
        result.addProperty("mode", "native Minecraft GUI rendering with synthetic fixtures; not a world/playtest");
        result.addProperty("expectedScenes", scenes.size()); result.addProperty("capturedScenes", captures.size());
        result.addProperty("elapsedMs", Math.max(0, (System.nanoTime() - started) / 1_000_000)); result.addProperty("error", error);
        result.addProperty("outputDirectory", output.toString()); result.addProperty("worldCreatedOrLoaded", false);
        result.addProperty("worldObserved", client != null && client.world != null);
        result.addProperty("harnessNetworkRequests", false); result.add("captures", captures.deepCopy());
        String json = new GsonBuilder().setPrettyPrinting().create().toJson(result) + System.lineSeparator();
        Files.writeString(output.resolve("result.json"), json, StandardCharsets.UTF_8);
        Files.writeString(runDirectory.resolve("latest-result.json"), json, StandardCharsets.UTF_8);
    }
    private void fail(Throwable failure) {
        if (finished) return;
        status = "FAIL"; error = failure.getClass().getSimpleName() + ": " + failure.getMessage(); finished = true; active = false;
        LOG.error("Isolated UI fixture failed", failure);
        try { writeReport(); } catch (IOException e) { LOG.error("Cannot write UI fixture failure report", e); }
        // No player/world exists in this explicitly isolated process; a failed fixture must fail the task.
        System.exit(2);
    }
    private static List<Scene> scenes() {
        var scenes = new ArrayList<Scene>();
        for (String language : List.of("en_us", "ru_ru")) {
            for (int tab = 0; tab < 4; tab++) scenes.add(new Scene("guide-tab-" + tab, language, 1000, 700, 2, tab, 1, "", false));
            for (int tab = 0; tab < 3; tab++) scenes.add(new Scene("guide-small-tab-" + tab, language, 320, 240, 1, tab, 0, "", false));
            scenes.add(new Scene("assembler", language, 1000, 700, 2, 0, 0, "assembler", false));
            scenes.add(new Scene("assembler-selector", language, 1000, 700, 2, 0, 0, "assembler", true));
            scenes.add(new Scene("laboratory", language, 1000, 700, 2, 0, 0, "lab", false));
            scenes.add(new Scene("assembler-small", language, 320, 240, 1, 0, 0, "assembler", false));
            for (String page : List.of("voltage", "materials", "electric_tools")) {
                int pageIndex = guidePages().indexOf(page);
                if (pageIndex < 0) throw new IllegalStateException("Missing production guide page: " + page);
                for (boolean small : List.of(false, true)) for (boolean bottom : List.of(false, true))
                    scenes.add(new Scene("guide-" + page + (small ? "-small" : "") + (bottom ? "-bottom" : "-top"),
                            language, small ? 320 : 1000, small ? 240 : 700, small ? 1 : 2, 3, pageIndex, "", false, bottom));
            }
            scenes.add(new Scene("transformer-ready", language, 1000, 700, 2, 0, 0, "lv_mv_transformer", false));
            scenes.add(new Scene("transformer-ready-small", language, 320, 240, 1, 0, 0, "lv_mv_transformer", false));
            scenes.add(new Scene("transformer-items-small", language, 320, 240, 1, 0, 0, "lv_mv_transformer", false));
            scenes.add(new Scene("voltage-mismatch-small", language, 320, 240, 1, 0, 0, "hv_cable", false));
            for (int page = 0; page < ModelGalleryScreen.pageCount(); page++)
                scenes.add(new Scene("models-page-" + (page + 1), language, 800, 600, 1, 0, page, "__gallery__", false));
        }
        return List.copyOf(scenes);
    }
}
