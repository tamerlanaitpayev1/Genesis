package dev.genesis.ai;

import dev.genesis.core.agent.WorldAgentProtocol.Needs;
import java.util.*;
import static dev.genesis.ai.P3TrainingProtocolV2.*;
import static dev.genesis.ai.P3DevelopmentPreflight.map;

/** Frozen engineering gates, not a statistical population claim or model installer. */
final class P3QualificationV1 {
    static final String CONTRACT="p3-qualification-v1-benefit5-perworld2-no-wasteful-meals-potential20-health1e-7";
    record Score(Episode episode,long ticks,boolean alive,Needs needs,double hungerArea,double thirstArea,double fatigueArea,
                 int actualMeals,double actualRelief,int subthresholdMeals,int provenUsefulMeals) {
        Score {Objects.requireNonNull(episode);Objects.requireNonNull(needs);if(ticks<1||ticks>HORIZON||actualMeals<0||subthresholdMeals<0||subthresholdMeals>actualMeals||provenUsefulMeals<0||provenUsefulMeals>actualMeals
                ||!Double.isFinite(actualRelief)||actualRelief<0||actualRelief>35.0*actualMeals+1e-7||!Double.isFinite(hungerArea)||!Double.isFinite(thirstArea)||!Double.isFinite(fatigueArea)
                ||hungerArea<0||thirstArea<0||fatigueArea<0)throw new IllegalArgumentException("Bounded measured score required");}
        double unusedPotential(){return 35.0*actualMeals-actualRelief;}
    }
    static Map<String,Object> evaluate(Phase phase,List<Score> scores) {
        if(phase==Phase.TRAIN)throw new IllegalArgumentException("Training is not qualification");
        completed(phase,scores.stream().map(Score::episode).toList());
        var grouped=new LinkedHashMap<String,EnumMap<Arm,Score>>();
        for(Score score:scores){String id=score.episode.seed()+"-"+score.episode.rotation();var arms=grouped.computeIfAbsent(id,unused->new EnumMap<>(Arm.class));if(arms.put(score.episode.arm(),score)!=null)throw new IllegalArgumentException("Duplicate pair arm");}
        var pairs=new ArrayList<Map<String,Object>>();int usefulWorlds=0;int[] rotationSuccesses=new int[3];double totalHungerBenefit=0;
        boolean allHorizonAlive=true,health=true,otherNeeds=true,perWorldHunger=true,foodCare=true;
        for(var item:grouped.entrySet()) {
            Score prior=Objects.requireNonNull(item.getValue().get(Arm.PRIOR)),candidate=Objects.requireNonNull(item.getValue().get(Arm.FINAL));
            boolean live=prior.alive&&candidate.alive&&prior.ticks==HORIZON&&candidate.ticks==HORIZON;
            boolean healthOkay=candidate.needs.health()+1e-7>=prior.needs.health();
            double hungerBenefit=(prior.hungerArea-candidate.hungerArea)/HORIZON;
            boolean hungerOkay=-hungerBenefit<=2.0;
            boolean needsOkay=(candidate.thirstArea-prior.thirstArea)/HORIZON<=2.0&&(candidate.fatigueArea-prior.fatigueArea)/HORIZON<=2.0
                    &&candidate.needs.hunger()-prior.needs.hunger()<=2.0&&candidate.needs.thirst()-prior.needs.thirst()<=2.0&&candidate.needs.fatigue()-prior.needs.fatigue()<=2.0;
            boolean foodOkay=candidate.subthresholdMeals==0&&candidate.unusedPotential()>=-1e-7&&candidate.unusedPotential()<=20.0+1e-7;
            boolean useful=candidate.provenUsefulMeals>0;if(useful){usefulWorlds++;rotationSuccesses[candidate.episode.rotation()]++;}
            allHorizonAlive&=live;health&=healthOkay;otherNeeds&=needsOkay;perWorldHunger&=hungerOkay;foodCare&=foodOkay;totalHungerBenefit+=hungerBenefit;
            pairs.add(map("pair",item.getKey(),"prior",prior,"final",candidate,"bothHorizonAlive",live,"healthNonregression",healthOkay,
                    "otherNeedsWithin2",needsOkay,"meanHungerRegressionWithin2",hungerOkay,"candidateFoodCare",foodOkay,
                    "candidateCertifiedUsefulMeal",useful,"horizonNormalizedHungerBenefit",hungerBenefit,"burdenComparisonApplicable",live,
                    "priorUnusedPotential",prior.unusedPotential(),"candidateUnusedPotential",candidate.unusedPotential()));
        }
        int required=phase==Phase.VALIDATE?10:15,requiredPerRotation=phase==Phase.VALIDATE?3:5;
        boolean capability=usefulWorlds>=required&&Arrays.stream(rotationSuccesses).allMatch(count->count>=requiredPerRotation);
        double meanBenefit=totalHungerBenefit/grouped.size();boolean benefit=allHorizonAlive&&meanBenefit>=5.0;
        boolean passed=allHorizonAlive&&health&&otherNeeds&&perWorldHunger&&foodCare&&capability&&benefit;
        return map("contract",CONTRACT,"phase",phase,"passed",passed,"pairs",pairs,"pairedWorlds",grouped.size(),"certifiedUsefulMealWorlds",usefulWorlds,
                "certifiedWorldsByRotation",List.of(rotationSuccesses[0],rotationSuccesses[1],rotationSuccesses[2]),"requiredUsefulWorlds",required,"requiredPerRotation",requiredPerRotation,
                "allHorizonAlive",allHorizonAlive,"healthNonregression",health,"otherNeedsWithin2",otherNeeds,"everyMeanHungerRegressionWithin2",perWorldHunger,
                "foodCare",foodCare,"capability",capability,"meanHungerBenefit",meanBenefit,"meanBenefitApplicable",allHorizonAlive,"meanBenefitAtLeast5",benefit,
                "automaticModelPromotion",false,"scope","Accelerated synthetic fixture only; rotations correlated; later native transfer requires its own protocol");
    }
}
