package dev.genesis.ai;

import dev.genesis.core.agent.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static dev.genesis.ai.P3PreflightSupport.*;

/** Exactly27 reused-development policy trajectories; no fitting, fresh cohorts or automatic training. */
public final class P3DevelopmentPreflight {
    static final String PROTOCOL = "p3-development-preflight-v1-27-clock600-native-parity-bound-20261030";
    static final String CONTROLLER = "p3-dev-fixed:" + PRIOR_SHA;
    static final long MAX_OUTPUT = 64L * 1024 * 1024, MAX_TRACE = 56L * 1024 * 1024;
    static final int MAX_ROW_BYTES = 8192;
    private P3DevelopmentPreflight() { }

    public static void main(String[] args) throws IOException { run(args, System.out); }
    static void run(String[] args, PrintStream output) throws IOException {
        var flags = options(args); Path root = Path.of("").toAbsolutePath().normalize().toRealPath();
        if (!Files.isRegularFile(root.resolve("settings.gradle"))) throw new IOException("Run only from project root");
        if (Runtime.getRuntime().maxMemory() > 256L * 1024 * 1024 || Runtime.getRuntime().availableProcessors() > 2)
            throw new IllegalArgumentException("Preflight requires at most256MiB heap and2 active processors");
        Path priorPath = local(root, required(flags, "--prior")), destination = local(root, required(flags, "--out"));
        if (!PRIOR_SHA.equals(required(flags, "--expected-prior-sha256"))) throw new IllegalArgumentException("Only the frozen zero-suffix V4 prior is allowed");
        byte[] priorBytes = boundedRead(priorPath, AgentPolicy.MAX_MODEL_BYTES);
        var prior = CandidatePolicyV4.decode(new String(priorBytes, StandardCharsets.UTF_8));
        if (!PRIOR_SHA.equals(hashBytes(priorBytes)) || !PRIOR_SHA.equals(prior.sha256())) throw new IOException("Pinned prior bytes differ");
        Path parityPath = local(root, required(flags, "--parity-verification")); byte[] parity = boundedRead(parityPath, 8192);
        if (!hashBytes(parity).equals(required(flags, "--parity-sha256"))) throw new IOException("Native prerequisite verification hash differs");
        var parityFields = requireParity(parity);
        var loadedClassHashes = bytecodeHashes();
        if (!loadedClassHashes.get(BerryGrowthClockV1.class.getName()).equals(parityFields.get("growthHelperClassResourceSha256")))
            throw new IOException("Native prerequisite used a different shared growth helper class");
        Path nativeTracePath = local(root, parityPath.getParent().resolve("observed-growth-and-actions.ndjson").toString());
        byte[] nativeTrace = boundedRead(nativeTracePath, 256 * 1024);
        if (!hashBytes(nativeTrace).equals(parityFields.get("traceSha256")) || nativeTrace.length != Long.parseLong(parityFields.get("traceBytes")))
            throw new IOException("Native prerequisite trace differs from completed verification");
        if (Files.exists(destination)) throw new IOException("Output exists; retain every previous attempt");
        Files.createDirectories(destination.getParent()); Files.createDirectory(destination);
        var writer = new Evidence(destination); var completed = new ArrayList<Episode>(); var metrics = new ArrayList<Map<String,Object>>();
        List<String> uniformPrefix = new ArrayList<>();
        try {
            var protocol = declaration();
            writer.file("protocol.json", json(protocol)); writer.file("prior-model.txt", prior.encode());
            writer.file("native-parity-verification.json", new String(parity, StandardCharsets.UTF_8));
            writer.file("native-parity-source.ndjson", new String(nativeTrace, StandardCharsets.UTF_8));
            writer.file("provenance.json", json(map("protocolHash", hash(protocol), "priorHash", prior.sha256(),
                    "priorPath", root.relativize(priorPath).toString(), "nativeParityVerificationPath", root.relativize(parityPath).toString(),
                    "nativeParityVerificationSha256", hashBytes(parity), "nativeParityTraceSha256", hashBytes(nativeTrace),
                    "externalGameTestPass", "Root must independently verify the real external GameTest result before supplying these exact files", "javaVersion", System.getProperty("java.version"),
                    "heapMaximumBytes", Runtime.getRuntime().maxMemory(), "activeProcessors", Runtime.getRuntime().availableProcessors(),
                    "bytecodeSha256", loadedClassHashes, "learningUpdates", 0, "freshSeedsOpened", false)));
            for (Episode episode : plan()) {
                writer.check();
                if (episode.collector() == Collector.UNIFORM) uniformPrefix.clear();
                metrics.add(episode(episode, prior, writer, uniformPrefix)); completed.add(episode);
            }
            verifyCompletedPlan(completed);
            if (!prior.encode().equals(new String(priorBytes, StandardCharsets.UTF_8))) throw new IllegalStateException("Fixed prior changed");
            boolean[] rotationPlantSeen = new boolean[3]; boolean certified = false, fixedContinuation = false;
            for (var m : metrics) {
                int rotation = ((Number)m.get("rotation")).intValue(); rotationPlantSeen[rotation] |= ((Number)m.get("plantCandidateDecisions")).longValue() > 0;
                certified |= ((Number)m.get("provenUsefulMeals")).longValue() > 0;
                fixedContinuation |= Boolean.TRUE.equals(m.get("uniformPlantedBeforeActualSwitchAndCertified"));
            }
            boolean allRotations = rotationPlantSeen[0] && rotationPlantSeen[1] && rotationPlantSeen[2];
            var summary = map("protocol", PROTOCOL, "completedEpisodes", completed.size(), "episodes", metrics,
                    "observedPlantInAllThreeRotations", allRotations, "unforcedUsefulCertifiedSecondHarvestMealObserved", certified,
                    "naturallyPlantedFixedSwitchGreedyContinuationWitnessed", fixedContinuation,
                    "feasibleForLaterTrainingProtocolReview", allRotations && certified,
                    "automaticTrainingAuthorized", false, "learningGainClaim", false, "naturalSustainabilityClaim", false,
                    "note", "No learning;negative/zero success is retained without expanding seeds. Prefix-satiated switch episodes lack a useful-meal opportunity; investigate that ceiling separately from greedy choice failures before training.");
            writer.file("metrics.json", json(summary));
            writer.row(map("type", "complete", "protocol", PROTOCOL, "episodes", completed.size(), "decisions", writer.decisions,
                    "learningUpdates", 0, "freshSeedsOpened", false, "automaticTrainingAuthorized", false));
            writer.file("completion.json", json(map("status", "COMPLETE", "episodes", completed.size(), "decisions", writer.decisions,
                    "attemptedRows", writer.attemptedRows, "completeRows", writer.completeRows, "traceSha256", hashFile(writer.trace),
                    "metricsSha256", hashFile(destination.resolve("metrics.json")), "elapsedWallSeconds", writer.elapsedSeconds(),
                    "maximumObservedHeapUsedBytes", writer.maximumHeap, "outputBytesBeforeCompletionFile", writer.bytes,
                    "perTickEvidence", "Exact accumulation inside world;transition output only;no raw tick recording")));
            output.println("P3 development preflight complete:27 episodes;no learning or promotion. " + destination);
        } catch (IOException | RuntimeException | Error failure) {
            writer.failure(failure); throw failure;
        }
    }

    static Map<String,Object> episode(Episode key, CandidatePolicyV4 prior, Evidence writer, List<String> uniformPrefix) throws IOException {
        // Sole world owned by this stack frame; retained episode metrics contain no world references.
        var world = new SyntheticBerryRenewalWorldV1(key.seed(), key.rotation()); var rng = new SelectionRng(key.seed(), key.rotation());
        var initial = world.snapshot();
        writer.row(map("type", "episode-start", "episode", key, "episodeId", key.id(), "initialSnapshot", initial,
                "initialSnapshotSha256", hash(initial), "rng", rng.snapshot(), "selectionSeedHex64", String.format(Locale.ROOT, "%016x", selectionSeed(key.seed(), key.rotation())),
                "priorHash", prior.sha256(), "configHash", hash(initial.config())));
        var opportunities = new TreeMap<String,Integer>(); var opportunityDecisions = new TreeMap<String,Integer>();
        var chosenCounts = new TreeMap<String,Integer>(); var terminalCounts = new TreeMap<String,Integer>(); var reasons = new TreeMap<String,Integer>();
        var ageCoverage = new TreeMap<String,Integer>();
        long decisions = 0, plantVisible = 0, initialPlantVisible = 0, unseenRipe = 0, greedyMissedHarvest = 0, chosenMissedHarvest = 0;
        long firstPlant = -1, firstInitialSeedMeal = -1, firstDeposit = -1, firstInitialSeedDeposit = -1, firstHarvest = -1, secondHarvest = -1, switchTick = -1;
        int prefixCompared = 0; double allRelief = 0, discountedReturn = 0;
        long provenAtSwitch = -1, harvestsAtSwitch = -1, greedyContinuationProvenMeals = 0;
        double hungerAtSwitch = -1, noMoreFoodHungerCeiling = -1;
        long postSwitchHarvestOpportunities = 0, postSwitchSelectedHarvests = 0, postSwitchCompletedHarvests = 0;
        while (world.alive() && world.tick() < HORIZON) {
            writer.step(); if (++decisions > HORIZON / 10) throw new IllegalStateException("Episode decision cap exceeded");
            var before = world.snapshot(); var view = world.observe(); var choices = choices(view, prior);
            var critic = BerryObservedCriticV1.features(view); var rngBefore = rng.snapshot();
            boolean random = uniform(key.collector(), view.tick());
            if (key.collector() == Collector.UNIFORM_UNTIL_600_THEN_GREEDY && !random && switchTick < 0) {
                switchTick = view.tick(); provenAtSwitch = before.ledger().provenMeals(); harvestsAtSwitch = before.ledger().harvestCount();
                hungerAtSwitch = view.needs().hunger(); noMoreFoodHungerCeiling = postSwitchHungerCeiling(hungerAtSwitch,switchTick);
            }
            int index = select(key.collector(), view.tick(), choices.actions().size(), choices.greedy(), rng); var selected = choices.actions().get(index);
            var candidateActions = choices.actions().stream().map(P3PreflightSupport::action).toList();
            String observationHash = hash(view), candidateHash = hash(candidateActions), featureHash = hash(choices.features());
            var plants = new ArrayList<Map<String,Object>>(); var kinds = new HashSet<String>(); boolean harvestOpportunity = false;
            for (int i = 0; i < choices.actions().size(); i++) {
                var action = choices.actions().get(i); kinds.add(action.kind().name()); opportunities.merge(action.kind().name(), 1, Integer::sum);
                if (action.kind() == Kind.HARVEST) harvestOpportunity = true;
                if (action.kind() == Kind.PLACE && action.resourceId().equals(SyntheticBerryRenewalWorldV1.BERRY)) {
                    double gap = choices.scores().get(choices.greedy()) - choices.scores().get(i);
                    double bound = suffixGapBound(choices.features().get(i), choices.features().get(choices.greedy()));
                    plants.add(map("candidateIndex", i, "action", action(action), "score", choices.scores().get(i), "greedyScoreGap", gap,
                            "maximumSuffixL1GapChange", bound, "withinNecessarySuffixL1Bound", gap <= bound,
                            "interpretation", "Necessary gap bound only,not evidence that the learner discovers this action"));
                }
            }
            kinds.forEach(kind -> opportunityDecisions.merge(kind, 1, Integer::sum));
            if (!plants.isEmpty()) { plantVisible++; if (view.tick() == 0) initialPlantVisible++; }
            boolean ripeObserved = false;
            for (SeenBlock block : view.blocks()) if (block.blockId().equals("minecraft:sweet_berry_bush")) {
                String age = block.properties().getOrDefault("age", "unknown"); ageCoverage.merge(age, 1, Integer::sum); ripeObserved |= age.equals("3");
            }
            // Evaluator-only hidden age coverage is computed after choice; never enters candidates/scores/RNG.
            if (before.age() == 3 && !ripeObserved) unseenRipe++;
            if (harvestOpportunity && choices.actions().get(choices.greedy()).kind() != Kind.HARVEST) greedyMissedHarvest++;
            if (harvestOpportunity && selected.kind() != Kind.HARVEST) chosenMissedHarvest++;
            if (switchTick >= 0) { if(harvestOpportunity)postSwitchHarvestOpportunities++;if(selected.kind()==Kind.HARVEST)postSwitchSelectedHarvests++; }
            world.executeUntil(view, selected, CONTROLLER, HORIZON);
            var after = world.snapshot(); var transition = world.lastTransition(); var outcome = transition.outcome();
            long elapsed = after.tick() - before.tick();
            if (elapsed < 1 || elapsed != transition.elapsedTicks() || after.tick() > HORIZON) throw new IllegalStateException("Elapsed horizon mismatch");
            verifyAccounting(after);
            allRelief += transition.mealRelief(); discountedReturn += ElapsedBodyRewardV1.discount(before.tick()) * transition.reward();
            chosenCounts.merge(selected.kind().name(), 1, Integer::sum); terminalCounts.merge(outcome.result(), 1, Integer::sum); reasons.merge(transition.reason(), 1, Integer::sum);
            long effectTick = outcome.after() == null ? -1 : outcome.after().tick();
            var oldLedger = before.ledger(); var ledger = after.ledger();
            long newlyProven = ledger.provenMeals()-oldLedger.provenMeals();
            if (switchTick >= 0) postSwitchCompletedHarvests += ledger.harvestCount()-oldLedger.harvestCount();
            if (greedyContinuationMeal(firstPlant,switchTick,harvestsAtSwitch,ledger.harvestCount(),newlyProven)) greedyContinuationProvenMeals += newlyProven;
            if (ledger.planted() > oldLedger.planted() && firstPlant < 0) firstPlant = effectTick;
            if (ledger.eaten() > oldLedger.eaten() && oldLedger.planted() == 0 && oldLedger.produced() == 0 && firstInitialSeedMeal < 0) firstInitialSeedMeal = effectTick;
            if (selected.kind() == Kind.DEPOSIT && outcome.result().equals("COMPLETED") && before.cargo() > 0 && firstDeposit < 0) firstDeposit = effectTick;
            if (selected.kind() == Kind.DEPOSIT && outcome.result().equals("COMPLETED") && before.cargo() > 0 && oldLedger.produced() == 0 && oldLedger.planted() == 0 && firstInitialSeedDeposit < 0) firstInitialSeedDeposit = effectTick;
            if (ledger.harvestCount() > oldLedger.harvestCount()) { if (firstHarvest < 0) firstHarvest = effectTick; else if (secondHarvest < 0) secondHarvest = effectTick; }
            String beforeHash = hash(before), afterHash = hash(after);
            String prefixHash = hash(map("before", beforeHash, "observation", observationHash, "candidates", candidateHash,
                    "features", featureHash, "selectedIndex", index, "rngAfter", rng.snapshot(), "after", afterHash));
            if (key.collector() == Collector.UNIFORM && view.tick() < SWITCH_TICK) {
                if (uniformPrefix.size() >= SWITCH_TICK/10) throw new IllegalStateException("Uniform prefix bound exceeded"); uniformPrefix.add(prefixHash);
            }
            if (key.collector() == Collector.UNIFORM_UNTIL_600_THEN_GREEDY && random) {
                if (prefixCompared >= uniformPrefix.size() || !prefixHash.equals(uniformPrefix.get(prefixCompared++)))
                    throw new IllegalStateException("Uniform collector pair diverged before fixed clock switch");
            }
            writer.row(map("type", "transition", "episodeId", key.id(), "decision", decisions, "decisionTick", view.tick(),
                    "mode", random ? "UNIFORM" : "GREEDY_ZERO", "selectedIndex", index, "greedyIndex", choices.greedy(), "candidateCount", choices.actions().size(),
                    "selectedAction", action(selected), "selectedScore", choices.scores().get(index), "greedyScore", choices.scores().get(choices.greedy()),
                    "rngBefore", rngBefore, "rngAfter", rng.snapshot(), "observationSha256", observationHash, "candidateActionsSha256", candidateHash,
                    "rawActorFeatureMatrixSha256", featureHash, "candidateScoresSha256", hash(choices.scores()), "critic24Sha256", hash(critic),
                    "beforeSnapshotSha256", beforeHash, "afterSnapshotSha256", afterHash, "maskedByVocabulary", choices.masked(),
                    "plantCandidates", plants, "ripeBushObserved", ripeObserved, "actualBushRipeEvaluatorOnly", before.age() == 3,
                    "harvestCandidateOffered", harvestOpportunity, "greedyMissedOfferedHarvest", harvestOpportunity && choices.actions().get(choices.greedy()).kind() != Kind.HARVEST,
                    "result", outcome.result(), "reason", transition.reason(), "elapsedTicks", elapsed, "completionBody", outcome.after(),
                    "firstGreedySwitchDecisionTick", switchTick, "provenMealsAtSwitch", provenAtSwitch, "harvestsAtSwitch", harvestsAtSwitch,
                    "hungerAtSwitch", hungerAtSwitch, "noMoreFoodHungerCeilingAtHorizon", noMoreFoodHungerCeiling,
                    "greedyContinuationProvenMeals", greedyContinuationProvenMeals,
                    "nextDecisionBody", transition.nextDecisionBody(), "diedAtDecisionBoundary", transition.diedAtDecisionBoundary(), "cutoffReached", transition.cutoffReached(),
                    "reward", transition.reward(), "mealRelief", transition.mealRelief(), "beforeLedger", oldLedger, "afterLedger", ledger,
                    "areaDelta", map("hunger", after.hungerArea()-before.hungerArea(), "thirst", after.thirstArea()-before.thirstArea(), "fatigue", after.fatigueArea()-before.fatigueArea()),
                    "afterCompactState", compact(after)));
        }
        var last = world.snapshot(); verifyAccounting(last);
        if (world.alive() && world.tick() != HORIZON) throw new IllegalStateException("Alive episode ended before exact horizon");
        if (key.collector() == Collector.UNIFORM_UNTIL_600_THEN_GREEDY && prefixCompared != uniformPrefix.size()) throw new IllegalStateException("Incomplete uniform-prefix comparison");
        var result = map("episodeId", key.id(), "seed", key.seed(), "rotation", key.rotation(), "collector", key.collector(), "decisions", decisions,
                "worldMetrics", world.metrics(), "initialPlantCandidateDecisions", initialPlantVisible, "plantCandidateDecisions", plantVisible,
                "opportunitiesByKind", opportunities, "opportunityDecisionsByKind", opportunityDecisions, "chosenByKind", chosenCounts,
                "actualOutcomes", terminalCounts, "actualReasons", reasons, "admissionRejections", 0,
                "acceptedActions", decisions, "completedActions", terminalCounts.getOrDefault("COMPLETED",0), "cancelledActions", terminalCounts.getOrDefault("CANCELLED",0),
                "pendingAtHorizon", last.pendingKind(), "alive", world.alive(), "deathTick", world.alive() ? -1 : last.tick(),
                "firstPlantTick", firstPlant, "firstInitialSeedMealTick", firstInitialSeedMeal, "firstDepositTick", firstDeposit, "firstInitialSeedDepositTick", firstInitialSeedDeposit,
                "firstHarvestTick", firstHarvest, "secondHarvestTick", secondHarvest, "firstGreedySwitchDecisionTick", switchTick,
                "plantedBeforeTick600", firstPlant >= 0 && firstPlant < SWITCH_TICK,
                "uniformPlantedBeforeActualSwitchAndCertified", greedyContinuationProvenMeals > 0,
                "provenMealsAtSwitch", provenAtSwitch, "harvestsAtSwitch", harvestsAtSwitch,
                "hungerAtSwitch", hungerAtSwitch, "noMoreFoodHungerCeilingAtHorizon", noMoreFoodHungerCeiling,
                "physiologicalUsefulMealThresholdReachableAfterSwitch", switchTick >= 0 && noMoreFoodHungerCeiling >= RenewalFoodLedgerV1.USEFUL_RELIEF,
                "greedyContinuationStatus", continuationStatus(firstPlant,switchTick,noMoreFoodHungerCeiling,greedyContinuationProvenMeals),
                "postSwitchOfferedHarvestDecisions", postSwitchHarvestOpportunities, "postSwitchSelectedHarvests", postSwitchSelectedHarvests,
                "postSwitchCompletedHarvests", postSwitchCompletedHarvests,
                "provenMealsAfterSwitch", provenAtSwitch < 0 ? 0 : last.ledger().provenMeals()-provenAtSwitch,
                "greedyContinuationProvenMealsFromPostSwitchHarvest", greedyContinuationProvenMeals,
                "sharedUniformPrefixTransitionsVerified", prefixCompared, "observedBushAgeOccurrences", ageCoverage,
                "ripeButUnobservedDecisionCount", unseenRipe, "offeredHarvestNotSelectedByGreedy", greedyMissedHarvest,
                "offeredHarvestNotSelectedByCollector", chosenMissedHarvest, "actualMeals", last.ledger().eaten(),
                "actualRelief", allRelief, "usefulMeals", last.ledger().usefulMeals(), "usefulRelief", last.ledger().usefulRelief(),
                "subthresholdMeals", last.ledger().wastedMeals(), "provenUsefulMeals", last.ledger().provenMeals(), "provenUsefulRelief", last.ledger().provenRelief(),
                "unusedNominalRelief", 35.0*last.ledger().eaten()-allRelief, "discountedBodyReturn", discountedReturn,
                "meanHungerOverActualTicks", last.hungerArea()/last.tick(), "meanThirstOverActualTicks", last.thirstArea()/last.tick(), "meanFatigueOverActualTicks", last.fatigueArea()/last.tick(),
                "finalSnapshotSha256", hash(last), "finalRng", rng.snapshot(), "noPostDeathTicksInvented", true);
        writer.row(map("type", "episode-complete", "metrics", result)); return result;
    }

    static Map<String,Object> compact(SyntheticBerryRenewalWorldV1.Snapshot s) {
        return map("tick", s.tick(), "sequence", s.sequence(), "position", s.position(), "needs", s.needs(), "cargo", s.cargo(), "store", s.store(),
                "age", s.age(), "pendingKind", s.pendingKind(), "result", s.result(), "reason", s.reason(),
                "hungerArea", s.hungerArea(), "thirstArea", s.thirstArea(), "fatigueArea", s.fatigueArea());
    }
    /** All actions after the first greedy decision are sequential; a later harvest was accepted and completed under greedy control. */
    static boolean greedyContinuationMeal(long firstPlant,long switchTick,long harvestsAtSwitch,long currentHarvests,long newlyProvenMeals) {
        return switchTick >= SWITCH_TICK && firstPlant >= 0 && firstPlant <= switchTick && harvestsAtSwitch >= 0
                && currentHarvests > harvestsAtSwitch && newlyProvenMeals > 0;
    }
    /** Evaluator-only ceiling: fixed hunger clock, no further meals. Mirrors per-tick rounding; no actions, world or RNG. */
    static double postSwitchHungerCeiling(double hunger,long switchTick) {
        if(!Double.isFinite(hunger)||hunger<0||hunger>100||switchTick<SWITCH_TICK||switchTick>=HORIZON)throw new IllegalArgumentException("Invalid fixed switch body");
        for(long tick=switchTick;tick<HORIZON;tick++)hunger=Math.min(100,hunger+0.012/20);
        return hunger;
    }
    static String continuationStatus(long firstPlant,long switchTick,double ceiling,long witnesses) {
        if(switchTick<0)return "NO_FIXED_SWITCH";
        if(ceiling<RenewalFoodLedgerV1.USEFUL_RELIEF)return "NO_USEFUL_POST_SWITCH_MEAL_OPPORTUNITY";
        if(firstPlant<0||firstPlant>switchTick)return "NO_PREFIX_PLANT";
        return witnesses>0?"WITNESSED":"NOT_WITNESSED_WITH_SUFFICIENT_HUNGER_CEILING";
    }
    static void verifyAccounting(SyntheticBerryRenewalWorldV1.Snapshot s) {
        RenewalFoodLedgerV1.restore(s.ledger()).verifyStock(s.cargo(), s.store());
        if (s.ledger().initial() + s.ledger().produced() != s.cargo()+s.store()+s.ledger().planted()+s.ledger().eaten()
                || s.tick() > HORIZON || s.hungerArea() < 0 || s.thirstArea() < 0 || s.fatigueArea() < 0)
            throw new IllegalStateException("Exact per-tick area/resource accounting failed");
    }
    static Map<String,Object> declaration() {
        return map("protocol", PROTOCOL, "orderedEpisodes", plan(), "priorHash", PRIOR_SHA, "horizon", HORIZON,
                "selectionRng", "SHA256 UTF8 domain|seed|rotation first64bits big-endian;JavaRandom48 initialize(seed xor0x5deece66d)&(2^48-1);next=(state*0x5deece66d+11)&mask;unbiased nextInt bound1..128;checkpoint state/rawdraws",
                "rngDomain", RNG_DOMAIN, "uniformPairSharesRngUntilSwitch", true, "switchStartingDecisionTick", SWITCH_TICK,
                "growthRngSeparate", BerryGrowthClockV1.CONTRACT, "world", SyntheticBerryRenewalWorldV1.WORLD_REVISION,
                "config", SyntheticBerryRenewalWorldV1.Config.emptyPlot(), "vocabularyMask", "SyntheticBerryRenewalWorldV1.supportedIntent only;no world argument",
                "reward", ElapsedBodyRewardV1.CONTRACT, "critic", BerryObservedCriticV1.CONTRACT, "lineage", RenewalFoodLedgerV1.CONTRACT,
                "suffixGapBound", "2*maxAbs(rawSuffix(plant)-rawSuffix(greedy)),necessary only", "canonicalJson", "recursively sorted string-map and record keys;ordered lists;finite Java decimal roundtrip numbers",
                "controllerForEveryCollector", CONTROLLER, "sourceLearningUpdates", 0, "worldsLiveAtOnce", 1,
                "maximumDecisions", MAX_DECISIONS, "rowBytes", MAX_ROW_BYTES, "traceByteCap", MAX_TRACE, "outputByteCap", MAX_OUTPUT,
                "internalSeconds", 180, "outerSecondsRequired", 240, "heapMiBRequired", 256, "activeProcessorsRequired", 2,
                "evidence", "Per-transition records of exact per-tick accumulation;deterministic fullstate reconstructs from initial config plus ordered actions;not native gameplay or raw ticks");
    }
    static final class Evidence {
        final Path root, trace; final long started = System.nanoTime(); long decisions, attemptedRows, completeRows, bytes, traceBytes, maximumHeap;
        Evidence(Path root) { this.root=root; trace=root.resolve("transitions.ndjson"); }
        double elapsedSeconds() { return (System.nanoTime()-started)/1e9; }
        void check() {
            long used = Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory(); maximumHeap=Math.max(maximumHeap,used);
            if (Thread.currentThread().isInterrupted() || elapsedSeconds()>180) throw new IllegalStateException("Preflight interrupted or exceeded180seconds");
        }
        void step() { check(); if (++decisions>MAX_DECISIONS) throw new IllegalStateException("Preflight decision cap"); }
        void row(Object value) throws IOException {
            check(); attemptedRows++; byte[] encoded=(json(value)+"\n").getBytes(StandardCharsets.UTF_8);
            if (encoded.length>MAX_ROW_BYTES || traceBytes+encoded.length>MAX_TRACE) throw new IOException("Whole-row/trace budget exceeded;no truncation");
            reserve(encoded.length); Files.write(trace,encoded,StandardOpenOption.CREATE,StandardOpenOption.APPEND); traceBytes+=encoded.length;completeRows++;
        }
        void file(String name,String text) throws IOException { check();byte[] encoded=text.getBytes(StandardCharsets.UTF_8);
            if(bytes-traceBytes+encoded.length>8L*1024*1024-8192)throw new IOException("Non-trace reserve cap reached");
            reserve(encoded.length);Files.write(root.resolve(name),encoded,StandardOpenOption.CREATE_NEW); }
        void reserve(long count) throws IOException { if(count>MAX_OUTPUT-8192-bytes)throw new IOException("Output cap reached");bytes+=count; }
        void failure(Throwable failure) {
            try { String message=String.valueOf(failure.getMessage()); if(message.length()>1024)message=message.substring(0,1024);
                Files.writeString(root.resolve("failure.json"),json(map("status","FAILED","type",failure.getClass().getName(),"message",message,
                        "attemptedRows",attemptedRows,"completeRows",completeRows,"decisions",decisions,"elapsedWallSeconds",elapsedSeconds(),"automaticRetry",false))+"\n",StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
            } catch(Exception retentionFailure) { failure.addSuppressed(retentionFailure); }
        }
    }
    static Map<String,Object> map(Object... values) {
        if (values.length%2!=0) throw new IllegalArgumentException("Key/value pairs required");var result=new TreeMap<String,Object>();
        for(int i=0;i<values.length;i+=2)result.put((String)values[i],values[i+1]);return result;
    }
    static Map<String,String> requireParity(byte[] bytes) throws IOException {
        var fields = flatJson(new String(bytes,StandardCharsets.UTF_8));
        var expected = Map.ofEntries(Map.entry("format","genesis-p3-native-berry-parity-v1"),Map.entry("status","CHECKS_COMPLETED"),
                Map.entry("directedOnly","true"),Map.entry("learnedAutonomyClaim","false"),Map.entry("naturalGrowthClaim","false"),
                Map.entry("fullTrajectoryEqualityClaim","false"),Map.entry("completedStateDiskReopen","true"),Map.entry("randomTickRuleRestored","true"),
                Map.entry("pendingWorkReopen","false"),Map.entry("deathBeforeEffect","false"),Map.entry("chunkUnload","false"),
                Map.entry("rngDrawComparisons","128"),Map.entry("brightRuleCases","8"),Map.entry("darkRuleCases","8"),
                Map.entry("paidPlantOperations","1"),Map.entry("harvestOperations","2"),Map.entry("completedUsefulMeals","3"),Map.entry("secondHarvestUsefulMeals","1"),
                Map.entry("priorBerryStockBeforeSecondHarvest","0"),Map.entry("initialBerries","1"),Map.entry("producedBerries","4"),
                Map.entry("plantedBerries","1"),Map.entry("eatenBerries","3"),Map.entry("retainedBerries","1"),Map.entry("growthProfile",BerryGrowthClockV1.CONTRACT),
                Map.entry("growthIntervalTicks","20"),Map.entry("developmentSeed","23"),Map.entry("nativeLightingQuery","getBaseLightLevel(cell.up(),0)"),
                Map.entry("traceFile","observed-growth-and-actions.ndjson"));
        for(var entry:expected.entrySet())if(!entry.getValue().equals(fields.get(entry.getKey())))throw new IOException("Native prerequisite mismatch: "+entry.getKey());
        try {
            double relief=Double.parseDouble(fields.get("secondHarvestHungerRelief"));long ticks=Long.parseLong(fields.get("activeTicks")), traceBytes=Long.parseLong(fields.get("traceBytes"));
            long wall=Long.parseLong(fields.get("wallMillis")), originalRule=Long.parseLong(fields.get("randomTickRuleOriginal")), restoredRule=Long.parseLong(fields.get("randomTickRuleAtCompletion"));
            if(!Double.isFinite(relief)||relief<5||relief>35+1e-7||wall<0||wall>120000||originalRule<0||originalRule>Integer.MAX_VALUE||originalRule!=restoredRule
                    ||ticks<1||ticks>2400||traceBytes<1||traceBytes>256*1024||!Objects.equals(fields.get("randomTickRuleOriginal"),fields.get("randomTickRuleAtCompletion"))
                    || fields.get("randomTickRuleOriginal")==null || !fields.getOrDefault("traceSha256","").matches("[0-9a-f]{64}"))
                throw new IOException("Native prerequisite completion/trace bounds differ");
            for (String key : List.of("growthHelperClassResourceSha256","nativeFixtureClassResourceSha256","nativeFixtureInnerClassResourceSha256"))
                if (!fields.getOrDefault(key,"").matches("[0-9a-f]{64}")) throw new IOException("Native prerequisite class provenance missing: "+key);
        } catch(NumberFormatException|NullPointerException malformed){throw new IOException("Malformed native prerequisite numbers",malformed);}
        return fields;
    }
    /** Strict flat primitive JSON emitted by the native verifier; nested/escaped/duplicate fields are rejected. */
    static Map<String,String> flatJson(String text) throws IOException {
        text=text.trim();if(text.length()>8192||!text.startsWith("{")||!text.endsWith("}"))throw new IOException("Flat verification object required");
        var field=Pattern.compile("\\s*\"([A-Za-z][A-Za-z0-9]*)\"\\s*:\\s*(\"[^\"\\\\\\p{Cntrl}]*\"|true|false|-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?)\\s*");
        var result=new HashMap<String,String>();int at=1;
        while(at<text.length()-1){var match=field.matcher(text).region(at,text.length()-1);if(!match.lookingAt())throw new IOException("Malformed verification field");
            String value=match.group(2);if(value.startsWith("\""))value=value.substring(1,value.length()-1);
            if(result.putIfAbsent(match.group(1),value)!=null)throw new IOException("Duplicate verification field");at=match.end();
            if(at==text.length()-1)break;if(text.charAt(at++)!=','||at==text.length()-1)throw new IOException("Malformed verification separator");
        }return Map.copyOf(result);
    }
    static Map<String,String> bytecodeHashes() throws IOException {
        var result=new TreeMap<String,String>();
        var types=new TreeSet<Class<?>>(Comparator.comparing(Class::getName));
        for(Class<?> type:List.of(P3DevelopmentPreflight.class,P3PreflightSupport.class,SyntheticBerryRenewalWorldV1.class,
                BerryGrowthClockV1.class,RenewalFoodLedgerV1.class,ElapsedBodyRewardV1.class,ElapsedSuffixLearnerV1.class,BerryObservedCriticV1.class,
                PhysicalAgentSupplyTrainingV4.class,PhysicalAgentTrainingV3.class,CandidatePolicyV4.class,CandidatePolicyV3.class,CandidatePolicyV2.class,CandidatePolicy.class,
                AgentPolicy.class,WorldAgentProtocol.class,AgentSensorV3.class,AgentExperience.class,AgentSpatialMemory.class,
                AgentContainerAccess.class,AgentFood.class,AgentEquipment.class,AgentMovementV3.class,
                dev.genesis.core.geology.MineralCatalog.class,dev.genesis.core.production.ToolCatalog.class,
                dev.genesis.core.production.ProductionCatalog.class,dev.genesis.core.production.SmeltingCatalog.class,
                dev.genesis.core.production.Recipe.class)) addDeclaredClasses(type,types);
        for(Class<?> type:types) {
            try(var input=type.getResourceAsStream("/"+type.getName().replace('.','/')+".class")) {
                if(input==null)throw new IOException("Missing loaded class provenance");result.put(type.getName(),hashBytes(input.readAllBytes()));
            }
        }return result;
    }
    static void addDeclaredClasses(Class<?> type,Set<Class<?>> result) {
        if(result.add(type))for(Class<?> nested:type.getDeclaredClasses())addDeclaredClasses(nested,result);
    }
    static byte[] boundedRead(Path path,int max) throws IOException { try(var in=Files.newInputStream(path)){byte[] bytes=in.readNBytes(max+1);if(bytes.length==0||bytes.length>max)throw new IOException("Artifact size bound");return bytes;} }
    static String hashFile(Path path) throws IOException {
        try {var digest=java.security.MessageDigest.getInstance("SHA-256");try(var input=Files.newInputStream(path)){
            byte[] buffer=new byte[8192];int count;long bytes=0;while((count=input.read(buffer))!=-1){if((bytes+=count)>MAX_OUTPUT)throw new IOException("Digest input bound");digest.update(buffer,0,count);}}
            return HexFormat.of().formatHex(digest.digest());
        }catch(java.security.NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    static Path local(Path root,String supplied) throws IOException {
        Path path=root.resolve(supplied).toAbsolutePath().normalize();if(!path.startsWith(root))throw new IOException("Project-only path required");
        Path exists=path;while(!Files.exists(exists)&&exists.getParent()!=null)exists=exists.getParent();
        if(!exists.toRealPath().startsWith(root))throw new IOException("Symlink escapes project");return path;
    }
    static String required(Map<String,String> flags,String key){String value=flags.get(key);if(value==null||value.isBlank())throw new IllegalArgumentException("Required "+key);return value;}
    static Map<String,String> options(String[] args) {
        if(args.length%2!=0)throw new IllegalArgumentException("Flag/value pairs required");var result=new HashMap<String,String>();
        for(int i=0;i<args.length;i+=2)if(!Set.of("--out","--prior","--expected-prior-sha256","--parity-verification","--parity-sha256").contains(args[i])||result.putIfAbsent(args[i],args[i+1])!=null)
            throw new IllegalArgumentException("No seed,collector,config,horizon or budget overrides allowed");return result;
    }
}
