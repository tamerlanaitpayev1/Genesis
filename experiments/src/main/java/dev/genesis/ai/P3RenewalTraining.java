package dev.genesis.ai;

import dev.genesis.core.agent.CandidatePolicyV4;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static dev.genesis.ai.P3TrainingProtocolV2.*;
import static dev.genesis.ai.P3PreflightSupport.hash;
import static dev.genesis.ai.P3PreflightSupport.json;
import static dev.genesis.ai.P3DevelopmentPreflight.map;

/** Explicit bounded phase producer. Never automatically launches another phase or installs a model. */
public final class P3RenewalTraining {
    private P3RenewalTraining(){}
    public static void main(String[] args) throws IOException {run(args,System.out);}
    static void run(String[] args,PrintStream output) throws IOException {
        long started=System.nanoTime();var flags=options(args);Phase phase=Phase.valueOf(P3ArtifactBindings.required(flags,"--phase").toUpperCase(Locale.ROOT));
        checkPhaseFlags(phase,flags);Path root=Path.of("").toAbsolutePath().normalize().toRealPath();
        if(!Files.isRegularFile(root.resolve("settings.gradle")))throw new IOException("Project root required");
        if(Runtime.getRuntime().maxMemory()>256L*1024*1024||Runtime.getRuntime().availableProcessors()>2)throw new IllegalArgumentException("Require at most256MiB heap and2 active processors");
        Path out=P3ArtifactFiles.local(root,P3ArtifactBindings.required(flags,"--out"));if(Files.exists(out))throw new IOException("Use a new output directory; previous attempts are immutable");
        var protectedDirectories=new ArrayList<Path>();
        for(String key:List.of("--preflight-dir","--training-dir","--validation-dir"))if(flags.containsKey(key))protectedDirectories.add(P3ArtifactFiles.local(root,flags.get(key)));
        for(String key:List.of("--native-verification","--prior"))if(flags.containsKey(key))protectedDirectories.add(P3ArtifactFiles.local(root,flags.get(key)).getParent());
        requireOutputDisjoint(out,protectedDirectories);
        var classHashes=P3ArtifactFiles.loadedClasses();var bindings=new P3ArtifactBindings(root,phase,flags,classHashes);
        try(var evidence=new P3Evidence(out,phase,started)) {
            try {
                evidence.file("protocol.json",json(declaration()));for(var copy:bindings.copies.entrySet())evidence.file(copy.getKey(),copy.getValue());
                evidence.file("provenance.json",json(map("protocol",ID,"protocolSha256",hash(declaration()),"phase",phase,"bindings",bindings.provenance,
                        "sourceSetSha256",bindings.sourceHash,"bytecodeSha256",classHashes,"javaVersion",System.getProperty("java.version"),
                        "maximumHeapBytes",Runtime.getRuntime().maxMemory(),"activeProcessors",Runtime.getRuntime().availableProcessors(),
                        "seedExposure","Only this invocation's fixed phase; later phases are not automatically constructed","automaticModelPromotion",false)));
                var learner=phase==Phase.TRAIN?new ElapsedSuffixLearnerV1(bindings.prior,PRIOR_SHA):null;
                var completed=new ArrayList<Episode>();var metrics=new ArrayList<Map<String,Object>>();var scores=new ArrayList<P3QualificationV1.Score>();
                for(Episode episode:plan(phase)) {
                    evidence.check();CandidatePolicyV4 model=phase==Phase.TRAIN?null:episode.arm()==Arm.PRIOR?bindings.prior:bindings.finalModel;
                    var result=P3TrainingEpisode.run(episode,bindings.prior,model,learner,evidence);completed.add(episode);metrics.add(result.metrics());scores.add(result.score());
                    if(phase==Phase.TRAIN&&episode.seed()==11100006&&episode.rotation()==2) {
                        var current=learner.model();verifyPrefix(bindings.prior,current,learner.residual());
                        evidence.file("round-"+episode.round()+"-model.txt",current.encode());evidence.file("round-"+episode.round()+"-state.json",json(P3TrainingEpisode.learnerState(learner)));
                        evidence.row(map("type","round-complete","round",episode.round(),"worldsCompleted",completed.size(),"modelSha256",current.sha256(),
                                "learnerStateSha256",hash(P3TrainingEpisode.learnerState(learner)),"updates",learner.updates(),"actorUpdates",learner.actorUpdates(),"checkpointSelectionAllowed",false));
                    }
                }
                completed(phase,completed);
                CandidatePolicyV4 finalModel=learner==null?bindings.finalModel:learner.model();
                if(learner!=null){verifyPrefix(bindings.prior,finalModel,learner.residual());evidence.file("final-model.txt",finalModel.encode());evidence.file("final-state.json",json(P3TrainingEpisode.learnerState(learner)));}
                Map<String,Object> gate=phase==Phase.TRAIN?null:P3QualificationV1.evaluate(phase,scores);
                evidence.file("metrics.json",json(map("protocol",ID,"phase",phase,"episodes",metrics,"completedEpisodes",completed.size(),"finalModelSha256",finalModel.sha256(),
                        "noPostDeathTicksInvented",true,"independentReplayRequiredBeforeQualification",true,"automaticModelPromotion",false,"naturalSustainabilityClaim",false)));
                if(gate!=null)evidence.file("gate.json",json(gate));
                evidence.row(map("type","complete","protocol",ID,"phase",phase,"episodes",completed.size(),"decisions",evidence.decisions,
                        "updates",learner==null?0:learner.updates(),"actorUpdates",learner==null?0:learner.actorUpdates(),"finalModelSha256",finalModel.sha256(),
                        "measuredGatePassed",gate==null?null:gate.get("passed"),"independentReplayRequired",true,"automaticNextPhase",false));
                var files=evidence.closedFiles();
                evidence.file("completion.json",json(map("format","genesis-p3-phase-completion-v2","status","COMPLETE","protocol",ID,"protocolSha256",hash(declaration()),
                        "phase",phase,"episodes",completed.size(),"decisions",evidence.decisions,"updates",learner==null?0:learner.updates(),"actorUpdates",learner==null?0:learner.actorUpdates(),
                        "sourceSetSha256",bindings.sourceHash,"commonPrerequisitesSha256",bindings.commonHash,"finalModelSha256",finalModel.sha256(),"filesSha256",files,
                        "attemptedRows",evidence.attemptedRows,"completeRows",evidence.completeRows,"elapsedWallSeconds",evidence.elapsed(),"maximumObservedHeapUsedBytes",evidence.maximumHeap,
                        "outputBytesBeforeCompletionFile",evidence.bytes,"measuredGatePassed",gate==null?null:gate.get("passed"),"independentReplayRequired",true,
                        "automaticNextPhase",false,"automaticModelPromotion",false)));
                output.println("P3 "+phase+" completed "+completed.size()+" worlds; "+(gate==null?"exact update replay required":("measured gate "+gate.get("passed")+"; independent replay required"))+"; no automatic next phase or installation. "+out);
            } catch(IOException|RuntimeException|Error failure){evidence.failure(failure);throw failure;}
        }
    }
    static void checkPhaseFlags(Phase phase,Map<String,String> flags) {
        if(phase==Phase.TRAIN&&flags.keySet().stream().anyMatch(k->k.startsWith("--training-")||k.startsWith("--validation-")))throw new IllegalArgumentException("Training cannot consume/select a previous candidate or evaluation");
        if(phase==Phase.VALIDATE&&flags.keySet().stream().anyMatch(k->k.startsWith("--validation-")))throw new IllegalArgumentException("Validation cannot consume a previous validation result");
    }
    /** Inputs have already resolved real existing ancestors, including in-project junction aliases. */
    static void requireOutputDisjoint(Path output,List<Path> protectedDirectories) {
        for(Path directory:protectedDirectories)if(output.startsWith(directory)||directory.startsWith(output))throw new IllegalArgumentException("Output overlaps immutable prerequisite directory");
    }
    static Map<String,String> options(String[] args) {
        if(args.length%2!=0||args.length>40)throw new IllegalArgumentException("Bounded flag/value pairs");var flags=new HashMap<String,String>();
        var allowed=Set.of("--phase","--out","--prior","--expected-prior-sha256","--native-verification","--native-verification-sha256","--preflight-dir","--preflight-replay","--preflight-replay-sha256",
                "--training-dir","--training-replay","--training-replay-sha256","--validation-dir","--validation-replay","--validation-replay-sha256");
        for(int i=0;i<args.length;i+=2)if(!allowed.contains(args[i])||flags.putIfAbsent(args[i],args[i+1])!=null)throw new IllegalArgumentException("Unknown/duplicate option; no cohort, model-selection or budget overrides");
        return Map.copyOf(flags);
    }
}
