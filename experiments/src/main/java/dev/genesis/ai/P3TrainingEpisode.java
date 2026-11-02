package dev.genesis.ai;

import dev.genesis.core.agent.*;
import java.io.*;
import java.util.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static dev.genesis.ai.P3TrainingProtocolV2.*;
import static dev.genesis.ai.P3PreflightSupport.hash;
import static dev.genesis.ai.P3PreflightSupport.action;
import static dev.genesis.ai.P3DevelopmentPreflight.map;

/** One finite world per stack frame; actor/critic receive only their declared observed inputs. */
final class P3TrainingEpisode {
    record Outcome(P3QualificationV1.Score score,Map<String,Object> metrics){}
    record UpdateMode(boolean resolved,boolean died,boolean bootstrap){}
    static UpdateMode updateMode(String result,boolean alive) {
        if(!Set.of("ACCEPTED","COMPLETED","CANCELLED","DIED").contains(result))throw new IllegalArgumentException("Known actual outcome required");
        if(result.equals("DIED")&&alive)throw new IllegalArgumentException("A DIED outcome cannot have a living next body");
        boolean resolved=!result.equals("ACCEPTED");if(!alive&&!resolved)throw new IllegalArgumentException("Death is not a pending time limit");
        return new UpdateMode(resolved,!alive,resolved&&alive);
    }
    static Map<String,Object> learnerState(ElapsedSuffixLearnerV1 learner){return map("method",ElapsedSuffixLearnerV1.METHOD,"residual",learner.residual(),"value",learner.valueWeights(),"updates",learner.updates(),"actorUpdates",learner.actorUpdates());}
    static Outcome run(Episode key,CandidatePolicyV4 prior,CandidatePolicyV4 frozen,ElapsedSuffixLearnerV1 learner,P3Evidence evidence) throws IOException {
        if((key.phase()==Phase.TRAIN)!=(learner!=null))throw new IllegalArgumentException("Learner exists in training only");
        var world=new SyntheticBerryRenewalWorldV1(key.seed(),key.rotation());var rng=key.phase()==Phase.TRAIN?new Rng(key):null;
        var initial=world.snapshot();var firstModel=learner==null?frozen:learner.model();
        evidence.row(map("type","episode-start","episode",key,"episodeId",key.id(),"initialSnapshot",initial,"initialSnapshotSha256",hash(initial),
                "configSha256",hash(initial.config()),"modelSha256",firstModel.sha256(),"rng",rng==null?null:rng.snapshot(),
                "selectionSeedHex64",rng==null?null:String.format(Locale.ROOT,"%016x",selectionSeed(key)),"learnerStateSha256",learner==null?null:hash(learnerState(learner))));
        var opportunities=new TreeMap<String,Integer>();var opportunityDecisions=new TreeMap<String,Integer>();var chosen=new TreeMap<String,Integer>();var outcomes=new TreeMap<String,Integer>();var reasons=new TreeMap<String,Integer>();var ages=new TreeMap<String,Integer>();
        int decisions=0,plantDecisions=0,initialPlant=0,unseenRipe=0,greedyMissedHarvest=0,chosenMissedHarvest=0;
        long firstPlant=-1,firstSeedMeal=-1,firstSeedDeposit=-1,firstHarvest=-1,secondHarvest=-1,switchTick=-1;
        double actualRelief=0,bodyReturn=0;long initialUpdates=learner==null?0:learner.updates(),initialActorUpdates=learner==null?0:learner.actorUpdates();
        while(world.alive()&&world.tick()<HORIZON) {
            evidence.decision();if(++decisions>240)throw new IllegalStateException("Episode decision bound");
            var before=world.snapshot();var view=world.observe();var model=learner==null?frozen:learner.model();
            if(learner!=null)verifyPrefix(prior,model,learner.residual());
            var choices=P3PreflightSupport.choices(view,model);double[] state=BerryObservedCriticV1.features(view);
            var rngBefore=rng==null?null:rng.snapshot();var selected=select(key,view.tick(),choices.actions().size(),choices.greedy(),rng);
            if(key.phase()==Phase.TRAIN&&key.round()==0&&selected.epsilon()==0&&switchTick<0)switchTick=view.tick();
            Intent intent=choices.actions().get(selected.index());double[] expected=learner==null?null:ElapsedSuffixLearnerV1.expectedFeatures(choices.features(),choices.greedy(),selected.epsilon());
            String learnerBefore=learner==null?null:hash(learnerState(learner));
            var plantCandidates=new ArrayList<Map<String,Object>>();var kinds=new HashSet<String>();boolean harvestOffered=false,ripeObserved=false;
            for(int i=0;i<choices.actions().size();i++) {
                Intent candidate=choices.actions().get(i);String name=candidate.kind().name();opportunities.merge(name,1,Integer::sum);kinds.add(name);harvestOffered|=candidate.kind()==Kind.HARVEST;
                if(candidate.kind()==Kind.PLACE&&candidate.resourceId().equals(SyntheticBerryRenewalWorldV1.BERRY)) {
                    double[] plant=choices.features().get(i),greedy=choices.features().get(choices.greedy());double priorGap=prior.score(greedy)-prior.score(plant),bound=P3PreflightSupport.suffixGapBound(plant,greedy);
                    plantCandidates.add(map("candidateIndex",i,"action",action(candidate),"currentScore",choices.scores().get(i),"currentGreedyGap",choices.scores().get(choices.greedy())-choices.scores().get(i),
                            "priorGapAgainstCurrentGreedy",priorGap,"maximumTotalSuffixGapChange",bound,"withinNecessaryTotalSuffixBound",priorGap<=bound));
                }
            }
            kinds.forEach(kind->opportunityDecisions.merge(kind,1,Integer::sum));if(!plantCandidates.isEmpty()){plantDecisions++;if(view.tick()==0)initialPlant++;}
            for(SeenBlock block:view.blocks())if(block.blockId().equals("minecraft:sweet_berry_bush")){String age=block.properties().getOrDefault("age","unknown");ages.merge(age,1,Integer::sum);ripeObserved|=age.equals("3");}
            // Hidden age is evaluator-only and read after the action is selected; never sent to update().
            if(before.age()==3&&!ripeObserved)unseenRipe++;if(harvestOffered&&choices.actions().get(choices.greedy()).kind()!=Kind.HARVEST)greedyMissedHarvest++;
            if(harvestOffered&&intent.kind()!=Kind.HARVEST)chosenMissedHarvest++;
            world.executeUntil(view,intent,CONTROLLER,HORIZON);var after=world.snapshot();var transition=world.lastTransition();var outcome=transition.outcome();
            if(after.tick()<=before.tick()||after.tick()>HORIZON||transition.elapsedTicks()!=after.tick()-before.tick())throw new IllegalStateException("Transition elapsed bound");
            P3DevelopmentPreflight.verifyAccounting(after);var mode=updateMode(outcome.result(),world.alive());
            Observation next=null;double[] nextState=null;
            if(learner!=null&&mode.bootstrap()){next=world.observe();nextState=BerryObservedCriticV1.features(next);if(!after.equals(world.snapshot()))throw new IllegalStateException("Bootstrap observation advanced/mutated world");}
            Optional<ElapsedSuffixLearnerV1.Update> update=learner==null?Optional.empty():learner.update(state,choices.features().get(selected.index()),expected,transition.reward(),nextState,
                    transition.elapsedTicks(),mode.died(),mode.resolved(),trainActor(key));
            if(learner!=null){verifyPrefix(prior,learner.model(),learner.residual());if(update.isPresent()!=mode.resolved())throw new IllegalStateException("Pending/resolved update mismatch");}
            actualRelief+=transition.mealRelief();bodyReturn+=ElapsedBodyRewardV1.discount(before.tick())*transition.reward();
            chosen.merge(intent.kind().name(),1,Integer::sum);outcomes.merge(outcome.result(),1,Integer::sum);reasons.merge(transition.reason(),1,Integer::sum);
            var oldLedger=before.ledger();var ledger=after.ledger();long effect=outcome.after()==null?-1:outcome.after().tick();
            if(ledger.planted()>oldLedger.planted()&&firstPlant<0)firstPlant=effect;
            if(ledger.eaten()>oldLedger.eaten()&&oldLedger.planted()==0&&oldLedger.produced()==0&&firstSeedMeal<0)firstSeedMeal=effect;
            if(intent.kind()==Kind.DEPOSIT&&outcome.result().equals("COMPLETED")&&before.cargo()>0&&oldLedger.planted()==0&&oldLedger.produced()==0&&firstSeedDeposit<0)firstSeedDeposit=effect;
            if(ledger.harvestCount()>oldLedger.harvestCount()){if(firstHarvest<0)firstHarvest=effect;else if(secondHarvest<0)secondHarvest=effect;}
            evidence.row(map("type","transition","episodeId",key.id(),"decision",decisions,"decisionTick",view.tick(),"selection",selected,
                    "candidateCount",choices.actions().size(),"greedyIndex",choices.greedy(),"selectedAction",action(intent),"selectedScore",choices.scores().get(selected.index()),"greedyScore",choices.scores().get(choices.greedy()),
                    "rngBefore",rngBefore,"rngAfter",rng==null?null:rng.snapshot(),"observationSha256",hash(view),"candidateActionsSha256",hash(choices.actions().stream().map(P3PreflightSupport::action).toList()),
                    "rawActorFeatureMatrixSha256",hash(choices.features()),"candidateScoresSha256",hash(choices.scores()),"critic24Sha256",hash(state),"expectedFeatureSha256",expected==null?null:hash(expected),
                    "nextObservationSha256",next==null?null:hash(next),"nextCritic24Sha256",nextState==null?null:hash(nextState),"beforeSnapshotSha256",hash(before),"afterSnapshotSha256",hash(after),
                    "modelBeforeSha256",model.sha256(),"modelAfterSha256",learner==null?model.sha256():learner.model().sha256(),"learnerBeforeSha256",learnerBefore,"learnerAfterSha256",learner==null?null:hash(learnerState(learner)),
                    "updateMode",mode,"update",update.orElse(null),"actorUpdateEnabled",learner!=null&&trainActor(key),"actorUpdateStepExecuted",update.map(ElapsedSuffixLearnerV1.Update::actorUpdated).orElse(false),"firstGreedySwitchDecisionTick",switchTick,
                    "maskedByVocabulary",choices.masked(),"plantCandidates",plantCandidates,"ripeBushObserved",ripeObserved,"actualBushRipeEvaluatorOnly",before.age()==3,"harvestCandidateOffered",harvestOffered,
                    "result",outcome.result(),"reason",transition.reason(),"elapsedTicks",transition.elapsedTicks(),"completionBody",outcome.after(),"nextDecisionBody",transition.nextDecisionBody(),
                    "diedAtDecisionBoundary",transition.diedAtDecisionBoundary(),"cutoffReached",transition.cutoffReached(),"reward",transition.reward(),"mealRelief",transition.mealRelief(),
                    "beforeLedger",oldLedger,"afterLedger",ledger,"areaDelta",map("hunger",after.hungerArea()-before.hungerArea(),"thirst",after.thirstArea()-before.thirstArea(),"fatigue",after.fatigueArea()-before.fatigueArea()),
                    "afterCompactState",P3DevelopmentPreflight.compact(after)));
        }
        var last=world.snapshot();P3DevelopmentPreflight.verifyAccounting(last);if(world.alive()&&last.tick()!=HORIZON)throw new IllegalStateException("Incomplete alive horizon");
        var score=new P3QualificationV1.Score(key,last.tick(),world.alive(),last.needs(),last.hungerArea(),last.thirstArea(),last.fatigueArea(),last.ledger().eaten(),actualRelief,last.ledger().wastedMeals(),last.ledger().provenMeals());
        var metrics=map("episode",key,"episodeId",key.id(),"score",score,"worldMetrics",world.metrics(),"decisions",decisions,"deathTick",world.alive()?-1:last.tick(),"pendingAtHorizon",last.pendingKind(),
                "opportunitiesByKind",opportunities,"opportunityDecisionsByKind",opportunityDecisions,"chosenByKind",chosen,"actualOutcomes",outcomes,"actualReasons",reasons,"admissionRejections",0,
                "initialPlantCandidateDecisions",initialPlant,"plantCandidateDecisions",plantDecisions,"firstPlantTick",firstPlant,"firstInitialSeedMealTick",firstSeedMeal,"firstInitialSeedDepositTick",firstSeedDeposit,
                "firstHarvestTick",firstHarvest,"secondHarvestTick",secondHarvest,"firstGreedySwitchDecisionTick",switchTick,"observedBushAgeOccurrences",ages,"ripeButUnobservedDecisionCount",unseenRipe,
                "offeredHarvestNotSelectedByGreedy",greedyMissedHarvest,"offeredHarvestNotSelectedByCollector",chosenMissedHarvest,"usefulMeals",last.ledger().usefulMeals(),"usefulRelief",last.ledger().usefulRelief(),
                "provenUsefulRelief",last.ledger().provenRelief(),"unusedNominalRelief",score.unusedPotential(),"discountedBodyReturn",bodyReturn,
                "meanHungerOverActualTicks",last.hungerArea()/last.tick(),"meanThirstOverActualTicks",last.thirstArea()/last.tick(),"meanFatigueOverActualTicks",last.fatigueArea()/last.tick(),
                "episodeUpdates",learner==null?0:learner.updates()-initialUpdates,"episodeActorUpdates",learner==null?0:learner.actorUpdates()-initialActorUpdates,
                "finalSnapshotSha256",hash(last),"finalRng",rng==null?null:rng.snapshot(),"finalModelSha256",learner==null?frozen.sha256():learner.model().sha256(),"noPostDeathTicksInvented",true);
        evidence.row(map("type","episode-complete","metrics",metrics));return new Outcome(score,metrics);
    }
}
