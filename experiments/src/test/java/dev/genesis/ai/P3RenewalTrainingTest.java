package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV4;
import dev.genesis.core.agent.WorldAgentProtocol.Needs;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.genesis.ai.P3TrainingProtocolV2.*;

/** Pure arithmetic/artifact/gate fixtures. No fresh world, cohort rollout or producer phase is executed. */
class P3RenewalTrainingTest {
    static Episode training(int round){return new Episode(Phase.TRAIN,round,11100001,0,Arm.COLLECTED);}
    @Test void allAndOnlyTheFixedPhasePlansAreAllowedAndMatchedArmOrderIsDeclared() {
        assertEquals(54,plan(Phase.TRAIN).size());assertEquals(24,plan(Phase.VALIDATE).size());assertEquals(36,plan(Phase.TEST).size());
        for(Phase phase:Phase.values()){completed(phase,plan(phase));assertEquals(phase.episodes,new HashSet<>(plan(phase)).size());
            var swapped=new ArrayList<>(plan(phase));Collections.swap(swapped,0,1);assertThrows(IllegalArgumentException.class,()->completed(phase,swapped));}
        assertEquals(Arm.PRIOR,plan(Phase.VALIDATE).get(0).arm());assertEquals(Arm.FINAL,plan(Phase.VALIDATE).get(1).arm());
        assertEquals(Arm.FINAL,plan(Phase.VALIDATE).get(2).arm());assertEquals(Arm.PRIOR,plan(Phase.VALIDATE).get(3).arm());
        assertThrows(IllegalArgumentException.class,()->new Episode(Phase.TRAIN,0,8100001,0,Arm.COLLECTED));
        assertThrows(IllegalArgumentException.class,()->new Episode(Phase.TRAIN,3,11100001,0,Arm.COLLECTED));
        assertThrows(IllegalArgumentException.class,()->new Episode(Phase.VALIDATE,-1,11100001,0,Arm.PRIOR));
    }
    @Test void independentRngGoldenAndTheExplicitPointTwoMixtureMatchIncludingGreedyByChance() {
        assertEquals(0x69f4308a6a5a7a02L,selectionSeed(training(0)));var rng=new Rng(training(0));
        assertEquals(new RngState(53393770323055L,0),rng.snapshot());int[] bounds={1,2,3,7,128,17,65,5},expected={0,0,2,2,120,8,47,2};
        for(int i=0;i<bounds.length;i++)assertEquals(expected[i],rng.nextIndex(bounds[i]));assertEquals(new RngState(75056841032087L,8),rng.snapshot());
        var restored=Rng.restore(rng.snapshot());for(int i=0;i<12;i++)assertEquals(rng.nextIndex(17),restored.nextIndex(17));
        var mixed=new Rng(training(1));int[] coins={2,3,2,0};for(int i=0;i<4;i++){var selection=select(training(1),i*10,7,3,mixed);assertEquals(coins[i],selection.explorationCoin());assertEquals(3,selection.index());assertEquals(i==3,selection.explored());}
        assertEquals(new RngState(268666226551292L,5),mixed.snapshot());
        for(Episode key:plan(Phase.TRAIN)){var actual=new Rng(key);var standard=new Random(selectionSeed(key));for(int i=0;i<16;i++)assertEquals(standard.nextInt(1+i%128),actual.nextIndex(1+i%128));}
    }
    @Test void roundZeroClockSwitchDoesNotInterruptWorkOrEnableActorUpdates() {
        var episode=training(0);var rng=new Rng(episode);assertEquals(1,epsilon(episode,599));assertEquals(0,epsilon(episode,600));assertFalse(trainActor(episode));
        select(episode,590,7,3,rng);var state=rng.snapshot();assertEquals(3,select(episode,640,7,3,rng).index());assertEquals(state,rng.snapshot());
        assertEquals(.20,epsilon(training(1),0));assertEquals(.20,epsilon(training(2),2399));assertTrue(trainActor(training(1)));
        var evaluation=plan(Phase.VALIDATE).getFirst();assertEquals(0,epsilon(evaluation,0));assertEquals(2,select(evaluation,0,7,2,null).index());assertFalse(trainActor(evaluation));
        assertThrows(IllegalArgumentException.class,()->epsilon(episode,2400));
    }
    @Test void expectedFeaturesMatchTheActualMixtureInsteadOfSelectedActionOrUniformAssumption() {
        double[] first=new double[320],second=new double[320];first[256]=1;second[256]=-1;
        assertEquals(.8,ElapsedSuffixLearnerV1.expectedFeatures(List.of(first,second),0,.20)[256],1e-15);
        assertEquals(0,ElapsedSuffixLearnerV1.expectedFeatures(List.of(first,second),0,1)[256]);
        assertEquals(1,ElapsedSuffixLearnerV1.expectedFeatures(List.of(first,second),0,0)[256]);
    }
    @Test void pendingAndDeathAreDistinctAndTheAdministrativeHorizonStillBootstraps() {
        assertEquals(new P3TrainingEpisode.UpdateMode(false,false,false),P3TrainingEpisode.updateMode("ACCEPTED",true));
        assertEquals(new P3TrainingEpisode.UpdateMode(true,true,false),P3TrainingEpisode.updateMode("COMPLETED",false));
        assertEquals(new P3TrainingEpisode.UpdateMode(true,true,false),P3TrainingEpisode.updateMode("DIED",false));
        assertEquals(new P3TrainingEpisode.UpdateMode(true,false,true),P3TrainingEpisode.updateMode("COMPLETED",true));
        assertEquals(new P3TrainingEpisode.UpdateMode(true,false,true),P3TrainingEpisode.updateMode("CANCELLED",true));
        assertThrows(IllegalArgumentException.class,()->P3TrainingEpisode.updateMode("ACCEPTED",false));
        assertThrows(IllegalArgumentException.class,()->P3TrainingEpisode.updateMode("DIED",true));
        var prior=CandidatePolicyV4.fromWeights(new double[320]);var learner=new ElapsedSuffixLearnerV1(prior,prior.sha256());
        double[] state=new double[24],chosen=new double[320],mean=new double[320];state[0]=1;chosen[256]=1;
        assertTrue(learner.update(state,chosen,mean,.5,null,2400,false,false,true).isEmpty());assertEquals(0,learner.updates());assertArrayEquals(new double[320],learner.residual());
        assertTrue(learner.update(state,chosen,mean,.5,new double[24],20,false,true,false).isPresent());assertEquals(1,learner.updates());assertEquals(0,learner.actorUpdates());assertArrayEquals(new double[320],learner.residual());assertNotEquals(0,learner.valueWeights()[0]);
        learner.update(state,chosen,mean,.5,null,20,true,true,true);assertEquals(1,learner.actorUpdates());verifyPrefix(prior,learner.model(),learner.residual());
        double[] changed=learner.model().weights();changed[0]=.01;assertThrows(IllegalStateException.class,()->verifyPrefix(prior,CandidatePolicyV4.fromWeights(changed),learner.residual()));
    }
    @Test void everyStrictValidationGateCanRefuseOpeningTestEvenWithApparentFoodSuccess() {
        var baseline=scores(Phase.VALIDATE);var gate=P3QualificationV1.evaluate(Phase.VALIDATE,baseline);assertEquals(true,gate.get("passed"));
        assertDoesNotThrow(()->P3ArtifactBindings.requireValidationGate(roundTrip(gate)));
        var waste=new ArrayList<>(baseline);replaceFirstFinal(waste,4,85,1,1,2400,true,new Needs(40,35,15,100),40*2400.0);
        var badFood=P3QualificationV1.evaluate(Phase.VALIDATE,waste);assertEquals(false,badFood.get("foodCare"));assertEquals(false,badFood.get("passed"));assertThrows(IllegalStateException.class,()->P3ArtifactBindings.requireValidationGate(roundTrip(badFood)));
        var lateDeath=new ArrayList<>(baseline);replaceFirstFinal(lateDeath,3,85,0,1,2000,false,new Needs(40,35,15,0),20*2000.0);
        var dead=P3QualificationV1.evaluate(Phase.VALIDATE,lateDeath);assertEquals(false,dead.get("allHorizonAlive"));assertEquals(false,dead.get("meanBenefitApplicable"));assertEquals(false,dead.get("passed"));
        var meanRegression=new ArrayList<>(baseline);replaceFirstFinal(meanRegression,3,85,0,1,2400,true,new Needs(40,35,15,100),52.001*2400);
        assertEquals(false,P3QualificationV1.evaluate(Phase.VALIDATE,meanRegression).get("everyMeanHungerRegressionWithin2"));
        assertThrows(IllegalArgumentException.class,()->P3QualificationV1.evaluate(Phase.VALIDATE,baseline.subList(0,22)));
    }
    @Test void aggregateTenOfTwelveDoesNotExcuseFailureOfTheRotationFloor() {
        var scores=new ArrayList<>(scores(Phase.VALIDATE));int removed=0;
        for(int i=0;i<scores.size()&&removed<2;i++){var s=scores.get(i);if(s.episode().arm()==Arm.FINAL&&s.episode().rotation()==0){scores.set(i,new P3QualificationV1.Score(s.episode(),s.ticks(),s.alive(),s.needs(),s.hungerArea(),s.thirstArea(),s.fatigueArea(),s.actualMeals(),s.actualRelief(),s.subthresholdMeals(),0));removed++;}}
        var gate=P3QualificationV1.evaluate(Phase.VALIDATE,scores);assertEquals(10,gate.get("certifiedUsefulMealWorlds"));assertEquals(false,gate.get("capability"));assertEquals(false,gate.get("passed"));
        assertEquals(true,P3QualificationV1.evaluate(Phase.TEST,scores(Phase.TEST)).get("passed"));
    }
    @Test void typedBoundedJsonAndOptionsRejectAmbiguousEvidenceAndPhaseBypasses() {
        assertEquals(27L,P3ArtifactJson.object(P3ArtifactJson.parse("{\"worlds\":27}")).get("worlds"));
        assertEquals(Double.doubleToLongBits(-0.0),Double.doubleToLongBits((Double)P3ArtifactJson.parse("-0.0")));
        for(String bad:List.of("{\"x\":null,\"x\":true}","[1,]","01","1e999","true false","[".repeat(50)+"0"+"]".repeat(50)))assertThrows(IllegalArgumentException.class,()->P3ArtifactJson.parse(bad));
        assertThrows(IllegalArgumentException.class,()->P3RenewalTraining.options(new String[]{"--seed","1"}));
        assertThrows(IllegalArgumentException.class,()->P3RenewalTraining.checkPhaseFlags(Phase.TRAIN,Map.of("--training-dir","previous")));
        assertThrows(IllegalArgumentException.class,()->P3RenewalTraining.checkPhaseFlags(Phase.VALIDATE,Map.of("--validation-dir","previous")));
        var parent=java.nio.file.Path.of("runs").toAbsolutePath().normalize();var input=parent.resolve("closed-input");
        assertThrows(IllegalArgumentException.class,()->P3RenewalTraining.requireOutputDisjoint(input.resolve("new-output"),List.of(input)));
        assertThrows(IllegalArgumentException.class,()->P3RenewalTraining.requireOutputDisjoint(parent,List.of(input)));
        assertDoesNotThrow(()->P3RenewalTraining.requireOutputDisjoint(parent.resolve("separate-output"),List.of(input)));
    }
    static Map<String,Object> roundTrip(Object value){return P3ArtifactJson.object(P3ArtifactJson.parse(P3PreflightSupport.json(value)));}
    /** Invented numeric unit fixtures for the pure gate only, never written as experiment evidence. */
    static List<P3QualificationV1.Score> scores(Phase phase){var result=new ArrayList<P3QualificationV1.Score>();for(Episode e:plan(phase)){boolean trained=e.arm()==Arm.FINAL;result.add(new P3QualificationV1.Score(e,2400,true,new Needs(trained?40:50,35,15,100),2400.0*(trained?40:50),35*2400.0,15*2400.0,trained?3:1,trained?85:35,0,trained?1:0));}return result;}
    static void replaceFirstFinal(List<P3QualificationV1.Score> scores,int meals,double relief,int waste,int proven,long ticks,boolean alive,Needs needs,double hungerArea){for(int i=0;i<scores.size();i++)if(scores.get(i).episode().arm()==Arm.FINAL){var old=scores.get(i);scores.set(i,new P3QualificationV1.Score(old.episode(),ticks,alive,needs,hungerArea,35.0*ticks,15.0*ticks,meals,relief,waste,proven));return;}throw new AssertionError();}
}
