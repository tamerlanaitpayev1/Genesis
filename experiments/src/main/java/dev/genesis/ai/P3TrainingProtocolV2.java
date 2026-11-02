package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV4;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/** Prospective phase/selection contract. Merely enumerating plans constructs no world and opens no cohort. */
final class P3TrainingProtocolV2 {
    static final String ID="p3-renewal-training-v2-clock600-critic-first-frozen256-20261030";
    static final String PRIOR_SHA="60822a46b001bb936efaaa6f9c569c0ad01f7a79cb7d2f4dce2c00170ae9a451";
    static final String RNG_DOMAIN="genesis-p3-renewal-training-selection-v2";
    static final String CONTROLLER="p3-renewal-v2:"+PRIOR_SHA;
    static final int HORIZON=2400, SWITCH=600, ROW_BYTES=8192, INTERNAL_SECONDS=180, OUTER_SECONDS=240;
    enum Phase {
        TRAIN(54,12960,128), VALIDATE(24,5760,64), TEST(36,8640,96);
        final int episodes,decisions,outputMiB;
        Phase(int episodes,int decisions,int outputMiB){this.episodes=episodes;this.decisions=decisions;this.outputMiB=outputMiB;}
    }
    enum Arm { COLLECTED, PRIOR, FINAL }
    record Episode(Phase phase,int round,long seed,int rotation,Arm arm) {
        Episode {
            Objects.requireNonNull(phase);Objects.requireNonNull(arm);
            boolean seedAllowed=switch(phase){case TRAIN->seed>=11100001&&seed<=11100006;case VALIDATE->seed>=11900001&&seed<=11900004;case TEST->seed>=12700001&&seed<=12700006;};
            if(!seedAllowed||rotation<0||rotation>2||phase==Phase.TRAIN&&(round<0||round>2||arm!=Arm.COLLECTED)
                    ||phase!=Phase.TRAIN&&(round!=-1||arm==Arm.COLLECTED))throw new IllegalArgumentException("Only declared phase cohorts/arms");
        }
        String id(){return phase.name().toLowerCase(Locale.ROOT)+"-r"+round+"-s"+seed+"-f"+rotation+"-"+arm.name().toLowerCase(Locale.ROOT);}
    }
    static List<Episode> plan(Phase phase) {
        var result=new ArrayList<Episode>();
        if(phase==Phase.TRAIN){for(int round=0;round<3;round++)for(long seed=11100001;seed<=11100006;seed++)for(int rotation=0;rotation<3;rotation++)result.add(new Episode(phase,round,seed,rotation,Arm.COLLECTED));}
        else {long start=phase==Phase.VALIDATE?11900001:12700001;int count=phase==Phase.VALIDATE?4:6;
            for(long seed=start;seed<start+count;seed++)for(int rotation=0;rotation<3;rotation++) {
                boolean priorFirst=((seed-start)+rotation)%2==0;
                result.add(new Episode(phase,-1,seed,rotation,priorFirst?Arm.PRIOR:Arm.FINAL));
                result.add(new Episode(phase,-1,seed,rotation,priorFirst?Arm.FINAL:Arm.PRIOR));
            }
        }return List.copyOf(result);
    }
    static void completed(Phase phase,List<Episode> episodes){if(!plan(phase).equals(episodes)||episodes.size()!=phase.episodes)throw new IllegalArgumentException("Incomplete or altered phase plan");}
    static double epsilon(Episode episode,long decisionTick) {
        if(decisionTick<0||decisionTick>=HORIZON)throw new IllegalArgumentException("Starting decision tick required");
        if(episode.phase()!=Phase.TRAIN)return 0;
        return episode.round()==0?(decisionTick<SWITCH?1:0):.20;
    }
    static boolean trainActor(Episode episode){return episode.phase()==Phase.TRAIN&&episode.round()>0;}
    record Selection(int index,double epsilon,int explorationCoin,boolean explored){}
    static Selection select(Episode episode,long tick,int candidates,int greedy,Rng rng) {
        if(candidates<1||candidates>128||greedy<0||greedy>=candidates)throw new IllegalArgumentException("Bounded candidate list required");
        double epsilon=epsilon(episode,tick);
        if(epsilon==0)return new Selection(greedy,0,-1,false);
        Objects.requireNonNull(rng);
        if(epsilon==1)return new Selection(rng.nextIndex(candidates),1,-1,true);
        int coin=rng.nextIndex(5);boolean explored=coin==0;
        return new Selection(explored?rng.nextIndex(candidates):greedy,.20,coin,explored);
    }
    record RngState(long state48,long rawDraws){}
    static final class Rng {
        static final long MULT=0x5deece66dL,MASK=(1L<<48)-1;
        long state,draws;
        Rng(Episode episode){if(episode.phase()!=Phase.TRAIN)throw new IllegalArgumentException("Evaluation has no selection RNG");state=(selectionSeed(episode)^MULT)&MASK;}
        private Rng(long state,long draws){if(state<0||state>MASK||draws<0||draws>100000)throw new IllegalArgumentException("Invalid RNG checkpoint");this.state=state;this.draws=draws;}
        static Rng restore(RngState value){return new Rng(value.state48(),value.rawDraws());}
        RngState snapshot(){return new RngState(state,draws);}
        int nextIndex(int bound){if(bound<1||bound>128)throw new IllegalArgumentException("Bound1..128");int bits=next31(),value;if((bound&-bound)==bound)return(int)((bound*(long)bits)>>31);while(bits-(value=bits%bound)+(bound-1)<0)bits=next31();return value;}
        int next31(){if(++draws>100000)throw new IllegalStateException("Choice RNG cap");state=(state*MULT+11)&MASK;return(int)(state>>>17);}
    }
    static long selectionSeed(Episode episode){if(episode.phase()!=Phase.TRAIN)throw new IllegalArgumentException("Only declared training selection seed");
        String input=RNG_DOMAIN+"|"+episode.round()+"|"+episode.seed()+"|"+episode.rotation();
        try{return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8))).getLong();}
        catch(NoSuchAlgorithmException impossible){throw new AssertionError(impossible);}
    }
    static void verifyPrefix(CandidatePolicyV4 prior,CandidatePolicyV4 current,double[] residual) {
        double[] a=prior.weights(),b=current.weights();if(residual.length!=320)throw new IllegalArgumentException("Residual shape");
        for(int i=0;i<256;i++)if(Double.doubleToLongBits(a[i])!=Double.doubleToLongBits(b[i])||Double.doubleToLongBits(residual[i])!=0)
            throw new IllegalStateException("Frozen actor prefix changed at "+i);
    }
    static Map<String,Object> declaration(){return P3DevelopmentPreflight.map("protocol",ID,"priorSha256",PRIOR_SHA,"world",SyntheticBerryRenewalWorldV1.WORLD_REVISION,
            "config",SyntheticBerryRenewalWorldV1.Config.emptyPlot(),"horizon",HORIZON,"trainPlan",plan(Phase.TRAIN),"validationPlan",plan(Phase.VALIDATE),"testPlan",plan(Phase.TEST),
            "round0","critic only: uniform until starting decision tick600, then greedy; no interruption or event switch",
            "round1And2","epsilon .20 throughout: unbiased nextInt(5)==0 then unbiased nextInt(candidateCount); otherwise first greedy maximum",
            "selectionRng",RNG_DOMAIN+"|round|seed|rotation;SHA256 UTF8 first64bits big-endian;JavaRandom48;explicit state/rawDraws",
            "growthRng",BerryGrowthClockV1.CONTRACT,"actor",ElapsedSuffixLearnerV1.METHOD,"reward",ElapsedBodyRewardV1.CONTRACT,"critic",BerryObservedCriticV1.CONTRACT,"lineage",RenewalFoodLedgerV1.CONTRACT,
            "pendingHorizonUpdate",false,"resolvedAliveHorizonBootstrap","final local observation without time advancement","deathBootstrap",0,
            "candidateMask","unchanged supportedIntent vocabulary only; no world argument","finalCheckpointOnly",true,"additionalEpisodesAllowed",false,
            "rowBytes",ROW_BYTES,"internalSeconds",INTERNAL_SECONDS,"outerSeconds",OUTER_SECONDS,"heapMiB",256,"activeProcessors",2,"liveWorlds",1,
            "phaseBounds",List.of(phaseBound(Phase.TRAIN),phaseBound(Phase.VALIDATE),phaseBound(Phase.TEST)),
            "qualification",P3DevelopmentPreflight.map("contract",P3QualificationV1.CONTRACT,"validationCertifiedWorlds",10,"validationPairs",12,"validationEachRotation",3,
                    "testCertifiedWorlds",15,"testPairs",18,"testEachRotation",5,"pairedMeanHungerBenefitAtLeast",5.0,"perWorldMeanHungerRegressionAtMost",2.0,
                    "otherNeedsRegressionAtMost",2.0,"healthTolerance",1e-7,"subthresholdMealsAllowed",0,"unusedPotentialAtMost",20.0,"unusedPotentialTolerance",1e-7),
            "automaticModelPromotion",false,"naturalSustainabilityClaim",false);}
    static Map<String,Object> phaseBound(Phase phase){return P3DevelopmentPreflight.map("phase",phase,"episodes",phase.episodes,"maximumDecisions",phase.decisions,
            "outputBytes",phase.outputMiB*1024L*1024,"traceBytes",(phase.outputMiB-8)*1024L*1024,"metadataBytes",8L*1024*1024,"failureReserveBytes",8192);}
}
