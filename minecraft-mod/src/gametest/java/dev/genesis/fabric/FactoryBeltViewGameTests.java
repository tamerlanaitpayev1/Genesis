package dev.genesis.fabric;

import dev.genesis.fabric.factory.FactoryBeltView;
import dev.genesis.fabric.factory.FactoryContent;
import dev.genesis.fabric.factory.FactoryNodeEntity;
import dev.genesis.fabric.live.LiveInventoryProtection;
import dev.genesis.fabric.live.WorldMutationProtection;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Blocks;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtIo;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.text.Text;
import net.minecraft.util.collection.DefaultedList;
import net.minecraft.util.math.BlockPos;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

/** Common-side display protocol checks; no client renderer or authoritative inventory mutation is required. */
public final class FactoryBeltViewGameTests implements FabricGameTest {
    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void nativeEntityPacketsExposeOnlyCommittedDisplayAndNeverRestoreInventory(TestContext context) throws Exception {
        var world = context.getWorld();
        var pos = context.getAbsolutePos(new BlockPos(1, 1, 1));
        String owner = "belt-view-test-" + UUID.randomUUID();
        world.setBlockState(pos, FactoryContent.block("transport_belt").getDefaultState());
        var entity = (FactoryNodeEntity) world.getBlockEntity(pos);
        try {
            var before = entity.snapshot();
            var named = new ItemStack(Items.IRON_INGOT, 64);
            named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("private-components-" + "x".repeat(20_000)));
            before.items.set(2, named); before.items.set(26, new ItemStack(Items.DIAMOND, 64));
            entity.restore(before);
            NbtCompound initial = entity.toInitialChunkDataNbt(world.getRegistryManager());
            NbtCompound update = entity.toUpdatePacket().getNbt();
            for (NbtCompound packet : List.of(initial, update)) {
                var bytes = new ByteArrayOutputStream(); NbtIo.write(packet, new DataOutputStream(bytes));
                context.assertTrue(packet.getKeys().equals(Set.of(FactoryBeltView.KEY)) && bytes.size() <= 512
                                && !packet.toString().contains("private-components"),
                        "Native initial/update packet leaked full inventory or custom item components");
            }

            // A detached common-side entity uses the same read entrypoint as the client without a client world.
            var client = new FactoryNodeEntity(pos, entity.getCachedState());
            var clientInventory = client.snapshot(); clientInventory.items.set(18, new ItemStack(Items.GOLD_INGOT, 3));
            client.restore(clientInventory); client.readComponentlessNbt(initial, world.getRegistryManager());
            context.assertTrue(client.snapshot().sameAs(clientInventory) && client.hasBeltRenderCargo()
                            && client.beltRenderStack(2).getCount() == 64
                            && client.beltRenderStack(2).get(DataComponentTypes.CUSTOM_NAME) == null,
                    "Native display read changed authoritative inventory or rejected a legacy stack of 64");

            WorldMutationProtection.bind(world, pos, owner);
            LiveInventoryProtection.bind(world, pos, false); LiveInventoryProtection.setFrozen(world, pos, true);
            var after = before.copy(); after.items.set(0, named.copyWithCount(8)); after.items.set(2, named.copyWithCount(56));
            entity.restore(after); entity.publishBeltView(true);
            context.assertTrue(entity.toUpdatePacket().getNbt().equals(update)
                            && entity.toInitialChunkDataNbt(world.getRegistryManager()).equals(initial),
                    "An uncheckpointed WAL write escaped into an initial or incremental display packet");
            WorldMutationProtection.release(world, owner); entity.publishBeltView(true);
            context.assertTrue(entity.toUpdatePacket().getNbt().equals(update),
                    "Releasing only the block lease bypassed the inventory freeze");
            LiveInventoryProtection.unbind(world, pos); entity.publishBeltView(true);
            NbtCompound committed = entity.toUpdatePacket().getNbt();
            context.assertTrue(!committed.equals(update), "Checkpoint release never published committed cargo");
            client.readComponentlessNbt(committed, world.getRegistryManager());
            context.assertTrue(client.snapshot().sameAs(clientInventory) && client.beltRenderStack(0).getCount() == 8
                            && client.beltRenderStack(2).getCount() == 56 && client.beltRenderFromSlot(0) == 2
                            && client.beltRenderDurationTicks() == 6,
                    "Committed native update changed inventory or lost the confirmed animation");
            client.readComponentlessNbt(initial, world.getRegistryManager());
            context.assertTrue(client.beltRenderStack(0).getCount() == 8 && client.snapshot().sameAs(clientInventory),
                    "Late initial chunk data restored stale display or real cargo");
            context.complete();
        } finally {
            WorldMutationProtection.release(world, owner); LiveInventoryProtection.unbind(world, pos);
            if (entity != null) entity.clear();
            world.setBlockState(pos, Blocks.AIR.getDefaultState());
        }
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void visualSnapshotIsBoundedComponentFreeAndClearsEmptyCargoOnlyOnce(TestContext context) throws Exception {
        var server = new FactoryBeltView(); var client = new FactoryBeltView();
        var items = inventory(); String identity = UUID.randomUUID().toString();
        var named = new ItemStack(Items.IRON_INGOT, 64);
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("private-components-" + "x".repeat(20_000)));
        items.set(2, named); items.set(26, new ItemStack(Items.DIAMOND, 64));
        context.assertTrue(server.publish(identity, items, false), "First visual state was not published");
        NbtCompound packet = server.packet(true);
        context.assertTrue(packet.getKeys().equals(Set.of(FactoryBeltView.KEY)), "Display packet included full machine data");
        var bytes = new ByteArrayOutputStream(); NbtIo.write(packet, new DataOutputStream(bytes));
        context.assertTrue(bytes.size() <= 512 && !packet.toString().contains("private-components"),
                "Large real item components escaped into the bounded display packet");
        context.assertTrue(client.read(packet, 100) && client.hasCargo() && client.stack(2).getCount() == 64
                        && client.stack(2).get(DataComponentTypes.CUSTOM_NAME) == null,
                "Visual snapshot lost a legacy stack or copied private components");
        for (int slot = 0; slot < 8; slot++) if (slot != 2)
            context.assertTrue(client.stack(slot).isEmpty(), "Non-lane inventory leaked into displayed cargo");
        packet.getCompound(FactoryBeltView.KEY).getByteArray("counts")[2] = 1;
        context.assertTrue(client.stack(2).getCount() == 64, "Client display retained mutable packet array aliases");
        long revision = server.revision();
        named.set(DataComponentTypes.CUSTOM_NAME, Text.literal("different private name"));
        context.assertTrue(!server.publish(identity, items, true) && server.revision() == revision,
                "An invisible component-only change produced another cargo snapshot");
        context.assertTrue(named.getCount() == 64 && named.get(DataComponentTypes.CUSTOM_NAME) != null,
                "Display publication mutated its real input stack");
        items.set(2, ItemStack.EMPTY);
        context.assertTrue(server.publish(identity, items, false) && client.read(server.packet(false), 101)
                        && !client.hasCargo(), "Empty-clearing snapshot left a departed cargo ghost");
        context.assertTrue(!server.publish(identity, items, false), "Unchanged empty belt kept publishing packets");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void animationNeedsConfirmedEmptyDestinationAndStaleIdentitiesCannotReappear(TestContext context) {
        var server = new FactoryBeltView(); var client = new FactoryBeltView();
        var items = inventory(); String identity = UUID.randomUUID().toString();
        items.set(2, new ItemStack(Items.IRON_INGOT, 5)); server.publish(identity, items, false);
        context.assertTrue(client.read(server.packet(true), 10), "Initial view was rejected");
        items.set(0, new ItemStack(Items.IRON_INGOT, 3)); items.set(2, new ItemStack(Items.IRON_INGOT, 2));
        server.publish(identity, items, true);
        context.assertTrue(client.read(server.packet(false), 11) && client.fromSlot(0) == 2
                        && client.receivedTick() == 11 && client.duration() == 6,
                "Confirmed adjacent same-lane move did not retain a bounded animation hint");
        context.assertTrue(!client.read(server.packet(false), 12) && client.receivedTick() == 11,
                "Duplicate update restarted animation");
        context.assertTrue(client.read(server.packet(true), 12) && client.fromSlot(0) == -1,
                "Equal initial snapshot could not snap an already known revision");
        items.set(0, new ItemStack(Items.IRON_INGOT, 4)); items.set(2, new ItemStack(Items.IRON_INGOT, 1));
        server.publish(identity, items, true);
        context.assertTrue(client.read(server.packet(false), 13) && client.fromSlot(0) == -1,
                "Count growth in an occupied destination invented a moving new stack");

        // Drop one intermediate update deliberately: authoritative cargo still updates, animation must snap.
        items.set(0, ItemStack.EMPTY); items.set(2, new ItemStack(Items.IRON_INGOT, 3)); server.publish(identity, items, false);
        items.set(0, new ItemStack(Items.IRON_INGOT, 2)); items.set(2, new ItemStack(Items.IRON_INGOT, 1)); server.publish(identity, items, true);
        context.assertTrue(client.read(server.packet(false), 14) && client.stack(0).getCount() == 2 && client.fromSlot(0) == -1,
                "Missing animation history discarded good current cargo or drew an unconfirmed move");
        NbtCompound oldIdentity = server.packet(true);
        var replacement = new FactoryBeltView(); replacement.publish(UUID.randomUUID().toString(), items, true);
        context.assertTrue(replacement.revision() > server.revision() && client.read(replacement.packet(false), 15)
                        && client.fromSlot(0) == -1 && !client.read(oldIdentity, 16),
                "Replacing a belt reused a revision or allowed an old identity to reappear");
        context.complete();
    }

    @GameTest(templateName = EMPTY_STRUCTURE, tickLimit = 100)
    public void malformedTypedOversizedAndStaleNbtIsRejectedAtomically(TestContext context) {
        var server = new FactoryBeltView(); var client = new FactoryBeltView();
        var items = inventory(); String identity = UUID.randomUUID().toString();
        items.set(0, new ItemStack(Items.IRON_INGOT)); server.publish(identity, items, false);
        context.assertTrue(client.read(server.packet(true), 20), "Could not initialize validation fixture");
        NbtCompound baseline = client.packet(true); long knownRevision = client.revision();
        items.set(0, new ItemStack(Items.IRON_INGOT, 2)); server.publish(identity, items, false);
        NbtCompound good = server.packet(false);
        List<Mutation> invalid = List.of(
                new Mutation("numeric coercion/version", nbt -> nbt.putByte("version", (byte) 1)),
                new Mutation("unknown version", nbt -> nbt.putInt("version", 2)),
                new Mutation("string identity", nbt -> nbt.putString("identity", identity)),
                new Mutation("short UUID", nbt -> nbt.putIntArray("identity", new int[3])),
                new Mutation("int revision", nbt -> nbt.putInt("revision", 1)),
                new Mutation("negative revision", nbt -> nbt.putLong("revision", -1)),
                new Mutation("zero revision", nbt -> nbt.putLong("revision", 0)),
                new Mutation("stale revision", nbt -> nbt.putLong("revision", knownRevision)),
                new Mutation("missing counts", nbt -> nbt.remove("counts")),
                new Mutation("wrong count type", nbt -> nbt.putIntArray("counts", new int[8])),
                new Mutation("short ids", nbt -> nbt.putIntArray("ids", new int[7])),
                new Mutation("oversized ids", nbt -> nbt.putIntArray("ids", new int[8192])),
                new Mutation("oversized counts", nbt -> nbt.putByteArray("counts", new byte[8192])),
                new Mutation("oversized origins", nbt -> nbt.putByteArray("from", new byte[8192])),
                new Mutation("negative item id", nbt -> nbt.getIntArray("ids")[0] = -1),
                new Mutation("unknown item id", nbt -> nbt.getIntArray("ids")[0] = Integer.MAX_VALUE),
                new Mutation("air with items", nbt -> nbt.getIntArray("ids")[0] = 0),
                new Mutation("negative count", nbt -> nbt.getByteArray("counts")[0] = -1),
                new Mutation("oversized stack", nbt -> nbt.getByteArray("counts")[0] = 65),
                new Mutation("zero count for item", nbt -> nbt.getByteArray("counts")[0] = 0),
                new Mutation("negative origin", nbt -> nbt.getByteArray("from")[0] = -2),
                new Mutation("cross-lane origin", nbt -> nbt.getByteArray("from")[0] = 1),
                new Mutation("outside origin", nbt -> nbt.getByteArray("from")[0] = 8),
                new Mutation("empty slot origin", nbt -> nbt.getByteArray("from")[1] = 3),
                new Mutation("wrong initial type", nbt -> nbt.putInt("initial", 1)),
                new Mutation("nonboolean initial", nbt -> nbt.putByte("initial", (byte) 2)),
                new Mutation("animated initial", nbt -> { nbt.putBoolean("initial", true); nbt.getByteArray("from")[0] = 2; }),
                new Mutation("extra component payload", nbt -> nbt.putString("components", "x".repeat(20_000)))
        );
        for (Mutation mutation : invalid) {
            NbtCompound corrupt = good.copy(); mutation.edit.accept(corrupt.getCompound(FactoryBeltView.KEY));
            context.assertTrue(!client.read(corrupt, 21) && client.packet(true).equals(baseline)
                            && client.revision() == knownRevision && client.receivedTick() == 20,
                    "Invalid display packet partially changed state: " + mutation.name);
        }
        NbtCompound wrongRoot = new NbtCompound(); wrongRoot.putString(FactoryBeltView.KEY, "not a compound");
        context.assertTrue(!client.read(wrongRoot, 21) && !client.read(good, -1)
                        && client.packet(true).equals(baseline), "Malformed root or local time altered the display");
        context.assertTrue(client.read(good, 22) && client.stack(0).getCount() == 2,
                "Rejected malformed updates poisoned acceptance of the next valid snapshot");
        context.complete();
    }

    private static DefaultedList<ItemStack> inventory() { return DefaultedList.ofSize(27, ItemStack.EMPTY); }
    private record Mutation(String name, Consumer<NbtCompound> edit) { }
}
