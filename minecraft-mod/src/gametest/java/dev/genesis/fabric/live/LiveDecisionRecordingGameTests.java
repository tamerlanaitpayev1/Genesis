package dev.genesis.fabric.live;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.AgentExperience;
import dev.genesis.core.agent.AgentPolicy;
import dev.genesis.core.agent.CandidatePolicyV2;
import dev.genesis.core.agent.PersonalLearning;
import dev.genesis.core.agent.PersonalPolicyAdapter;
import dev.genesis.core.agent.WorldAgentProtocol;
import net.fabricmc.fabric.api.gametest.v1.FabricGameTest;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.test.GameTest;
import net.minecraft.test.TestContext;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Real default-runtime provenance with explicitly handcrafted fixtures, not trained-policy quality evidence. */
public final class LiveDecisionRecordingGameTests implements FabricGameTest {
    private static final String TEMPLATE="genesis-gametest:settlement",BATCH="genesis_decision_recording";
    private static final Gson JSON=new GsonBuilder().serializeNulls().disableHtmlEscaping().create();

    @GameTest(templateName=TEMPLATE,batchId=BATCH,tickLimit=280)
    public void defaultRuntimeRecordsOnlyChosenOwnerFullIssuedMemoryAndActualPublication(TestContext context)throws Exception{
        var f=new Fixture(context,"owned-default",2,false,false);int[] phase={0};
        run(context,f,260,()->{
            if(phase[0]==0){if(!f.ready())return false;f.start();phase[0]=1;return false;}
            f.pump();
            if(phase[0]==1){
                if(f.runtime.diagnostics().get("accepted").getAsLong()<20)return false;
                context.assertTrue(f.person(f.other).get("agentSequence").getAsLong()>0,"Unrecorded other owner never ran its ordinary policy");
                f.pause();phase[0]=2;return false;
            }
            if(!f.stopAfterExit())return false;
            var rows=f.rows();f.assertFinalProof(rows);
            context.assertTrue(rows.stream().filter(row->event(row,"DISPATCHED")).allMatch(row->row.get("residentId").getAsString().equals(f.owner)),
                    "Recorder included a different resident's private observation");
            context.assertTrue(rows.stream().filter(row->event(row,"DISPATCHED")).anyMatch(row->row.getAsJsonObject("observation")
                    .getAsJsonObject("memory").getAsJsonArray("episodes").size()==8),"Actual issued eight-episode memory was not retained");
            context.assertTrue(rows.stream().anyMatch(row->event(row,"RESOLVED")&&row.get("resolution").getAsString().equals("ACCEPTED")),
                    "No actual successful world submission was recorded");
            f.assertReplay(rows,false);return true;
        });
    }

    @GameTest(templateName=TEMPLATE,batchId=BATCH,tickLimit=180)
    public void personalSelectAndLearnRecordExactSourceReceiptUpdateAndActualExit(TestContext context)throws Exception{
        var f=new Fixture(context,"personal-default",1,true,false);int[] phase={0};
        run(context,f,160,()->{
            if(phase[0]==0){if(!f.ready())return false;f.start();phase[0]=1;return false;}
            f.pump();
            if(phase[0]==1){if(f.colony.personalLearningState(f.owner).orElseThrow().updates()<1)return false;f.pause();phase[0]=2;return false;}
            if(!f.stopAfterExit())return false;
            var rows=f.rows();f.assertFinalProof(rows);f.assertReplay(rows,true);
            context.assertTrue(rows.stream().anyMatch(row->event(row,"ACTUAL_EXIT")&&row.get("work").getAsString().equals("LEARN")
                    &&!row.get("proposedUpdate").isJsonNull()&&row.get("proposedUpdateHash").getAsString().matches("[0-9a-f]{64}")),
                    "Actual own learning proposal was not captured after worker exit");
            context.assertTrue(rows.stream().anyMatch(row->event(row,"RESOLVED")&&row.get("work").getAsString().equals("LEARN")
                    &&row.get("resolution").getAsString().equals("APPLIED")&&row.getAsJsonObject("resultingPersonalState").get("updates").getAsInt()>=1),
                    "Recorded learning did not reach actual own-state publication");
            return true;
        });
    }

    @GameTest(templateName=TEMPLATE,batchId=BATCH,tickLimit=180)
    public void changedNativeTargetRecordsRealRejectionWithoutInventingAcceptedWork(TestContext context)throws Exception{
        var f=new Fixture(context,"changed-target",1,false,true);int[] phase={0};BlockPos[] target={null};
        run(context,f,160,()->{
            if(phase[0]==0){
                if(!f.ready())return false;target[0]=f.body().getBlockPos().east();
                context.getWorld().setBlockState(target[0],Blocks.OAK_LOG.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);
                f.start();phase[0]=1;return false;
            }
            f.pump();
            if(phase[0]==1){
                if(f.runtime.diagnostics().get("dispatched").getAsLong()==0)return false;
                // Actual post-observation world intervention, before the server can publish that immutable view.
                context.getWorld().setBlockState(target[0],Blocks.STONE.getDefaultState(),Block.NOTIFY_LISTENERS|Block.FORCE_STATE);
                phase[0]=2;return false;
            }
            if(phase[0]==2){if(f.runtime.diagnostics().get("rejected").getAsLong()==0)return false;f.pause();phase[0]=3;return false;}
            if(!f.stopAfterExit())return false;
            var rows=f.rows();f.assertFinalProof(rows);f.assertReplay(rows,false);
            context.assertTrue(rows.stream().anyMatch(row->event(row,"RESOLVED")&&row.get("resolution").getAsString().equals("REJECTED")
                    &&row.get("reason").getAsString().equals("TARGET_CHANGED")),"Actual native rejection reason was lost or replaced with generic success/discard");
            context.assertTrue(f.person(f.owner).get("agentSequence").getAsLong()==0
                    &&f.colony.snapshot().getAsJsonObject("produced").size()==0
                    &&context.getWorld().getBlockState(target[0]).isOf(Blocks.STONE),"Rejected stale harvest created accepted work or resources");
            return true;
        });
    }

    @GameTest(templateName=TEMPLATE,batchId=BATCH,tickLimit=180)
    public void nativeDeathDiscardsUnpublishedDefaultWorkAndCreatesNoLaterInference(TestContext context)throws Exception{
        var f=new Fixture(context,"death-default",1,false,false);int[] phase={0},afterDeathTicks={0};long[] dispatchedAtDeath={0};
        run(context,f,160,()->{
            if(phase[0]==0){if(!f.ready())return false;f.start();phase[0]=1;return false;}
            f.pump();
            if(phase[0]==1){
                if(f.runtime.diagnostics().get("dispatched").getAsLong()==0)return false;
                dispatchedAtDeath[0]=f.runtime.diagnostics().get("dispatched").getAsLong();
                context.assertTrue(f.runtime.diagnostics().get("accepted").getAsLong()==0,"Fixture missed its pre-publication death boundary");
                context.assertTrue(f.body().damage(context.getWorld().getDamageSources().generic(),1000),"Native lethal damage was rejected");
                phase[0]=2;return false;
            }
            if(phase[0]==2){
                context.assertTrue(f.runtime.diagnostics().get("dispatched").getAsLong()==dispatchedAtDeath[0]
                        &&f.runtime.diagnostics().get("accepted").getAsLong()==0,"Dead owner dispatched or published another decision");
                if(++afterDeathTicks[0]<20||!f.runtime.computationExited())return false;
                f.pause();phase[0]=3;return false;
            }
            if(!f.stopAfterExit())return false;
            var rows=f.rows();f.assertFinalProof(rows);
            context.assertTrue(f.person(f.owner).get("health").getAsDouble()==0&&f.person(f.owner).get("agentSequence").getAsLong()==0,
                    "Native death revived its owner or accepted the unpublished action");
            context.assertTrue(rows.stream().anyMatch(row->event(row,"ACTUAL_EXIT")&&row.get("cancelled").getAsBoolean())
                    &&rows.stream().anyMatch(row->event(row,"RESOLVED")&&row.get("resolution").getAsString().equals("CANCELLED")),
                    "Death was not recorded separately from actual exit and revoked publication");
            return true;
        });
    }

    @GameTest(templateName=TEMPLATE,batchId=BATCH,tickLimit=100)
    public void recordingRequiresPausedLivingOwnerAndConcreteDefaultInference(TestContext context)throws Exception{
        var f=new Fixture(context,"explicit-guards",1,false,false);
        run(context,f,80,()->{
            if(!f.ready())return false;
            f.colony.setPaused(false);
            expect(context,IllegalStateException.class,()->f.runtime.startDecisionRecording(f.directory,"unpaused",f.owner));
            context.assertTrue(!Files.exists(f.directory.resolve("unpaused")),"Rejected unpaused start created a recording");
            f.colony.setPaused(true);
            expect(context,IllegalArgumentException.class,()->f.runtime.startDecisionRecording(f.directory,"foreign","missing-resident"));
            try(var injected=new LiveLocalAgentRuntime(f.colony,(AgentPolicy)f.model,view->f.model.decide(view),System::nanoTime)){
                expect(context,IllegalStateException.class,()->injected.startDecisionRecording(f.directory,"injected",f.owner));
            }
            context.assertTrue(!Files.exists(f.directory.resolve("injected")),"Injected inference acquired a misleading concrete-model record");
            f.runtime.startDecisionRecording(f.directory,"decisions",f.owner);
            expect(context,IllegalStateException.class,()->f.runtime.startDecisionRecording(f.directory,"duplicate",f.owner));
            f.colony.setPaused(false);expect(context,IllegalStateException.class,f.runtime::stopDecisionRecording);
            context.assertTrue(f.runtime.decisionRecordingStatus().get("active").getAsBoolean(),"Rejected stop silently finalized the active recording");
            f.colony.setPaused(true);f.runtime.stopDecisionRecording();
            context.assertTrue(!read(f.recording().resolve("summary.json")).get("coverageCompleteForRecordedJobs").getAsBoolean(),
                    "Empty guarded recording was declared complete behavioural evidence");
            return true;
        });
    }

    private static boolean event(JsonObject row,String value){return row.get("event").getAsString().equals(value);}
    private static JsonObject read(Path path)throws IOException{return JsonParser.parseString(Files.readString(path)).getAsJsonObject();}
    @FunctionalInterface private interface Action {void run()throws Exception;}
    @FunctionalInterface private interface Step {boolean tick()throws Exception;}
    private static void expect(TestContext context,Class<? extends Exception> type,Action action)throws Exception{
        boolean rejected=false;try{action.run();}catch(Exception e){if(!type.isInstance(e))throw e;rejected=true;}
        context.assertTrue(rejected,"Expected explicit recording guard did not reject the operation");
    }
    private static void run(TestContext context,Fixture f,int timeout,Step action){
        boolean[] done={false};
        context.runAtEveryTick(()->{
            if(done[0])return;
            try{if(action.tick()){f.close();done[0]=true;context.complete();}}
            catch(Exception|Error failure){done[0]=true;f.failed(failure);throw new RuntimeException(failure);}
        });
        context.runAtTick(timeout,()->{
            if(done[0])return;done[0]=true;var failure=new IllegalStateException("Native decision provenance fixture reached its bounded deadline");
            f.failed(failure);throw failure;
        });
    }

    private static final class Fixture implements AutoCloseable{
        final TestContext context;final Path directory;final CandidatePolicyV2 model;final LiveSettlement colony;final LiveLocalAgentRuntime runtime;
        final String owner,other;final int population;final Set<String> actualIssuedTokens=new HashSet<>();
        boolean positioned,closed;
        Fixture(TestContext context,String name,int population,boolean personal,boolean preferHarvest)throws Exception{
            this.context=context;this.population=population;
            for(int x=0;x<48;x++)for(int z=0;z<48;z++)context.setBlockState(new BlockPos(x,0,z),Blocks.DIRT);
            BlockPos barrel=context.getAbsolutePos(new BlockPos(24,1,24));context.getWorld().setBlockState(barrel,Blocks.BARREL.getDefaultState());
            directory=context.getWorld().getServer().getSavePath(WorldSavePath.ROOT).resolve("genesis-gametest").resolve("decision-"+name+"-"+UUID.randomUUID());
            Files.createDirectories(directory);
            double[] weights=new double[CandidatePolicyV2.FEATURES.size()];weights[CandidatePolicyV2.FEATURES.indexOf(preferHarvest?"harvest.bias":"wait.bias")]=1000;
            model=CandidatePolicyV2.fromWeights(weights);colony=LiveSettlement.create(context.getWorld(),barrel,population,directory.resolve("colony.json"));
            colony.setPaused(true);colony.configureController("AGENT",LiveLocalAgentRuntime.identity(model));
            owner=colony.agentResidentIds().getFirst();other=population>1?colony.agentResidentIds().get(1):"";
            runtime=new LiveLocalAgentRuntime(colony,(AgentPolicy)model);
            if(personal)runtime.configurePersonalLearning(true);
            var declaration=new JsonObject();declaration.addProperty("policyOrigin","Handcrafted canonical V2 fixture weights; no claim of trained behaviour or policy improvement");
            declaration.addProperty("preference",preferHarvest?"HARVEST":"WAIT");declaration.addProperty("population",population);declaration.addProperty("personal",personal);
            Files.writeString(directory.resolve("fixture.json"),declaration.toString(),StandardOpenOption.CREATE_NEW);
        }
        boolean ready()throws IOException{
            colony.tick();if(positioned)return true;if(colony.residents().size()!=population)return false;
            var barrel=colony.stockpile();int offset=0;
            for(var body:colony.residents()) {var position=barrel.south(3+offset++*3);body.refreshPositionAndAngles(position.getX()+.5,position.getY(),position.getZ()+.5,0,0);}
            positioned=true;return true;
        }
        void start()throws IOException{runtime.startDecisionRecording(directory,"decisions",owner);colony.setPaused(false);}
        void pump()throws Exception{colony.tick();runtime.tick();captureActualIssuedToken();}
        void pause()throws IOException{colony.setPaused(true);runtime.suspend();}
        boolean stopAfterExit(){if(!runtime.computationExited())return false;runtime.stopDecisionRecording();return true;}
        LiveResident body(){return colony.residents().stream().filter(body->body.residentId().equals(owner)).findFirst().orElseThrow();}
        JsonObject person(String id){return colony.snapshot().getAsJsonArray("residents").asList().stream().map(value->value.getAsJsonObject()).filter(value->value.get("id").getAsString().equals(id)).findFirst().orElseThrow();}
        Path recording(){return directory.resolve("decisions");}
        List<JsonObject> rows()throws IOException{return Files.readAllLines(recording().resolve("events.ndjson")).stream().map(value->JsonParser.parseString(value).getAsJsonObject()).toList();}
        void captureActualIssuedToken()throws Exception{
            // Read-only fixture inspection. The real lease is kept only in this test's memory, never in artifacts or messages.
            Field field=LiveLocalAgentRuntime.class.getDeclaredField("inFlight");field.setAccessible(true);Object job=field.get(runtime);
            if(job==null)return;Field observation=job.getClass().getDeclaredField("observation");observation.setAccessible(true);
            var view=(WorldAgentProtocol.Observation)observation.get(job);if(view.residentId().equals(owner))actualIssuedTokens.add(view.token());
        }
        void assertFinalProof(List<JsonObject> rows)throws Exception{
            var summary=read(recording().resolve("summary.json"));
            context.assertTrue(summary.get("coverageCompleteForRecordedJobs").getAsBoolean()&&summary.getAsJsonArray("unresolvedJobIds").size()==0,
                    "Stopped native record did not account for every recorded async job");
            String sha=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(recording().resolve("events.ndjson"))));
            context.assertTrue(sha.equals(summary.get("traceSha256").getAsString())&&summary.get("events").getAsInt()==rows.size(),"Final trace hash/count proof differs from actual files");
            Map<Long,Integer> phase=new HashMap<>();
            for(var row:rows){
                long job=row.get("jobId").getAsLong();String event=row.get("event").getAsString();
                if(event.equals("DISPATCHED")){context.assertTrue(!phase.containsKey(job),"Duplicate diagnostic job ID");phase.put(job,1);}
                else if(event.equals("ACTUAL_EXIT")){context.assertTrue(phase.getOrDefault(job,0)==1,"Actual exit without preceding dispatch");phase.put(job,2);}
                else if(event.equals("RESOLVED")){context.assertTrue(phase.getOrDefault(job,0)==2,"Publication/discard claimed before actual exit");phase.put(job,3);}
            }
            context.assertTrue(!phase.isEmpty()&&phase.values().stream().allMatch(value->value==3),"A recorded native job was left pending");
            try(var files=Files.list(recording())){for(var file:files.toList()){String text=Files.readString(file);for(String token:actualIssuedTokens)context.assertTrue(!text.contains(token),"Native authority lease leaked to diagnostic artifact");}}
        }
        void assertReplay(List<JsonObject> rows,boolean personal)throws Exception{
            var replayModel=CandidatePolicyV2.decode(Files.readString(recording().resolve("model.txt")));Map<Long,JsonObject> dispatched=new HashMap<>();int replayed=0;
            for(var row:rows){
                long id=row.get("jobId").getAsLong();if(event(row,"DISPATCHED")){dispatched.put(id,row);continue;}
                if(!event(row,"ACTUAL_EXIT")||row.get("selection").isJsonNull())continue;
                var selection=row.getAsJsonObject("selection");if(!selection.get("complete").getAsBoolean())continue;
                var dispatch=dispatched.get(id);var observed=dispatch.getAsJsonObject("observation").deepCopy();
                context.assertTrue(!observed.has("token"),"Issued observation retained its authority token");observed.addProperty("token","offline-replay-only-non-authoritative");
                var view=JSON.fromJson(observed,WorldAgentProtocol.Observation.class);
                PersonalLearning.State own=dispatch.get("sourcePersonalState").isJsonNull()?null:LivePersonalLearningJson.read(dispatch.get("sourcePersonalState"));
                var candidates=CandidatePolicyV2.candidates(view);var scores=selection.getAsJsonArray("candidates");context.assertTrue(candidates.size()==scores.size(),"Saved full view does not reproduce actual candidate count");
                for(int i=0;i<candidates.size();i++){
                    var candidate=candidates.get(i);var raw=CandidatePolicyV2.features(view,candidate);var score=scores.get(i).getAsJsonObject();double base=replayModel.score(raw),adjustment=own==null?0:PersonalLearning.adjustment(own,raw);
                    var action=new AgentExperience.Action(candidate.kind(),candidate.target(),candidate.resourceId(),candidate.count());
                    context.assertTrue(score.get("index").getAsInt()==i&&score.get("action").equals(JSON.toJsonTree(action))
                            &&Double.compare(base,score.get("baseScore").getAsDouble())==0&&Double.compare(adjustment,score.get("personalAdjustment").getAsDouble())==0
                            &&Double.compare(base+adjustment,score.get("totalScore").getAsDouble())==0,"Actual ordered candidate identity or arithmetic cannot be reproduced");
                }
                var chosen=selection.getAsJsonObject("selected");
                if(own!=null){var replay=new PersonalPolicyAdapter(replayModel).select(view,own);context.assertTrue(personal&&own.sha256().equals(dispatch.get("sourceStateHash").getAsString())
                        &&replay.receipt().sha256().equals(row.get("selectedReceiptHash").getAsString()),"Private source state/selected receipt provenance changed during replay");}
                var decision=own==null?replayModel.decide(view):new PersonalPolicyAdapter(replayModel).select(view,own).decision();
                context.assertTrue(chosen.get("action").equals(JSON.toJsonTree(new AgentExperience.Action(decision.intent().kind(),decision.intent().target(),decision.intent().resourceId(),decision.intent().count())))
                        &&Double.compare(chosen.get("score").getAsDouble(),decision.score())==0,"Actual selected candidate cannot be reproduced");replayed++;
            }
            context.assertTrue(replayed>0,"No completed concrete selection was available for replay");
        }
        void failed(Throwable failure){try{Files.writeString(directory.resolve("failure.json"),"{\"failureClass\":\""+failure.getClass().getName()+"\"}",StandardOpenOption.CREATE_NEW);}catch(Exception writing){failure.addSuppressed(writing);}try{close();}catch(Exception cleanup){failure.addSuppressed(cleanup);}}
        @Override public void close()throws IOException{if(closed)return;closed=true;runtime.close();colony.close();}
    }
}
