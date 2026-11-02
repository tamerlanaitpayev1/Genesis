package dev.genesis.ai;

import dev.genesis.core.agent.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static dev.genesis.ai.P3PreflightSupport.*;
import static dev.genesis.core.agent.WorldAgentProtocol.*;

/** Collector/encoding contracts only. No27-world development preflight or training is executed here. */
class P3PreflightSupportTest {
    @Test void seedAndUnbiasedBoundedChoicesMatchIndependentGoldenVectorAndCheckpoint() {
        assertEquals(0x38a6bbcea240a431L, selectionSeed(7,0));
        var rng=new SelectionRng(7,0);assertEquals(new RngState(206482644419164L,0),rng.snapshot());
        int[] bounds={1,2,3,7,128,17,65,5},expected={0,0,2,3,11,5,14,4};
        for(int i=0;i<bounds.length;i++)assertEquals(expected[i],rng.nextIndex(bounds[i]));
        assertEquals(new RngState(224717240965156L,8),rng.snapshot());
        var replay=SelectionRng.restore(rng.snapshot());
        for(int i=0;i<25;i++)assertEquals(rng.nextIndex(65),replay.nextIndex(65));
        assertEquals(rng.snapshot(),replay.snapshot());
        var rejection=SelectionRng.restore(new RngState(186667457325737L,0));
        assertEquals(2,rejection.nextIndex(3));assertEquals(new RngState(72731834318859L,2),rejection.snapshot());
    }
    @Test void allNineDeclaredSelectionStreamsMatchJavaRandomWithoutTouchingGrowthRng() {
        var firstSeeds=new HashSet<Long>();
        for(long seed:SEEDS)for(int rotation=0;rotation<3;rotation++) {
            long initial=selectionSeed(seed,rotation);assertTrue(firstSeeds.add(initial));
            var expected=new Random(initial);var actual=new SelectionRng(seed,rotation);
            for(int i=0;i<100;i++){int bound=1+i%128;assertEquals(expected.nextInt(bound),actual.nextIndex(bound));}
        }
        assertThrows(IllegalArgumentException.class,()->new SelectionRng(8_100_001,0));
        assertThrows(IllegalArgumentException.class,()->new SelectionRng(23,3));
    }
    @Test void fixedSwitchUsesOnlyStartingDecisionTickAndDoesNotConsumeRandomnessAfterSwitch() {
        var uniformRng=new SelectionRng(23,1);var switchRng=new SelectionRng(23,1);
        for(long tick:new long[]{0,10,40,590,599})assertEquals(select(Collector.UNIFORM,tick,17,4,uniformRng),select(Collector.UNIFORM_UNTIL_600_THEN_GREEDY,tick,17,4,switchRng));
        assertEquals(uniformRng.snapshot(),switchRng.snapshot());var checkpoint=switchRng.snapshot();
        assertEquals(4,select(Collector.UNIFORM_UNTIL_600_THEN_GREEDY,600,17,4,switchRng));
        assertEquals(4,select(Collector.UNIFORM_UNTIL_600_THEN_GREEDY,640,17,4,switchRng));
        assertEquals(checkpoint,switchRng.snapshot());
        assertFalse(uniform(Collector.GREEDY_ZERO,0));assertTrue(uniform(Collector.UNIFORM,2399));
        assertThrows(IllegalArgumentException.class,()->uniform(Collector.UNIFORM,2400));
    }
    @Test void strictPlanContainsExactlyThe27OrderedReusedEpisodesAndRejectsRetryReplacement() {
        var frozen=plan();assertEquals(27,frozen.size());assertEquals(27,new HashSet<>(frozen).size());
        assertEquals(new Episode(7,0,Collector.GREEDY_ZERO),frozen.getFirst());
        assertEquals(new Episode(71,2,Collector.UNIFORM_UNTIL_600_THEN_GREEDY),frozen.getLast());
        verifyCompletedPlan(frozen);assertThrows(IllegalArgumentException.class,()->verifyCompletedPlan(frozen.subList(0,26)));
        var changed=new ArrayList<>(frozen);changed.set(26,frozen.get(25));assertThrows(IllegalArgumentException.class,()->verifyCompletedPlan(changed));
        var reordered=new ArrayList<>(frozen);Collections.swap(reordered,0,1);assertThrows(IllegalArgumentException.class,()->verifyCompletedPlan(reordered));
        assertThrows(IllegalArgumentException.class,()->new Episode(11_100_001,0,Collector.UNIFORM));
    }
    @Test void vocabularyMaskIsObservationOnlyAndDoesNotUseHiddenLightStockOrGrowth() {
        var needs=new Needs(85,35,20,100);
        var a=new SyntheticBerryRenewalWorldV1(23,0,new SyntheticBerryRenewalWorldV1.Config(needs,1,0,0,15,false));
        var b=new SyntheticBerryRenewalWorldV1(23,0,new SyntheticBerryRenewalWorldV1.Config(needs,1,2,0,8,false));
        var beforeA=a.snapshot();var beforeB=b.snapshot();assertEquals(a.observe(),b.observe());
        var model=CandidatePolicyV4.fromWeights(new double[320]);var ca=choices(a.observe(),model);var cb=choices(b.observe(),model);
        assertEquals(ca.actions(),cb.actions());assertEquals(ca.scores(),cb.scores());assertEquals(ca.greedy(),cb.greedy());
        assertEquals(CandidatePolicyV4.candidates(a.observe()).stream().filter(SyntheticBerryRenewalWorldV1::supportedIntent).toList(),ca.actions());
        assertEquals(hash(ca.features()),hash(cb.features()));assertEquals(beforeA,a.snapshot());assertEquals(beforeB,b.snapshot());
        assertTrue(ca.actions().stream().allMatch(SyntheticBerryRenewalWorldV1::supportedIntent));
    }
    @Test void canonicalNestedMapConstructionOrderIsIrrelevantButListOrderAndDoubleBitsRemainExact() {
        var first=new LinkedHashMap<String,Object>();first.put("z",List.of(2,1));first.put("a",Map.of("x",-0.0,"w",0.1));
        var second=new LinkedHashMap<String,Object>();second.put("a",Map.of("w",0.1,"x",-0.0));second.put("z",List.of(2,1));
        assertEquals("{\"a\":{\"w\":0.1,\"x\":-0.0},\"z\":[2,1]}",json(first));assertEquals(json(first),json(second));assertEquals(hash(first),hash(second));
        assertEquals("02e05b1c77e679d6238c57f253ce4f9482b52d75818eacf57c8b60873f24ae13",hash(first));
        assertNotEquals(hash(List.of(1,2)),hash(List.of(2,1)));assertNotEquals(hash(-0.0),hash(0.0));
        assertEquals(Double.doubleToLongBits(0.1),Double.doubleToLongBits(Double.parseDouble(json(0.1))));
        assertThrows(IllegalArgumentException.class,()->json(Double.NaN));
    }
    @Test void suffixGapBoundIgnoresFrozenPrefixAndIsNecessaryRatherThanAForcedPlantAction() {
        var a=new double[320];var b=new double[320];a[0]=1;b[0]=-1;assertEquals(0,suffixGapBound(a,b));
        a[256]=.25;b[256]=-.25;assertEquals(1,suffixGapBound(a,b));a[319]=1;b[319]=-1;assertEquals(4,suffixGapBound(a,b));
    }
    @Test void prefixCertifiedSuccessAndEatingPrefixHarvestDoNotCountAsGreedyRenewalContinuation() {
        // The uniform prefix already produced a second harvest and one certified meal.
        assertFalse(P3DevelopmentPreflight.greedyContinuationMeal(100,600,2,2,0));
        // A greedy meal from that same prefix harvest is useful but not a greedy renewal cycle.
        assertFalse(P3DevelopmentPreflight.greedyContinuationMeal(100,600,2,2,1));
        // A later greedy harvest alone also cannot witness the useful-food continuation.
        assertFalse(P3DevelopmentPreflight.greedyContinuationMeal(100,600,2,3,0));
        assertTrue(P3DevelopmentPreflight.greedyContinuationMeal(100,600,2,3,1));
        assertFalse(P3DevelopmentPreflight.greedyContinuationMeal(650,600,0,2,1));
        assertFalse(P3DevelopmentPreflight.greedyContinuationMeal(100,-1,-1,2,1));
    }
    @Test void prefixSatiationLabelsAnImpossibleUsefulMealOpportunityInsteadOfGreedyFailure() {
        double ceiling=P3DevelopmentPreflight.postSwitchHungerCeiling(0,600);
        assertEquals(1.08,ceiling,1e-10);assertTrue(ceiling<5);
        assertEquals("NO_USEFUL_POST_SWITCH_MEAL_OPPORTUNITY",P3DevelopmentPreflight.continuationStatus(100,600,ceiling,0));
        double stillUseful=P3DevelopmentPreflight.postSwitchHungerCeiling(15,600);
        assertTrue(stillUseful>=5);
        assertEquals("NOT_WITNESSED_WITH_SUFFICIENT_HUNGER_CEILING",P3DevelopmentPreflight.continuationStatus(100,600,stillUseful,0));
        assertEquals("WITNESSED",P3DevelopmentPreflight.continuationStatus(100,600,stillUseful,1));
        assertEquals("NO_FIXED_SWITCH",P3DevelopmentPreflight.continuationStatus(100,-1,-1,0));
        assertThrows(IllegalArgumentException.class,()->P3DevelopmentPreflight.postSwitchHungerCeiling(0,599));
    }
    @Test void flatPrerequisiteParserRejectsDuplicatesNestingAndTrailingGarbage() throws Exception {
        assertEquals(Map.of("status","CHECKS_COMPLETED","flag","true","count","23"),P3DevelopmentPreflight.flatJson("{\"status\":\"CHECKS_COMPLETED\",\"flag\":true,\"count\":23}"));
        assertThrows(java.io.IOException.class,()->P3DevelopmentPreflight.flatJson("{\"x\":true,\"x\":false}"));
        assertThrows(java.io.IOException.class,()->P3DevelopmentPreflight.flatJson("{\"x\":{\"status\":true}}"));
        assertThrows(java.io.IOException.class,()->P3DevelopmentPreflight.flatJson("{\"x\":true,}"));
        assertThrows(java.io.IOException.class,()->P3DevelopmentPreflight.flatJson("{\"x\":true}junk"));
        assertThrows(java.io.IOException.class,()->P3DevelopmentPreflight.requireParity("{\"status\":\"CHECKS_COMPLETED\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    @Test void prerequisiteParserEnforcesPublishedNumericLimits() throws Exception {
        var fixture=parityParserFixture();assertEquals("CHECKS_COMPLETED",P3DevelopmentPreflight.requireParity(json(fixture).getBytes(java.nio.charset.StandardCharsets.UTF_8)).get("status"));
        for(var mutation:Map.<String,Object>of("secondHarvestHungerRelief",35.1,"wallMillis",120001,"randomTickRuleOriginal","bad","activeTicks",2401,"traceBytes",262145).entrySet()) {
            var changed=new HashMap<>(fixture);changed.put(mutation.getKey(),mutation.getValue());
            assertThrows(java.io.IOException.class,()->P3DevelopmentPreflight.requireParity(json(changed).getBytes(java.nio.charset.StandardCharsets.UTF_8)),mutation.getKey());
        }
    }
    /** In-memory parser test values only; never written or supplied as native prerequisite evidence. */
    static Map<String,Object> parityParserFixture() {
        var value=new HashMap<String,Object>();
        value.put("format","genesis-p3-native-berry-parity-v1");value.put("status","CHECKS_COMPLETED");
        for(String key:List.of("directedOnly","completedStateDiskReopen","randomTickRuleRestored"))value.put(key,true);
        for(String key:List.of("learnedAutonomyClaim","naturalGrowthClaim","fullTrajectoryEqualityClaim","pendingWorkReopen","deathBeforeEffect","chunkUnload"))value.put(key,false);
        value.putAll(Map.of("rngDrawComparisons",128,"brightRuleCases",8,"darkRuleCases",8,"paidPlantOperations",1,"harvestOperations",2,"completedUsefulMeals",3,"secondHarvestUsefulMeals",1,"secondHarvestHungerRelief",15.0));
        value.putAll(Map.of("priorBerryStockBeforeSecondHarvest",0,"initialBerries",1,"producedBerries",4,"plantedBerries",1,"eatenBerries",3,"retainedBerries",1,"randomTickRuleOriginal",0,"randomTickRuleAtCompletion",0));
        value.putAll(Map.of("growthProfile",BerryGrowthClockV1.CONTRACT,"growthIntervalTicks",20,"developmentSeed",23,"nativeLightingQuery","getBaseLightLevel(cell.up(),0)","traceFile","observed-growth-and-actions.ndjson","activeTicks",484,"wallMillis",2107,"traceBytes",12428));
        for(String key:List.of("traceSha256","growthHelperClassResourceSha256","nativeFixtureClassResourceSha256","nativeFixtureInnerClassResourceSha256"))value.put(key,"a".repeat(64));
        return value;
    }
}
