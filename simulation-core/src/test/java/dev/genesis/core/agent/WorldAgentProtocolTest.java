package dev.genesis.core.agent;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class WorldAgentProtocolTest {
    private static final Position HOME = new Position(12, 64, -8);
    private static final Needs NEEDS = new Needs(10, 20, 30, 100);

    private static Observation observation(Map<String, Integer> cargo, List<SeenBlock> blocks) {
        return new Observation("world-session:1", "resident-1", 0, 1, HOME, NEEDS, cargo, blocks, "");
    }

    @Test
    void observationRetainsAnImmutableSnapshotOfBothCollections() {
        var cargo = new HashMap<>(Map.of("minecraft:oak_log", 4));
        var seen = new SeenBlock(new Position(13, 64, -8), "minecraft:oak_log");
        var blocks = new ArrayList<>(List.of(seen));
        var observation = observation(cargo, blocks);
        cargo.clear(); cargo.put("minecraft:diamond", 99); blocks.clear();
        assertEquals(Map.of("minecraft:oak_log", 4), observation.cargo());
        assertEquals(List.of(seen), observation.blocks());
        assertThrows(UnsupportedOperationException.class, () -> observation.cargo().put("minecraft:stone", 1));
        assertThrows(UnsupportedOperationException.class, () -> observation.blocks().add(seen));
    }

    @Test
    void observationsHaveHardLimitsButPermitEmptyAndFullLocalViews() {
        var cargo = new HashMap<String, Integer>();
        var blocks = new ArrayList<SeenBlock>();
        assertEquals("", observation(cargo, blocks).activeTask());
        for (int i = 0; i < MAX_BLOCKS; i++) blocks.add(new SeenBlock(new Position(i, 64, 0), "minecraft:stone"));
        for (int i = 0; i < MAX_CARGO_KINDS; i++) cargo.put("genesis:item_" + i, i + 1);
        assertEquals(64, observation(cargo, blocks).blocks().size());
        assertEquals(64, observation(cargo, blocks).cargo().size());
        blocks.add(new SeenBlock(HOME, "minecraft:air"));
        assertThrows(IllegalArgumentException.class, () -> observation(cargo, blocks));
        blocks.removeLast(); cargo.put("genesis:extra", 1);
        assertThrows(IllegalArgumentException.class, () -> observation(cargo, blocks));
    }

    @Test
    void namespacedResourceIdsAndPositiveCargoCountsAreRequired() {
        for (String invalid : List.of("stone", "Minecraft:stone", ":stone", "minecraft:", "minecraft:oak log", "g:" + "a".repeat(127))) {
            assertThrows(IllegalArgumentException.class, () -> new SeenBlock(HOME, invalid));
            assertThrows(IllegalArgumentException.class, () -> observation(Map.of(invalid, 1), List.of()));
        }
        for (int invalid : new int[]{0, -1, Integer.MIN_VALUE})
            assertThrows(IllegalArgumentException.class, () -> observation(Map.of("minecraft:stone", invalid), List.of()));
        String boundary = "g:" + "a".repeat(MAX_RESOURCE_ID_LENGTH - 2);
        assertEquals(boundary, new SeenBlock(HOME, boundary).blockId());
        assertEquals(Integer.MAX_VALUE, observation(Map.of(boundary, Integer.MAX_VALUE), List.of()).cargo().get(boundary));
    }

    @Test
    void nullOrPartiallyMissingObservationsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> new SeenBlock(null, "minecraft:stone"));
        assertThrows(IllegalArgumentException.class, () -> new SeenBlock(HOME, null));
        assertThrows(IllegalArgumentException.class, () -> observation(null, List.of()));
        assertThrows(IllegalArgumentException.class, () -> observation(Map.of(), null));
        var cargo = new HashMap<String, Integer>(); cargo.put("minecraft:stone", null);
        assertThrows(IllegalArgumentException.class, () -> observation(cargo, List.of()));
        cargo.clear(); cargo.put(null, 1);
        assertThrows(IllegalArgumentException.class, () -> observation(cargo, List.of()));
        var blocks = new ArrayList<SeenBlock>(); blocks.add(null);
        assertThrows(IllegalArgumentException.class, () -> observation(Map.of(), blocks));
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "r", 0, 1, null, NEEDS, Map.of(), List.of(), ""));
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "r", 0, 1, HOME, null, Map.of(), List.of(), ""));
    }

    @Test
    void needChannelsRejectNaNInfinityAndOutOfRangeValuesIndividually() {
        assertDoesNotThrow(() -> new Needs(0, 100, 0, 100));
        for (double invalid : new double[]{Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, -0.01, 100.01}) {
            assertThrows(IllegalArgumentException.class, () -> new Needs(invalid, 0, 0, 100));
            assertThrows(IllegalArgumentException.class, () -> new Needs(0, invalid, 0, 100));
            assertThrows(IllegalArgumentException.class, () -> new Needs(0, 0, invalid, 100));
            assertThrows(IllegalArgumentException.class, () -> new Needs(0, 0, 0, invalid));
        }
    }

    @Test
    void positionsCannotWrapWhenRepresentedAsMinecraftBlockCoordinates() {
        assertDoesNotThrow(() -> new Position(-30_000_000, -2048, 29_999_999));
        assertDoesNotThrow(() -> new Position(29_999_999, 2047, -30_000_000));
        for (int invalid : new int[]{Integer.MIN_VALUE, -30_000_001, 30_000_000, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new Position(invalid, 64, 0));
            assertThrows(IllegalArgumentException.class, () -> new Position(0, 64, invalid));
        }
        for (int invalid : new int[]{Integer.MIN_VALUE, -2049, 2048, Integer.MAX_VALUE})
            assertThrows(IllegalArgumentException.class, () -> new Position(0, invalid, 0));
    }

    @Test
    void originalActionsKeepTheirTargetShapeAndFourArgumentConstructor() {
        var targeted = Set.of(Kind.MOVE, Kind.HARVEST, Kind.DRINK, Kind.EAT, Kind.DEPOSIT);
        for (Kind kind : List.of(Kind.WAIT, Kind.CANCEL, Kind.MOVE, Kind.HARVEST, Kind.DRINK, Kind.EAT, Kind.DEPOSIT, Kind.REST)) {
            Position valid = targeted.contains(kind) ? HOME : null;
            Position invalid = targeted.contains(kind) ? null : HOME;
            assertEquals(valid, new Intent("token", 1, kind, valid).target());
            assertEquals(new Intent("token", 1, kind, valid), new Intent("token", 1, kind, valid, "", 0));
            assertThrows(IllegalArgumentException.class, () -> new Intent("token", 1, kind, invalid));
            assertThrows(IllegalArgumentException.class, () -> new Intent("token", 1, kind, valid, null, 0));
            assertThrows(IllegalArgumentException.class, () -> new Intent("token", 1, kind, valid, "minecraft:stone", 0));
            for (int count : new int[]{-1, 1, 64, Integer.MAX_VALUE})
                assertThrows(IllegalArgumentException.class, () -> new Intent("token", 1, kind, valid, "", count));
        }
        assertThrows(IllegalArgumentException.class, () -> new Intent("token", 1, null, null));
    }

    @Test
    void withdrawalRequiresAContainerTargetAndOneBoundedItemQuantity() {
        for (int count : new int[]{1, MAX_WITHDRAW_COUNT}) {
            var intent = new Intent("token", 1, Kind.WITHDRAW, HOME, "minecraft:oak_log", count);
            assertEquals(count, intent.count()); assertEquals(HOME, intent.target());
            assertEquals("minecraft:oak_log", intent.resourceId());
        }
        for (int count : new int[]{Integer.MIN_VALUE, -1, 0, MAX_WITHDRAW_COUNT + 1, Integer.MAX_VALUE})
            assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.WITHDRAW, HOME, "minecraft:oak_log", count));
        assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.WITHDRAW, null, "minecraft:oak_log", 1));
    }

    @Test
    void craftingIsOneNamedRecipeExecutionWithAnOptionalStation() {
        var hand = new Intent("t", 1, Kind.CRAFT, null, "minecraft:oak_planks", 1);
        var station = new Intent("t", 2, Kind.CRAFT, HOME, "minecraft:wooden_pickaxe", 1);
        assertNull(hand.target()); assertEquals(HOME, station.target());
        assertEquals("minecraft:oak_planks", hand.resourceId());
        // A smelting recipe already names its paid batch size; count remains one execution.
        assertEquals(1, new Intent("t", 3, Kind.CRAFT, HOME, "genesis:smelt_iron_8", 1).count());
        for (int count : new int[]{Integer.MIN_VALUE, -1, 0, 2, 64, Integer.MAX_VALUE}) {
            assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.CRAFT, null, "minecraft:oak_planks", count));
            assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.CRAFT, HOME, "minecraft:oak_planks", count));
        }
    }

    @Test
    void placementNamesExactlyOneBlockAtAnExplicitTarget() {
        var intent = new Intent("t", 1, Kind.PLACE, HOME, "minecraft:crafting_table", 1);
        assertEquals(HOME, intent.target()); assertEquals("minecraft:crafting_table", intent.resourceId());
        assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.PLACE, null, "minecraft:crafting_table", 1));
        for (int count : new int[]{Integer.MIN_VALUE, -1, 0, 2, 64, Integer.MAX_VALUE})
            assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, Kind.PLACE, HOME, "minecraft:crafting_table", count));
    }

    @Test
    void parameterizedActionsCannotSmuggleMissingMalformedOrOversizedIds() {
        for (Kind kind : List.of(Kind.WITHDRAW, Kind.CRAFT, Kind.PLACE)) {
            for (String invalid : new String[]{null, "", "stone", "Minecraft:stone", ":stone", "minecraft:", "minecraft:oak log",
                    "minecraft:stone\n", "minecraft:stone\u0000", " minecraft:stone", "minecraft:stone ", "g:" + "a".repeat(127)})
                assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, kind, HOME, invalid, 1));
            assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, kind, HOME));
            String boundary = "g:" + "a".repeat(MAX_RESOURCE_ID_LENGTH - 2);
            assertEquals(boundary, new Intent("t", 1, kind, HOME, boundary, 1).resourceId());
        }
        assertThrows(IllegalArgumentException.class, () -> new Intent("t", 1, null, HOME, "minecraft:stone", 1));
    }

    @Test
    void intentSequencesArePositiveAndAcknowledgementsAllowAnInitialRejection() {
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "r", -1, 1, HOME, NEEDS, Map.of(), List.of(), ""));
        for (long sequence : new long[]{Long.MIN_VALUE, -1, 0}) {
            assertThrows(IllegalArgumentException.class, () -> new Observation("t", "r", 0, sequence, HOME, NEEDS, Map.of(), List.of(), ""));
            assertThrows(IllegalArgumentException.class, () -> new Intent("t", sequence, Kind.WAIT, null));
            assertThrows(IllegalArgumentException.class, () -> new Submission(true, "queued", sequence));
            if (sequence < 0) assertThrows(IllegalArgumentException.class, () -> new Submission(false, "stale", sequence));
        }
        assertEquals(Long.MAX_VALUE, new Intent("t", Long.MAX_VALUE, Kind.CANCEL, null).sequence());
        assertEquals(Long.MAX_VALUE, new Observation("t", "r", Long.MAX_VALUE, 1, HOME, NEEDS, Map.of(), List.of(), "").tick());
        assertTrue(new Submission(true, "queued", 1).accepted());
        assertFalse(new Submission(false, "target_unseen", 1).accepted());
        assertEquals(0, new Submission(false, "target_unseen", 0).sequence());
    }

    @Test
    void messageTextHasExplicitSizeLimitsWithoutSilentlyTruncatingIt() {
        String token = "t".repeat(MAX_TOKEN_LENGTH), resident = "r".repeat(MAX_RESIDENT_ID_LENGTH);
        String task = "x".repeat(MAX_TASK_LENGTH), reason = "x".repeat(MAX_REASON_LENGTH);
        var bounded = new Observation(token, resident, 0, 1, HOME, NEEDS, Map.of(), List.of(), task);
        assertEquals(token, bounded.token()); assertEquals(resident, bounded.residentId()); assertEquals(task, bounded.activeTask());
        assertEquals(reason, new Submission(false, reason, 1).reason());
        assertThrows(IllegalArgumentException.class, () -> new Intent(token + "x", 1, Kind.WAIT, null));
        assertThrows(IllegalArgumentException.class, () -> new Observation(token + "x", resident, 0, 1, HOME, NEEDS, Map.of(), List.of(), task));
        assertThrows(IllegalArgumentException.class, () -> new Observation(token, resident + "x", 0, 1, HOME, NEEDS, Map.of(), List.of(), task));
        assertThrows(IllegalArgumentException.class, () -> new Observation(token, resident, 0, 1, HOME, NEEDS, Map.of(), List.of(), task + "x"));
        assertThrows(IllegalArgumentException.class, () -> new Submission(false, reason + "x", 1));
    }

    @Test
    void opaqueTextRejectsBlankPaddedAndControlCharacterValues() {
        for (String invalid : new String[]{null, "", " ", " padded", "padded ", "line\nbreak", "nul\u0000byte", "bidi\u202etext", "broken\ud800"}) {
            assertThrows(IllegalArgumentException.class, () -> new Intent(invalid, 1, Kind.WAIT, null));
            assertThrows(IllegalArgumentException.class, () -> new Submission(false, invalid, 1));
            assertThrows(IllegalArgumentException.class, () -> new Observation("t", invalid, 0, 1, HOME, NEEDS, Map.of(), List.of(), ""));
            if (!"".equals(invalid))
                assertThrows(IllegalArgumentException.class, () -> new Observation("t", "r", 0, 1, HOME, NEEDS, Map.of(), List.of(), invalid));
        }
        assertEquals("ожидание", new Observation("t", "r", 0, 1, HOME, NEEDS, Map.of(), List.of(), "ожидание").activeTask());
    }

    @Test
    void cropStatePropertiesAreAnImmutableBoundedPartOfTheObservation() {
        var properties = new HashMap<>(Map.of("age", "7"));
        var crop = new SeenBlock(HOME, "minecraft:wheat", properties);
        properties.put("age", "0");
        assertEquals(Map.of("age", "7"), observation(Map.of(), List.of(crop)).blocks().getFirst().properties());
        assertThrows(UnsupportedOperationException.class, () -> crop.properties().put("age", "0"));
        assertTrue(new SeenBlock(HOME, "minecraft:stone").properties().isEmpty());
        properties.clear();
        for (int i = 0; i < MAX_BLOCK_PROPERTIES; i++) properties.put("property" + i, "v".repeat(MAX_PROPERTY_LENGTH));
        assertEquals(16, new SeenBlock(HOME, "minecraft:wheat", properties).properties().size());
        properties.put("extra", "1");
        assertThrows(IllegalArgumentException.class, () -> new SeenBlock(HOME, "minecraft:wheat", properties));
        for (String invalid : List.of("", "bad\nvalue", "x".repeat(MAX_PROPERTY_LENGTH + 1))) {
            assertThrows(IllegalArgumentException.class, () -> new SeenBlock(HOME, "minecraft:wheat", Map.of(invalid, "1")));
            assertThrows(IllegalArgumentException.class, () -> new SeenBlock(HOME, "minecraft:wheat", Map.of("age", invalid)));
        }
        assertThrows(IllegalArgumentException.class, () -> new SeenBlock(HOME, "minecraft:wheat", null));
        properties.clear(); properties.put("age", null);
        assertThrows(IllegalArgumentException.class, () -> new SeenBlock(HOME, "minecraft:wheat", properties));
    }

    @Test
    void feedbackReportsActionSourceAndOutcomeWithoutClaimingAcknowledgementIsCompletion() {
        assertEquals(new Feedback("BASELINE", 0, "NONE", ""), observation(Map.of(), List.of()).feedback());
        for (String source : List.of("BASELINE", "AGENT", "OPERATOR")) {
            for (String status : List.of("NONE", "ACCEPTED", "COMPLETED", "CANCELLED", "REJECTED")) {
                var feedback = new Feedback(source, 1, status, "local result");
                var view = new Observation("t", "r", 0, 2, HOME, NEEDS, Map.of(), List.of(), "", feedback);
                assertEquals(feedback, view.feedback());
            }
        }
        var accepted = new Feedback("AGENT", 7, "ACCEPTED", "queued");
        var completed = new Feedback("AGENT", 7, "COMPLETED", "arrived");
        assertNotEquals(accepted, completed);
        assertEquals(accepted.sequence(), completed.sequence());
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "r", 0, 1, HOME, NEEDS, Map.of(), List.of(), "", null));
    }

    @Test
    void invalidFeedbackMetadataCannotEnterAnObservation() {
        for (String invalid : new String[]{null, "", "MODEL", "agent", "x".repeat(300)}) {
            assertThrows(IllegalArgumentException.class, () -> new Feedback(invalid, 0, "NONE", ""));
            assertThrows(IllegalArgumentException.class, () -> new Feedback("AGENT", 0, invalid, ""));
        }
        assertThrows(IllegalArgumentException.class, () -> new Feedback("AGENT", -1, "REJECTED", ""));
        assertEquals(256, new Feedback("AGENT", 0, "NONE", "x".repeat(MAX_FEEDBACK_DETAIL_LENGTH)).detail().length());
        for (String invalid : new String[]{null, "line\nbreak", "bidi\u202etext", "broken\ud800", "x".repeat(MAX_FEEDBACK_DETAIL_LENGTH + 1)})
            assertThrows(IllegalArgumentException.class, () -> new Feedback("AGENT", 1, "REJECTED", invalid));
    }

    @Test
    void observationExposesOnlyTheOwnersNonfutureHistoryAndOldConstructorsRemainEmpty() {
        Observation original = observation(Map.of(), List.of());
        assertEquals(AgentExperience.empty("resident-1"), original.memory());
        var accepted = new AgentExperience.Body(0, HOME, NEEDS, Map.of());
        var pending = AgentExperience.begin(original.memory(), original,
                new Intent(original.token(), 1, Kind.WAIT, null), "model", accepted);
        var finished = AgentExperience.finish(pending, 1,
                new AgentExperience.Body(2, HOME, NEEDS, Map.of()), "COMPLETED");
        var feedback = new Feedback("AGENT", 1, "COMPLETED", "");
        var current = new Observation("new-lease", "resident-1", 3, 2, HOME, NEEDS,
                Map.of(), List.of(), "IDLE", feedback, finished);
        assertSame(finished, current.memory());
        assertEquals(AgentExperience.empty("resident-1"), new Observation("t", "resident-1", 3, 2,
                HOME, NEEDS, Map.of(), List.of(), "IDLE", feedback).memory());
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "resident-2", 3, 2,
                HOME, NEEDS, Map.of(), List.of(), "IDLE", feedback, finished));
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "resident-1", 1, 2,
                HOME, NEEDS, Map.of(), List.of(), "IDLE", feedback, finished));
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "resident-1", 3, 1,
                HOME, NEEDS, Map.of(), List.of(), "IDLE", feedback, finished));
        assertThrows(IllegalArgumentException.class, () -> new Observation("t", "resident-1", 3, 2,
                HOME, NEEDS, Map.of(), List.of(), "IDLE", feedback, null));
    }
}
