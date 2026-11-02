package dev.genesis.fabric.live;

import java.util.Locale;

/** Stable display labels; the durable resident ID and task remain unchanged. Original name list in lang assets. */
public final class ResidentNames {
    private ResidentNames() { }
    public static String key(String id) {
        int index;
        try { index = Integer.parseInt(id.substring("resident-".length())) - 1; }
        catch (RuntimeException exception) { index = id.hashCode(); }
        return "genesis.resident.name." + Math.floorMod(index, 16);
    }
    public static String activityKey(String activity) {
        if (activity == null || activity.isBlank()) return "genesis.activity.idle";
        String first = activity.split(" ", 2)[0].toUpperCase(Locale.ROOT);
        return "genesis.activity." + switch (first) {
            case "REPAIR" -> "repair";
            case "IDLE" -> "idle";
            case "EAT", "AGENT_EAT_CARRIED", "TAKE_FOOD" -> "eat";
            case "DRINK" -> "drink";
            case "REST", "SLEEP" -> "rest";
            case "FLEE" -> "flee";
            case "CHILD_FOLLOW" -> "child_follow";
            case "TAKE_CHILD_FOOD", "FEED_CHILD" -> "care";
            case "TAKE_AID_FOOD" -> "aid_pickup";
            case "FEED_ADULT" -> "aid_delivery";
            case "TAKE_ESTATE" -> "estate";
            case "WOOD", "BERRIES", "LEAVES", "WHEAT", "SEEDS", "CHOP", "HARVEST", "MINE", "QUARRY" -> "harvest";
            case "DEPOSIT", "ARRIVE", "HAUL_TAKE", "HAUL_DEPOSIT", "TAKE_LOG", "TAKE_BUILD", "TAKE_RECIPE",
                    "TAKE_SAPLING", "TAKE_SEED", "TAKE_BERRY", "TAKE_HOE", "TAKE_AXE", "TAKE_PICKAXE", "TAKE_TOOL",
                    "TAKE_FURNACE", "TAKE_MOVE_BUILD", "TAKE_MECHANICAL" -> "haul";
            case "PLACE_FURNACE", "PLACE_MOVE_BUILD", "PLACE_MECHANICAL" -> "build";
            case "TILL", "PLANT_BERRY" -> "farm";
            default -> first.contains("BUILD") ? "build" : first.contains("PLANT") || first.contains("SEED") || first.contains("FARM")
                    || first.contains("HOE") ? "farm" : first.contains("CRAFT") || first.contains("SMELT") || first.contains("SAW")
                    || first.contains("TOOL") ? "craft" : "work";
        };
    }

    /** Display-only precedence: a stopped controller must not advertise unfinished work as active. */
    public static String activityKey(String task, String lastDecision, boolean paused, String waiting) {
        if (paused) return "genesis.activity.paused";
        if ("waiting for loaded chunks".equals(waiting)) return "genesis.activity.waiting_chunks";
        if ("waiting for entity-ticking chunks".equals(waiting)) return "genesis.activity.waiting_entities";
        String activity = activityKey(task);
        if (!activity.equals("genesis.activity.idle")) return activity;
        // An active task takes priority over its historical decision. Unknown idle reasons
        // remain neutral; lack of a task does not prove that crops are growing or food exists.
        return switch (decisionTextKey(lastDecision)) {
            case "genesis.reason.surveying" -> "genesis.activity.surveying";
            case "genesis.reason.bootstrap" -> "genesis.activity.waiting_bootstrap";
            case "genesis.reason.no_reachable_work" -> "genesis.activity.waiting_resources";
            case "genesis.reason.relocation_site", "genesis.reason.relocation_route" -> "genesis.activity.waiting_route";
            case "genesis.reason.caregiver_food", "genesis.reason.newborn" -> "genesis.activity.waiting_care";
            default -> activity;
        };
    }

    /** Only exact controller phrases are localized. Empty means retain the original reason text. */
    public static String decisionTextKey(String reason) {
        if (reason == null) return "";
        return switch (reason) {
            case "waiting for loaded chunks", "genesis.reason.waiting_chunks" -> "genesis.reason.waiting_chunks";
            case "waiting for entity-ticking chunks", "genesis.reason.waiting_entities" -> "genesis.reason.waiting_entities";
            case "Surveying loaded terrain for food, water and materials", "genesis.reason.surveying" -> "genesis.reason.surveying";
            case "Waiting for workshop or first farm tool; optional construction deferred", "genesis.reason.bootstrap" -> "genesis.reason.bootstrap";
            case "No reachable work or materials; inspect local resources and planned sites", "genesis.reason.no_reachable_work" -> "genesis.reason.no_reachable_work";
            case "Relocation waits for the building site to be available", "genesis.reason.relocation_site" -> "genesis.reason.relocation_site";
            case "No accessible route to the relocation building site", "genesis.reason.relocation_route" -> "genesis.reason.relocation_route";
            case "Waiting for a caregiver to deliver food", "genesis.reason.caregiver_food" -> "genesis.reason.caregiver_food";
            case "Staying near caregivers", "genesis.reason.near_caregivers" -> "genesis.reason.near_caregivers";
            case "Born into the physical settlement; needs care", "genesis.reason.newborn" -> "genesis.reason.newborn";
            case "Arrived without an assigned profession", "genesis.reason.arrived" -> "genesis.reason.arrived";
            case "Accepted a nearby offer of food; waiting briefly for delivery", "genesis.reason.adult_aid_wait" -> "genesis.reason.adult_aid_wait";
            case "Adult aid cancelled; carried food retained", "genesis.reason.adult_aid_cancelled" -> "genesis.reason.adult_aid_cancelled";
            case "Adult aid recipient or store unavailable; no items removed", "genesis.reason.adult_aid_unavailable" -> "genesis.reason.adult_aid_unavailable";
            case "Adult declined or unavailable; food retained", "genesis.reason.adult_aid_declined" -> "genesis.reason.adult_aid_declined";
            case "No communal meal available", "genesis.reason.adult_aid_no_food" -> "genesis.reason.adult_aid_no_food";
            case "genesis.reason.adult_aid_offer" -> "genesis.reason.adult_aid_offer";
            default -> "";
        };
    }
}
