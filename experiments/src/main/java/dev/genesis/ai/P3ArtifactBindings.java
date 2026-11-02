package dev.genesis.ai;

import dev.genesis.core.agent.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static dev.genesis.ai.P3ArtifactJson.*;
import static dev.genesis.ai.P3PreflightSupport.hash;
import static dev.genesis.ai.P3PreflightSupport.hashBytes;
import static dev.genesis.ai.P3TrainingProtocolV2.*;
import static dev.genesis.ai.P3DevelopmentPreflight.map;

/** Every prerequisite is read and cryptographically bound before any phase world is constructed. */
final class P3ArtifactBindings {
    static final String TRAIN_AUDIT="p3-renewal-training-exact-replay-v2", EVAL_AUDIT="p3-renewal-evaluation-exact-replay-v2";
    final Path root;final CandidatePolicyV4 prior,finalModel;final String commonHash,sourceHash;
    final Map<String,Object> provenance;final Map<String,byte[]> copies=new TreeMap<>();
    P3ArtifactBindings(Path root,Phase phase,Map<String,String> flags,Map<String,String> classHashes) throws IOException {
        this.root=root;sourceHash=hash(classHashes);
        Path priorPath=path(flags,"--prior");byte[] priorBytes=P3ArtifactFiles.read(priorPath,AgentPolicy.MAX_MODEL_BYTES);
        require(PRIOR_SHA.equals(required(flags,"--expected-prior-sha256"))&&PRIOR_SHA.equals(hashBytes(priorBytes)),"Pinned canonical zero V4 prior required");
        prior=CandidatePolicyV4.decode(P3ArtifactFiles.text(priorBytes));require(PRIOR_SHA.equals(prior.sha256()),"Prior decoded hash differs");copies.put("prior-model.txt",priorBytes);
        Path nativePath=path(flags,"--native-verification");byte[] nativeBytes=approved(nativePath,required(flags,"--native-verification-sha256"),8192);
        var nativeFields=P3DevelopmentPreflight.requireParity(nativeBytes);
        require(classHashes.get(BerryGrowthClockV1.class.getName()).equals(nativeFields.get("growthHelperClassResourceSha256")),"Native growth helper differs");
        Path nativeTracePath=P3ArtifactFiles.local(root,nativePath.getParent().resolve("observed-growth-and-actions.ndjson").toString());
        byte[] nativeTrace=P3ArtifactFiles.read(nativeTracePath,256*1024);
        require(hashBytes(nativeTrace).equals(nativeFields.get("traceSha256"))&&nativeTrace.length==Long.parseLong(nativeFields.get("traceBytes")),"Native trace differs");
        copies.put("native-verification.json",nativeBytes);copies.put("native-trace.ndjson",nativeTrace);
        Path preflight=path(flags,"--preflight-dir");var preflightFiles=preflightFiles(preflight);
        require(preflightFiles.get("native-parity-verification.json").equals(hashBytes(nativeBytes))&&preflightFiles.get("native-parity-source.ndjson").equals(hashBytes(nativeTrace)),"Preflight native proof differs");
        Path preflightAuditPath=path(flags,"--preflight-replay");byte[] preflightAuditBytes=approved(preflightAuditPath,required(flags,"--preflight-replay-sha256"),128*1024);
        var preflightAudit=object(P3ArtifactJson.parse(P3ArtifactFiles.text(preflightAuditBytes)));
        require("p3-development-exact-replay-v1".equals(string(preflightAudit,"audit"))&&Boolean.TRUE.equals(preflightAudit.get("passed"))&&integer(preflightAudit,"worlds")==27
                &&integer(preflightAudit,"learningUpdates")==0&&Boolean.FALSE.equals(preflightAudit.get("freshSeedsOpened")),"Completed independent preflight replay required");
        require(hashBytes(nativeBytes).equals(string(preflightAudit,"approvedNativeVerificationSha256")),"Preflight audit native binding differs");
        sameHashes(preflightFiles,object(preflightAudit.get("inputSha256")),"preflight replay");
        copies.put("preflight-replay.json",preflightAuditBytes);
        commonHash=hash(map("prior",PRIOR_SHA,"nativeVerification",hashBytes(nativeBytes),"nativeTrace",hashBytes(nativeTrace),"preflightFiles",preflightFiles,"preflightReplay",hashBytes(preflightAuditBytes)));
        var binding=map("commonPrerequisitesSha256",commonHash,"priorPath",relative(priorPath),"nativeVerificationPath",relative(nativePath),"nativeVerificationSha256",hashBytes(nativeBytes),
                "preflightDirectory",relative(preflight),"preflightFiles",preflightFiles,"preflightReplayPath",relative(preflightAuditPath),"preflightReplaySha256",hashBytes(preflightAuditBytes),
                "sourceSetSha256",sourceHash,"externalNativePass","Root must verify the real external GameTest before supplying its approved SHA");
        if(phase==Phase.TRAIN){finalModel=null;provenance=Map.copyOf(binding);return;}
        Path training=path(flags,"--training-dir");var train=completedPhase(training,Phase.TRAIN);
        byte[] finalBytes=P3ArtifactFiles.read(training.resolve("final-model.txt"),AgentPolicy.MAX_MODEL_BYTES);
        finalModel=CandidatePolicyV4.decode(P3ArtifactFiles.text(finalBytes));require(finalModel.sha256().equals(hashBytes(finalBytes))&&finalModel.sha256().equals(string(train.complete,"finalModelSha256")),"Only the frozen final training model");
        verifyFinalState(P3ArtifactFiles.object(training.resolve("final-state.json"),128*1024),prior,finalModel);
        Path trainingAudit=path(flags,"--training-replay");byte[] audit=approved(trainingAudit,required(flags,"--training-replay-sha256"),256*1024);
        checkPhaseAudit(object(P3ArtifactJson.parse(P3ArtifactFiles.text(audit))),TRAIN_AUDIT,Phase.TRAIN,train);
        copies.put("training-replay.json",audit);copies.put("final-model.txt",finalBytes);
        binding.put("trainingDirectory",relative(training));binding.put("trainingFiles",train.files);binding.put("trainingReplaySha256",hashBytes(audit));binding.put("finalModelSha256",finalModel.sha256());
        if(phase==Phase.TEST){
            Path validation=path(flags,"--validation-dir");var val=completedPhase(validation,Phase.VALIDATE);
            require(finalModel.sha256().equals(string(val.complete,"finalModelSha256")),"Validation used another candidate");
            requireValidationGate(P3ArtifactFiles.object(validation.resolve("gate.json"),2*1024*1024));
            byte[] validationAudit=approved(path(flags,"--validation-replay"),required(flags,"--validation-replay-sha256"),256*1024);
            checkPhaseAudit(object(P3ArtifactJson.parse(P3ArtifactFiles.text(validationAudit))),EVAL_AUDIT,Phase.VALIDATE,val);
            copies.put("validation-replay.json",validationAudit);binding.put("validationDirectory",relative(validation));binding.put("validationFiles",val.files);binding.put("validationReplaySha256",hashBytes(validationAudit));
        }
        provenance=Map.copyOf(binding);
    }
    record Completed(Map<String,Object> complete,Map<String,String> files){}
    private Completed completedPhase(Path directory,Phase phase) throws IOException {
        require(!Files.exists(directory.resolve("failure.json")),"Failed phase remains failed");var completion=P3ArtifactFiles.object(directory.resolve("completion.json"),128*1024);
        require("genesis-p3-phase-completion-v2".equals(string(completion,"format"))&&"COMPLETE".equals(string(completion,"status"))&&phase.name().equals(string(completion,"phase"))
                &&ID.equals(string(completion,"protocol"))&&hash(declaration()).equals(string(completion,"protocolSha256"))&&integer(completion,"episodes")==phase.episodes,
                "Complete fixed phase required");
        require(sourceHash.equals(string(completion,"sourceSetSha256"))&&commonHash.equals(string(completion,"commonPrerequisitesSha256")),"Source or prerequisite drift across phases");
        var expected=object(completion.get("filesSha256"));var actual=hashDirectory(directory,phase.outputMiB*1024L*1024);
        var withoutCompletion=new TreeMap<>(actual);withoutCompletion.remove("completion.json");sameHashes(withoutCompletion,expected,"completed phase files");
        return new Completed(completion,actual);
    }
    private void checkPhaseAudit(Map<String,Object> audit,String kind,Phase phase,Completed complete) {
        require(kind.equals(string(audit,"audit"))&&Boolean.TRUE.equals(audit.get("passed"))&&phase.name().equals(string(audit,"phase"))&&integer(audit,"worlds")==phase.episodes,
                "Approved independent phase replay required");
        require(ID.equals(string(audit,"protocol"))&&sourceHash.equals(string(audit,"producerSourceSetSha256"))&&finalModel.sha256().equals(string(audit,"finalModelSha256")),"Replay source/model drift");
        require(integer(audit,"transitions")==integer(complete.complete,"decisions"),"Replay transition count differs");
        if(phase==Phase.TRAIN)require(integer(audit,"updates")==integer(complete.complete,"updates")&&integer(audit,"actorUpdates")==integer(complete.complete,"actorUpdates"),"Exact update replay count differs");
        sameHashes(complete.files,object(audit.get("inputSha256")),"phase replay inputs");
    }
    private Map<String,String> preflightFiles(Path directory) throws IOException {
        var actual=hashDirectory(directory,64L*1024*1024);
        require(actual.keySet().equals(Set.of("protocol.json","prior-model.txt","native-parity-verification.json","native-parity-source.ndjson","provenance.json","transitions.ndjson","metrics.json","completion.json")),"Exact completed preflight files");
        var done=P3ArtifactFiles.object(directory.resolve("completion.json"),128*1024);var metrics=P3ArtifactFiles.object(directory.resolve("metrics.json"),2*1024*1024);
        var priorProvenance=P3ArtifactFiles.object(directory.resolve("provenance.json"),128*1024);
        sameHashes(P3DevelopmentPreflight.bytecodeHashes(),object(priorProvenance.get("bytecodeSha256")),"current frozen preflight dependencies");
        require("COMPLETE".equals(string(done,"status"))&&integer(done,"episodes")==27&&actual.get("transitions.ndjson").equals(string(done,"traceSha256"))&&actual.get("metrics.json").equals(string(done,"metricsSha256")),"Preflight terminal hashes/count differ");
        require(P3DevelopmentPreflight.PROTOCOL.equals(string(metrics,"protocol"))&&Boolean.TRUE.equals(metrics.get("feasibleForLaterTrainingProtocolReview"))
                &&Boolean.TRUE.equals(metrics.get("naturallyPlantedFixedSwitchGreedyContinuationWitnessed")),"Development did not establish unforced post-switch renewal feasibility");
        require(PRIOR_SHA.equals(actual.get("prior-model.txt")),"Preflight prior differs");return actual;
    }
    static void requireValidationGate(Map<String,Object> gate) {
        require(P3QualificationV1.CONTRACT.equals(string(gate,"contract"))&&"VALIDATE".equals(string(gate,"phase"))&&integer(gate,"pairedWorlds")==12,"Exact validation gate required");
        for(String field:List.of("passed","allHorizonAlive","healthNonregression","otherNeedsWithin2","everyMeanHungerRegressionWithin2","foodCare","capability","meanBenefitApplicable","meanBenefitAtLeast5"))
            require(Boolean.TRUE.equals(gate.get(field)),"Validation failed: "+field);
        require(number(gate,"meanHungerBenefit")>=5&&integer(gate,"certifiedUsefulMealWorlds")>=10,"Strict validation aggregate failed");
        Object rotations=gate.get("certifiedWorldsByRotation");require(rotations instanceof List<?> list&&list.size()==3&&list.stream().allMatch(v->v instanceof Long n&&n>=3),"Validation rotation floor failed");
    }
    static void verifyFinalState(Map<String,Object> state,CandidatePolicyV4 prior,CandidatePolicyV4 model) {
        require(ElapsedSuffixLearnerV1.METHOD.equals(string(state,"method"))&&integer(state,"updates")>=0&&integer(state,"updates")<=Phase.TRAIN.decisions
                &&integer(state,"actorUpdates")>=0&&integer(state,"actorUpdates")<=integer(state,"updates"),"Final learner method/count bounds");
        double[] residual=vector(state.get("residual"),320),value=vector(state.get("value"),24),expected=prior.weights(),actual=model.weights();
        verifyPrefix(prior,model,residual);require(ElapsedSuffixLearnerV1.l1(residual)<=2+1e-9&&ElapsedSuffixLearnerV1.l1(value)<=32+1e-9,"Learner norm cap drift");
        for(int i=256;i<320;i++)require(Double.doubleToLongBits(expected[i]+residual[i])==Double.doubleToLongBits(actual[i]),"Final model/state differ");
    }
    static double[] vector(Object raw,int count){require(raw instanceof List<?> values&&values.size()==count,"Bounded vector shape");var values=(List<?>)raw;double[] result=new double[count];
        for(int i=0;i<count;i++){require(values.get(i) instanceof Number n&&Double.isFinite(n.doubleValue()),"Finite vector");result[i]=((Number)values.get(i)).doubleValue();}return result;}
    static Map<String,String> hashDirectory(Path directory,long cap) throws IOException {
        require(Files.isDirectory(directory),"Existing phase directory required");var hashes=new TreeMap<String,String>();long total=0;
        try(var listing=Files.list(directory)){var files=listing.toList();require(files.size()<=48,"Phase artifact count cap");for(Path file:files){require(Files.isRegularFile(file)&&!Files.isSymbolicLink(file)&&file.getFileName().toString().matches("[a-z0-9][a-z0-9.-]*"),"Flat regular phase artifacts required");
            total+=Files.size(file);require(total<=cap,"Phase byte cap");hashes.put(file.getFileName().toString(),P3ArtifactFiles.fileHash(file,cap));}}
        return hashes;
    }
    static void sameHashes(Map<String,String> expected,Map<String,Object> observed,String scope){require(expected.keySet().equals(observed.keySet()),"Exact bound artifact set: "+scope);expected.forEach((name,sha)->require(sha.equals(observed.get(name)),"Artifact differs: "+scope+"/"+name));}
    private byte[] approved(Path path,String expected,int cap) throws IOException {require(expected.matches("[0-9a-f]{64}"),"Root-approved exact SHA required");byte[] bytes=P3ArtifactFiles.read(path,cap);require(hashBytes(bytes).equals(expected),"Approved artifact hash differs");return bytes;}
    private Path path(Map<String,String> flags,String name) throws IOException {return P3ArtifactFiles.local(root,required(flags,name));}
    private String relative(Path path){return root.relativize(path).toString();}
    static String required(Map<String,String> flags,String name){String value=flags.get(name);if(value==null||value.isBlank())throw new IllegalArgumentException("Required "+name);return value;}
}
