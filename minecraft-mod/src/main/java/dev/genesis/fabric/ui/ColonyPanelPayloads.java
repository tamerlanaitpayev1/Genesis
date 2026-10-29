package dev.genesis.fabric.ui;

import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;

/** Bounded, typed actions. The client never sends inventory, JSON, commands or save paths. */
public final class ColonyPanelPayloads {
    public static final int MAX_SNAPSHOT_CHARS = 32_768;
    public static final int READ = 0, START = 1, PAUSE = 2, RESUME = 3, DEVELOP = 4,
            SAVE = 5, INPUT = 6, OUTPUT = 7, QUARRY = 8, SAWMILL = 9, SMELTER = 10, ESTABLISH = 11, AUTONOMY = 12;
    private ColonyPanelPayloads() { }
    public record Request(int sequence, int action, BlockPos target) implements CustomPayload {
        public static final Id<Request> ID = new Id<>(Identifier.of("genesis", "colony_panel_request"));
        public static final PacketCodec<RegistryByteBuf, Request> CODEC = PacketCodec.of(
                (value, buf) -> { buf.writeVarInt(value.sequence); buf.writeVarInt(value.action); buf.writeBlockPos(value.target); },
                buf -> new Request(buf.readVarInt(), buf.readVarInt(), buf.readBlockPos()));
        public Request { target = target.toImmutable(); }
        @Override public Id<? extends CustomPayload> getId() { return ID; }
    }
    public record Snapshot(int sequence, boolean open, String json) implements CustomPayload {
        public static final Id<Snapshot> ID = new Id<>(Identifier.of("genesis", "colony_panel_snapshot"));
        public static final PacketCodec<RegistryByteBuf, Snapshot> CODEC = PacketCodec.of(
                (value, buf) -> { buf.writeVarInt(value.sequence); buf.writeBoolean(value.open); buf.writeString(value.json, MAX_SNAPSHOT_CHARS); },
                buf -> new Snapshot(buf.readVarInt(), buf.readBoolean(), buf.readString(MAX_SNAPSHOT_CHARS)));
        public Snapshot { if (json == null || json.length() > MAX_SNAPSHOT_CHARS) throw new IllegalArgumentException("Oversized colony view"); }
        @Override public Id<? extends CustomPayload> getId() { return ID; }
    }
}
