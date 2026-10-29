package dev.genesis.fabric.live;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.genesis.core.agent.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import static dev.genesis.core.agent.WorldAgentProtocol.*;
import static org.junit.jupiter.api.Assertions.*;

class LiveAgentDecisionRecorderTest {
    @TempDir Path root;
    private static final String OWNER="resident-1",TOKEN="secret-authority-lease-not-for-recording";
    private static CandidatePolicyV2 model(){return CandidatePolicyV2.fromWeights(new double[CandidatePolicyV2.FEATURES.size()]);}
    private static Observation view(String owner,AgentExperience.State memory,long sequence,long tick,List<SeenBlock> blocks) {
        return new Observation(TOKEN,owner,tick,sequence,new Position(0,64,0),new Needs(10,20,30,100),Map.of(),blocks,"IDLE",
                new Feedback("AGENT",sequence-1,sequence==1?"NONE":"COMPLETED",""),memory,AgentEquipment.observed(Map.of()));
    }
    private static Observation fullView(){
        var memory=AgentExperience.empty(OWNER);
        for(int i=1;i<=8;i++) {
            var view=view(OWNER,memory,i,i*2,List.of());
            var action=new Intent(TOKEN,i,Kind.WAIT,null);
            var body=new AgentExperience.Body(i*2,view.position(),view.needs(),view.cargo(),view.equipment());
            memory=AgentExperience.begin(memory,view,action,"local-v2:"+model().sha256(),body);
            memory=AgentExperience.finish(memory,i,new AgentExperience.Body(i*2+1,view.position(),view.needs(),view.cargo(),view.equipment()),"COMPLETED");
        }
        var blocks=new ArrayList<SeenBlock>();
        for(int i=0;i<64;i++) blocks.add(new SeenBlock(new Position(i%8,64,i/8),"minecraft:air"));
        return view(OWNER,memory,9,100,blocks);
    }
    private static JsonObject read(Path path)throws Exception{return JsonParser.parseString(Files.readString(path)).getAsJsonObject();}
    private static List<JsonObject> events(LiveAgentDecisionRecorder r)throws Exception{return Files.readAllLines(r.directory().resolve("events.ndjson")).stream().map(x->JsonParser.parseString(x).getAsJsonObject()).toList();}
    private static String hash(Path path)throws Exception{return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));}
    private static void complete(LiveAgentDecisionRecorder r,long id,Observation view)throws Exception{
        var capture=new SelectionDiagnostic.Capture(); model().decide(view,capture);
        r.exited(id,101,false,true,"",capture.snapshot(),null);
        r.resolved(id,102,LiveAgentDecisionRecorder.Resolution.ACCEPTED,true,"ACCEPTED",null);
    }

    @Test void optInRecordsOneOwnersFullIssuedViewAllMemoryScoresAndTerminalHashWithoutAnyLease()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"full",OWNER,model()); var view=fullView();
        assertFalse(r.wants("resident-2"));
        assertFalse(r.dispatch(99,4,LiveAgentDecisionRecorder.Work.SELECT,view("resident-2",AgentExperience.empty("resident-2"),1,1,List.of()),null,true));
        assertTrue(r.dispatch(1,4,LiveAgentDecisionRecorder.Work.SELECT,view,null,true));complete(r,1,view);r.close();
        var lines=events(r);assertEquals(3,lines.size());var observed=lines.getFirst().getAsJsonObject("observation");
        assertEquals(64,observed.getAsJsonArray("blocks").size());assertEquals(8,observed.getAsJsonObject("memory").getAsJsonArray("episodes").size());
        assertFalse(observed.has("token"));assertEquals(view.nextSequence(),observed.get("nextSequence").getAsLong());
        assertEquals(model().decide(view).candidateCount(),lines.get(1).getAsJsonObject("selection").getAsJsonArray("candidates").size());
        var summary=read(r.directory().resolve("summary.json"));assertTrue(summary.get("coverageCompleteForRecordedJobs").getAsBoolean());
        assertEquals(hash(r.directory().resolve("events.ndjson")),summary.get("traceSha256").getAsString());
        assertEquals(model().encode(),Files.readString(r.directory().resolve("model.txt")));
        var replayJson=observed.deepCopy();replayJson.addProperty("token","offline-replay-only-non-authoritative");
        var replay=new com.google.gson.Gson().fromJson(replayJson,Observation.class);
        var replayModel=AgentPolicy.decode(Files.readString(r.directory().resolve("model.txt")));
        var expected=model().decide(view);var actual=replayModel.decide(replay);
        assertEquals(expected.score(),actual.score(),0);assertEquals(expected.candidateCount(),actual.candidateCount());
        assertEquals(expected.intent().kind(),actual.intent().kind());assertEquals(expected.intent().target(),actual.intent().target());
        try(var files=Files.list(r.directory())){for(var file:files.toList())assertFalse(Files.readString(file).contains(TOKEN));}
        assertEquals(3,r.status().get("events").getAsInt());
    }

    @Test void pendingStopIsExplicitlyIncompleteAndDoesNotManufactureCancellationOrExit()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"pending",OWNER,model());r.dispatch(1,0,LiveAgentDecisionRecorder.Work.SELECT,fullView(),null,true);
        r.close();var summary=read(r.directory().resolve("summary.json"));assertFalse(summary.get("coverageCompleteForRecordedJobs").getAsBoolean());
        assertEquals(1,summary.getAsJsonArray("unresolvedJobIds").size());assertEquals(1,events(r).size());
    }

    @Test void cappedCaptureDrainsItsRecordedJobBeforeWritingBoundedCompletionSummary()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"cap",OWNER,model(),new LiveAgentDecisionRecorder.Limits(1,LiveAgentDecisionRecorder.MAX_BYTES,LiveAgentDecisionRecorder.MAX_EVENT_BYTES));
        var view=fullView();assertTrue(r.dispatch(1,0,LiveAgentDecisionRecorder.Work.SELECT,view,null,true));assertFalse(r.wants(OWNER));
        assertTrue(r.active());complete(r,1,view);assertFalse(r.active());
        var summary=read(r.directory().resolve("summary.json"));assertEquals("SELECT_LIMIT",summary.get("finishReason").getAsString());
        assertTrue(summary.get("coverageCompleteForRecordedJobs").getAsBoolean());assertTrue(summary.get("physicalOutcomesMayStillBePending").getAsBoolean());
    }

    @Test void byteLimitPreservesPartialEvidenceAndNeverClaimsComplete()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"small",OWNER,model(),new LiveAgentDecisionRecorder.Limits(128,64*1024,256));
        assertFalse(r.dispatch(1,0,LiveAgentDecisionRecorder.Work.SELECT,fullView(),null,true));assertFalse(r.active());
        var summary=read(r.directory().resolve("summary.json"));assertEquals("EVENT_SIZE_LIMIT",summary.get("failureCode").getAsString());
        assertFalse(summary.get("coverageCompleteForRecordedJobs").getAsBoolean());
        try(var files=Files.list(r.directory())){assertTrue(files.mapToLong(path->{try{return Files.size(path);}catch(Exception e){throw new RuntimeException(e);}}).sum()<=64*1024);}
    }

    @Test void diskFailureDisablesOnlyRecorderAndRetainsPriorMetadata()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"io",OWNER,model());var field=LiveAgentDecisionRecorder.class.getDeclaredField("events");field.setAccessible(true);((FileChannel)field.get(r)).close();
        assertFalse(r.dispatch(1,0,LiveAgentDecisionRecorder.Work.SELECT,fullView(),null,true));assertFalse(r.active());
        assertTrue(Files.exists(r.directory().resolve("metadata.json")));assertFalse(read(r.directory().resolve("summary.json")).get("coverageCompleteForRecordedJobs").getAsBoolean());
    }

    @Test void totalByteCapCountsMetadataModelAndEventsAndPreservesPartialTrace()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"totalbytes",OWNER,model(),new LiveAgentDecisionRecorder.Limits(128,64*1024,LiveAgentDecisionRecorder.MAX_EVENT_BYTES));
        for(int i=1;i<=128 && r.active();i++) {var view=fullView();if(r.dispatch(i,0,LiveAgentDecisionRecorder.Work.SELECT,view,null,true))complete(r,i,view);}
        assertFalse(r.active());assertEquals("BYTE_OR_EVENT_LIMIT",r.status().get("failureCode").getAsString());
        assertFalse(read(r.directory().resolve("summary.json")).get("coverageCompleteForRecordedJobs").getAsBoolean());
        try(var files=Files.list(r.directory())){assertTrue(files.mapToLong(path->{try{return Files.size(path);}catch(Exception e){throw new RuntimeException(e);}}).sum()<=64*1024);}
    }

    @Test void aLeaseEchoInAnotherActualFieldDisablesRecordingInsteadOfLoggingOrSilentlyRedactingIt()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"leaseecho",OWNER,model());var original=fullView();
        var echoed=new Observation(TOKEN,OWNER,original.tick(),original.nextSequence(),original.position(),original.needs(),original.cargo(),original.blocks(),
                original.activeTask(),new Feedback("AGENT",8,"COMPLETED",TOKEN),original.memory(),original.equipment(),original.localPeople(),original.localEvents());
        assertFalse(r.dispatch(1,0,LiveAgentDecisionRecorder.Work.SELECT,echoed,null,true));
        assertEquals("AUTHORITY_TOKEN_IN_PAYLOAD",r.status().get("failureCode").getAsString());
        try(var files=Files.list(r.directory())){for(var file:files.toList())assertFalse(Files.readString(file).contains(TOKEN));}
    }

    @Test void reusedRunNameNeverOverwritesAndUnknownActualExitCannotCreateSuccessfulProof()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"unique",OWNER,model());
        assertThrows(java.nio.file.FileAlreadyExistsException.class,()->LiveAgentDecisionRecorder.start(root,"unique",OWNER,model()));
        r.resolved(1,1,LiveAgentDecisionRecorder.Resolution.CANCELLED,false,"CANCELLED",null);
        assertFalse(r.active());assertFalse(read(r.directory().resolve("summary.json")).get("coverageCompleteForRecordedJobs").getAsBoolean());
    }

    @Test void cancellationIsDistinctFromActualExitAndMissingNormalCaptureDisablesRecorder()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"cancel",OWNER,model());r.dispatch(1,0,LiveAgentDecisionRecorder.Work.SELECT,fullView(),null,true);
        r.cancelRequested(1,101,false,"PAUSED");assertEquals(1,r.status().get("unresolvedJobs").getAsInt());
        r.exited(1,102,true,false,"",null,null);r.resolved(1,103,LiveAgentDecisionRecorder.Resolution.CANCELLED,false,"CANCELLED",null);r.close();
        assertEquals(4,events(r).size());assertTrue(read(r.directory().resolve("summary.json")).get("coverageCompleteForRecordedJobs").getAsBoolean());
        var missing=LiveAgentDecisionRecorder.start(root,"missing",OWNER,model());missing.dispatch(2,0,LiveAgentDecisionRecorder.Work.SELECT,fullView(),null,true);
        missing.exited(2,101,false,true,"",null,null);assertFalse(missing.active());
        assertEquals("MISSING_OR_MISMATCHED_SELECTION_CAPTURE",missing.status().get("failureCode").getAsString());
    }

    @Test void mistakenWorkerHookPerformsNoIOAndOwnerThenPersistsTheFault()throws Exception{
        var r=LiveAgentDecisionRecorder.start(root,"thread",OWNER,model());long before=Files.size(r.directory().resolve("events.ndjson"));
        Thread worker=new Thread(()->r.dispatch(1,0,LiveAgentDecisionRecorder.Work.SELECT,fullView(),null,true));worker.start();worker.join(1000);
        assertFalse(worker.isAlive());assertEquals(before,Files.size(r.directory().resolve("events.ndjson")));assertFalse(Files.exists(r.directory().resolve("summary.json")));
        assertFalse(r.active());assertEquals("WRONG_THREAD_ATTEMPT",read(r.directory().resolve("summary.json")).get("failureCode").getAsString());
    }
}
