package dev.genesis.ai;

import dev.genesis.core.agent.WorldAgentProtocol.Position;
import java.util.Objects;

/** Evaluator-only single-cell provenance. Identical Minecraft item stacks are NOT individually tagged. */
final class RenewalFoodLedgerV1 {
    static final String CONTRACT = "berry-ledger-v1-single-cell-all-prior-stock-exhausted-no-FIFO-no-stack-tags";
    static final double USEFUL_RELIEF = 5;
    private final Position plot;
    private final int initial;
    private int stock, produced, planted, eaten, usefulMeals, wastedMeals, provenMeals, harvestCount;
    private double usefulRelief, provenRelief;
    private long lastMutation, plantedSequence;
    private boolean plantPresent, policyPlanted, certifiedStock;

    RenewalFoodLedgerV1(Position plot, int initialStock, boolean providedBush) {
        this.plot = Objects.requireNonNull(plot);
        if (initialStock < 0 || initialStock > 64) throw new IllegalArgumentException("Bounded initial berries required");
        initial = stock = initialStock; plantPresent = providedBush;
    }
    private RenewalFoodLedgerV1(Snapshot state) {
        Objects.requireNonNull(state); if (!CONTRACT.equals(state.contract())) throw new IllegalArgumentException("Wrong ledger contract");
        plot = Objects.requireNonNull(state.plot()); initial = state.initial(); stock = state.stock(); produced = state.produced();
        planted = state.planted(); eaten = state.eaten(); usefulMeals = state.usefulMeals(); wastedMeals = state.wastedMeals();
        provenMeals = state.provenMeals(); usefulRelief = state.usefulRelief(); provenRelief = state.provenRelief();
        lastMutation = state.lastMutation(); plantedSequence = state.plantedSequence(); plantPresent = state.plantPresent();
        policyPlanted = state.policyPlanted(); certifiedStock = state.certifiedStock(); harvestCount = state.harvestCount();
        validate();
    }
    static RenewalFoodLedgerV1 restore(Snapshot state) { return new RenewalFoodLedgerV1(state); }

    void plant(Position target, long sequence) {
        preflight(target, sequence);
        if (plantPresent || stock < 1) throw new IllegalStateException("Plant requires empty plot and paid berry");
        stock--; planted++; plantPresent = policyPlanted = true; plantedSequence = sequence;
        harvestCount = 0; certifiedStock = false; lastMutation = sequence; validate();
    }
    void harvest(Position target, long sequence) {
        preflight(target, sequence); if (!plantPresent) throw new IllegalStateException("No plant lineage");
        if (stock > 28 * 64 - 2 || produced > 32_768 - 2) throw new IllegalStateException("Harvest exceeds finite ledger capacity");
        harvestCount++;
        // Empty cargo AND barrel before the qualifying harvest prove every resulting berry is new.
        // Any harvest while old stock remains invalidates all attribution, even if it undercounts.
        certifiedStock = stock == 0 && policyPlanted && harvestCount >= 2;
        stock += 2; produced += 2; lastMutation = sequence; validate();
    }
    void eat(long sequence, double actualRelief) {
        preflight(plot, sequence);
        if (stock < 1 || eaten >= 32_768 || !Double.isFinite(actualRelief) || actualRelief < 0 || actualRelief > 35)
            throw new IllegalStateException("One real paid berry meal and clamped relief required");
        boolean useful = actualRelief >= USEFUL_RELIEF;
        if (useful) { usefulMeals++; usefulRelief += actualRelief; }
        else wastedMeals++;
        if (certifiedStock && useful) { provenMeals++; provenRelief += actualRelief; }
        stock--; eaten++; if (stock == 0) certifiedStock = false;
        lastMutation = sequence; validate();
    }
    void verifyStock(int cargo, int store) {
        if (cargo < 0 || cargo > 64 || store < 0 || store > 27 * 64 || cargo + store != stock)
            throw new IllegalStateException("Cargo/barrel conservation or exhaustion proof failed");
        validate();
    }
    private void preflight(Position target, long sequence) {
        if (!plot.equals(target) || sequence <= lastMutation || sequence > 1_000_000)
            throw new IllegalArgumentException("Wrong cell or repeated/nonmonotonic mutation sequence");
    }
    record Snapshot(String contract, Position plot, int initial, int stock, int produced, int planted, int eaten,
                    int usefulMeals, int wastedMeals, int provenMeals, double usefulRelief, double provenRelief,
                    long lastMutation, long plantedSequence, boolean plantPresent, boolean policyPlanted,
                    boolean certifiedStock, int harvestCount) { }
    Snapshot snapshot() {
        return new Snapshot(CONTRACT, plot, initial, stock, produced, planted, eaten, usefulMeals, wastedMeals, provenMeals,
                usefulRelief, provenRelief, lastMutation, plantedSequence, plantPresent, policyPlanted, certifiedStock, harvestCount);
    }
    private void validate() {
        int[] counts = {initial, stock, produced, planted, eaten, usefulMeals, wastedMeals, provenMeals, harvestCount};
        for (int count : counts) if (count < 0 || count > 32_768) throw new IllegalArgumentException("Unbounded ledger count");
        if (initial > 64 || stock > 28 * 64 || planted > 1 || initial + produced != stock + planted + eaten
                || produced != 2 * harvestCount || usefulMeals + wastedMeals != eaten || provenMeals > usefulMeals
                || !Double.isFinite(usefulRelief) || !Double.isFinite(provenRelief) || usefulRelief < usefulMeals * USEFUL_RELIEF
                || usefulRelief > usefulMeals * 35.0 || provenRelief < provenMeals * USEFUL_RELIEF || provenRelief > usefulRelief
                || provenRelief > provenMeals * 35.0 || lastMutation < 0 || lastMutation > 1_000_000
                || plantedSequence < 0 || plantedSequence > lastMutation || policyPlanted != (plantedSequence > 0)
                || policyPlanted != (planted == 1) || policyPlanted && !plantPresent
                || !plantPresent && (harvestCount != 0 || produced != 0)
                || lastMutation < (long) planted + harvestCount + eaten
                || provenMeals + (certifiedStock ? stock : 0) > Math.max(0, produced - 2)
                || certifiedStock && (stock == 0 || stock > 2 || !policyPlanted || harvestCount < 2)
                || provenMeals > 0 && (!policyPlanted || harvestCount < 2)) throw new IllegalArgumentException("Inconsistent berry ledger");
    }
}
