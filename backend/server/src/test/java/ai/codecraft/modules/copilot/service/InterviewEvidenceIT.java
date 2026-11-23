package ai.codecraft.modules.copilot.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;

import ai.codecraft.common.exception.BusinessException;
import ai.codecraft.modules.copilot.config.CopilotContextProperties;
import ai.codecraft.modules.copilot.config.CopilotProperties;
import ai.codecraft.modules.identity.service.IdentitySecrets;
import ai.codecraft.modules.modelaccess.config.ModelCallProperties;
import ai.codecraft.modules.modelaccess.gateway.ModelCallDriver;
import ai.codecraft.modules.modelaccess.gateway.ModelSdkClientFactory;
import ai.codecraft.modules.modelaccess.model.ModelProtocol;
import ai.codecraft.modules.modelaccess.model.ModelProviderPreset;
import ai.codecraft.modules.modelaccess.model.ModelThinkingMode;
import ai.codecraft.modules.modelaccess.model.dto.ModelCallResultDTO;
import ai.codecraft.modules.modelaccess.model.dto.ModelConfigurationRequest;
import ai.codecraft.modules.modelaccess.model.dto.ModelConnectionRequest;
import ai.codecraft.modules.modelaccess.model.dto.ModelInvocationDTO;
import ai.codecraft.modules.modelaccess.model.dto.ModelInvocationReferenceDTO;
import ai.codecraft.modules.modelaccess.model.exception.ModelAccessErrorCode;
import ai.codecraft.modules.modelaccess.service.ModelCheckService;
import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

/** Six registered traces. The real PG/Go tool loop sees only an isolated publication. Hidden tests run after model access ends. */
@EnabledIfEnvironmentVariable(named="INTERVIEW_RUN", matches="registered")
class InterviewEvidenceIT extends CopilotWorkspaceIT {
    @MockitoSpyBean CopilotContextPlanner planner;
    @MockitoSpyBean ModelCheckService checkGate;
    @Autowired CopilotRequestFactory requests;
    @Autowired CopilotProperties budget;
    @Autowired CopilotContextProperties context;
    @Autowired ModelSdkClientFactory factory;
    @Autowired ModelCallProperties calls;
    @Autowired java.time.Clock clock;
    private static final Set<String> ALLOWED = Set.of("read", "read_evidence", "edit", "write");
    private static final String SRC="src/main/java/limiter/", FILE=SRC+"SlidingWindow.java";
    private static final Set<String> PUBLIC=Set.of(FILE,SRC+"QuotaKey.java",SRC+"Rule.java",SRC+"AGENTS.md","AGENTS.md","pom.xml");
    private static final Set<String> TERMINAL=Set.of("SUCCEEDED","FAILED","INTERRUPTED","STOPPED","PAUSED");
    private final AtomicInteger unavailable=new AtomicInteger(), dispatched=new AtomicInteger();
    private volatile boolean blocked;
    private volatile long until;
    private volatile int recent=4;
    private volatile String label;
    private final Path out=Path.of(System.getenv("INTERVIEW_OUT"));
    private String key, original, publicGoal;

    @Test void registeredSuite() throws Exception {
        key=System.getenv("DeepSeek"); assertThat(key!=null&&!key.isBlank()).isTrue();
        var pkg=Path.of(System.getenv("INTERVIEW_PUBLIC"));
        original=Files.readString(pkg.resolve("initial").resolve(FILE)); publicGoal=Files.readString(pkg.resolve("README.md"));
        doAnswer(i -> new CopilotContextPlanner(requests, new CopilotContextProperties(context.triggerPercent(),recent,context.rereadBytes(),context.minimumPrefixBytes(),context.summaryBytes(),context.sourceMessages(),context.summaryOutputTokens()),json,budget)
            .plan(i.getArgument(0),i.getArgument(1),i.getArgument(2))).when(planner).plan(any(),any(),nullable(Double.class));
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(30)).until(ai.codecraft.testfixture.RecoveryChildRuntime::hasReadyNode);
        try(var live = new ModelCallDriver(factory,calls,clock); var client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()){
            installLiveGuard(live);
            http=client;
            for(String name:List.of("A1","A2","B1-on","B2-off","B3-off","B4-on")){
                if(blocked)throw new IllegalStateException("Registered provider stop condition");
                sample(name);
            }
            if(blocked)throw new IllegalStateException("Registered provider stop condition");
        }
    }

    private void installLiveGuard(ModelCallDriver live) throws Exception {
        doAnswer(i -> {
            if(blocked||System.nanoTime()>=until||dispatched.get()>=12) throw new BusinessException(ModelAccessErrorCode.MODEL_REQUEST_TIMEOUT);
            ChatRequest req=i.getArgument(1); ModelInvocationDTO target=i.getArgument(0);
            if(!target.model().modelId().equals("deepseek-flash")||!target.connection().baseUrl().equals("https://api.deepseek.com")||target.model().thinkingMode()!=ModelThinkingMode.OFF||ChatMessageSerializer.messagesToJson(req.messages()).contains(key)) throw new IllegalStateException("Unsafe outgoing request");
            var subset=req.toolSpecifications().stream().filter(spec -> ALLOWED.contains(spec.name())).toList();
            assertThat(subset.stream().map(spec -> spec.name()).toList()).containsExactlyInAnyOrderElementsOf(ALLOWED);
            var wire=ChatRequest.builder().messages(req.messages()).toolSpecifications(subset).build();
            int index=dispatched.incrementAndGet(); var event=new LinkedHashMap<String,Object>(); event.put("call",index);
            event.put("plannerTools",req.toolSpecifications().size());event.put("wireTools",subset.stream().map(spec -> spec.name()).toList());
            event.put("localBaselineInput",requests.estimate(wire)); long t=System.nanoTime();
            try {
                ModelCallResultDTO result=live.call(target,wire,i.getArgument(2),i.getArgument(3),i.getArgument(4),i.getArgument(5),i.getArgument(6),i.getArgument(7)); unavailable.set(0);
                var usage=result.response().tokenUsage(); if(usage!=null){event.put("input",usage.inputTokenCount());event.put("output",usage.outputTokenCount());event.put("total",usage.totalTokenCount());}
                // Reject before the runner admits a tool (especially bash, test logs, web or delegation). No provider output is executed on the host.
                for(var tool:result.response().aiMessage().toolExecutionRequests()){
                    JsonNode a=json.readTree(tool.arguments()); String path=a.path("path").asText();
                    boolean ok=switch(tool.name()){
                        case "read" -> PUBLIC.contains(path);
                        case "write" -> FILE.equals(path);
                        case "read_evidence" -> a.path("id").asText().matches("[0-9a-f-]{36}");
                        case "edit" -> {var files=a.path("files");boolean valid=files.isArray()&&files.size()==1&&FILE.equals(files.get(0).path("path").asText())&&"EDIT".equals(files.get(0).path("action").asText());yield valid;}
                        default -> false;
                    };
                    if(!ok){
                        event.put("toolRejected",true);event.put("rejectedName",tool.name().matches("[a-z_]{1,32}")?tool.name():"other");
                        event.put("rejectedKind",!ALLOWED.contains(tool.name())?"tool_not_allowed":"read_evidence".equals(tool.name())?"invalid_evidence_id":"path_not_allowed");throw new BusinessException(ModelAccessErrorCode.MODEL_INVALID_RESPONSE);}
                }
                return result;
            } catch(BusinessException e){
                String reason=e.code();event.put("reason",reason);
                if(reason.equals("MODEL_AUTHENTICATION_FAILED"))blocked=true;
                if(Set.of("MODEL_NETWORK_UNAVAILABLE","MODEL_PROVIDER_UNAVAILABLE","MODEL_REQUEST_TIMEOUT").contains(reason)){if(unavailable.incrementAndGet()>=2)blocked=true;}else unavailable.set(0);
                throw e;
            } finally {event.put("elapsedMs",(System.nanoTime()-t)/1_000_000);Files.writeString(out.resolve(label+".jsonl"),json.writeValueAsString(event)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);}
        }).when(driver).call(any(),any(),any(),anyInt(),any(),any(),any(),any());
    }

    private void sample(String name) throws Exception {
        boolean a=name.startsWith("A"); label=name; recent=a?4:name.endsWith("-on")?1:20; dispatched.set(0);
        // Never silently replace a paid or partly executed sample.
        if(Files.exists(out.resolve(name+".jsonl"))||Files.exists(out.resolve(name+".json")))throw new IllegalStateException("Sample already exists");
        token=secrets.token();csrf=secrets.token();String owner=UUID.randomUUID().toString(), session=IdentitySecrets.digest(token);
        jdbc.update("INSERT INTO identity_user(id,username,password_hash,role,password_change_required) VALUES (?::uuid,?,'fixture','USER',false)",owner,"eval_"+owner.substring(0,8));
        jdbc.update("INSERT INTO identity_session(token_hash,user_id,auth_version,csrf_token,issued_at,last_activity) VALUES (?,?::uuid,1,?,now(),now())",session,owner,csrf);
        var conn=connections.create(session,"conn",new ModelConnectionRequest("Live fixture","https://api.deepseek.com",ModelProtocol.OPENAI_CHAT,ModelProviderPreset.DEEPSEEK,key,null));
        try {
            var model=models.create(session,conn.id(),"model",new ModelConfigurationRequest("Live fixture","deepseek-flash",100000,4096,ModelThinkingMode.OFF,null,null,null,null));
            var ref=new ModelInvocationReferenceDTO(conn.id(),model.id(),1,1);
            // The provider connectivity smoke gate is not the experiment. Avoid three extra paid checks per owner.
            doNothing().when(checkGate).requireValid(eq(session),eq(ref));
            var problems=request("GET","/api/problems",null,null,null,200);assertThat(problems).hasSize(1);
            String exercise=request("POST","/api/exercises",Map.of("problemVersionId",problems.get(0).path("problemVersionId").asText()),"exercise",null,202).path("exerciseId").asText();
            String base="/api/exercises/"+exercise;await(base,v->v.path("state").asText().equals("READY"));
            String cred=request("POST",base+"/control/acquire",Map.of(),"ctrl",null,200).path("credential").asText();selection.select(session,exercise,cred,"select",ref);
            request("POST",base+"/start",Map.of(),"begin",cred,200);
            request("POST",base+"/copilot/approval-mode",Map.of("mode","AUTO","expectedVersion","0"),"auto",cred,200);
            assertThat(request("GET",base+"/files?path="+FILE,null,null,null,200).path("content").asText()).isEqualTo(original);
            String instruction=a?publicGoal+"\nImplement the public base task in SlidingWindow.java, reading the three public Java files in src/main/java/limiter first. Submit the change, then finish. The evaluator runs tests separately.":
                "Perform a precise comment-only edit. First read src/main/java/limiter/SlidingWindow.java in full. In two subsequent separate model rounds read src/main/java/limiter/Rule.java then src/main/java/limiter/QuotaKey.java. Do not quote the first file in the intermediate calls. Finally append to SlidingWindow.java a new last line containing exactly its existing acquire return statement's trailing // comment, starting at // with no indentation. Keep all original lines and exactly one final LF. If the original is folded, use read_evidence on its retained sourceMessageId (do not reread that file). Submit using edit or write, then finish.";
            instruction+="\nOnly use read, read_evidence, edit or write. Only modify src/main/java/limiter/SlidingWindow.java. No bash, tests, web, delegation or other tools.";
            long started=System.nanoTime(); until=started+TimeUnit.MINUTES.toNanos(5);
            var task=request("POST",base+"/copilot/tasks",Map.of("feeAcknowledged",true,"text",instruction),"task",cred,202).path("id").asText();
            var report=new LinkedHashMap<String,Object>(); report.put("sample",name);report.put("recentUnits",recent);report.put("task",task);report.put("exercise",exercise);
            String path="/api/copilot-tasks/"+task;
            try {
                JsonNode state; do {state=request("GET",path,null,null,null,200); if(TERMINAL.contains(state.path("state").asText()))break;Thread.sleep(300);}while(System.nanoTime()<until);
                if(!TERMINAL.contains(state.path("state").asText())) {request("POST",path+"/stop",Map.of(),"halt",null,200);report.put("deadline",true);}
                report.put("agentState",state.path("state").asText());report.put("agentReason",state.path("reason").asText());
                if(!blocked && System.nanoTime()<until)judge(a,base,cred,report);
            } finally {
                report.put("elapsedMs",(System.nanoTime()-started)/1_000_000);report.put("driverDispatches",dispatched.get());
                report.put("family",jdbc.queryForMap("SELECT max_model_calls,max_tool_steps,settled_model_calls,unknown_model_calls,used_tool_steps FROM copilot_family_budget WHERE root_task_id=?::uuid",task));
                report.put("turns",jdbc.queryForList("SELECT ordinal,state,error_code,input_tokens,output_tokens,total_tokens,usage_incomplete,estimated_input_tokens,micro_saved_bytes FROM copilot_turn WHERE task_id IN (SELECT id FROM copilot_task WHERE root_task_id=?::uuid) ORDER BY created_at",task));
                report.put("tools",jdbc.queryForList("SELECT name,state,outcome_code,read_window_width FROM copilot_tool WHERE task_id IN (SELECT id FROM copilot_task WHERE root_task_id=?::uuid) ORDER BY created_at,call_id",task));
                String safe=json.writerWithDefaultPrettyPrinter().writeValueAsString(report);if(safe.contains(key))throw new IllegalStateException("Credential in report");Files.writeString(out.resolve(name+".json"),safe,StandardOpenOption.CREATE_NEW);
            }
        } finally {connections.delete(session,conn.id(),"cleanup",conn.version());}
    }
    private void judge(boolean a,String base,String cred,Map<String,Object> report)throws Exception{
        var current=request("GET",base+"/files?path="+FILE,null,null,null,200);report.put("revision",current.path("revision").asText());
        if(!a){
            String wanted=original.lines().filter(s->s.contains("return true; //")).findFirst().orElseThrow();wanted=original.stripTrailing()+"\n"+wanted.substring(wanted.indexOf("//"))+"\n";
            String hash=HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(wanted.getBytes(StandardCharsets.UTF_8)));
            var pb=new ProcessBuilder("docker","run","--rm","--pull=never","-i","--network=none","--read-only","--cap-drop=ALL","--security-opt=no-new-privileges","--user=10001:10001","alpine:3.21","sha256sum");
            report.put("expectedSha256",hash);
            pb.environment().keySet().removeIf(k->k.equalsIgnoreCase("DeepSeek"));var p=pb.start();try(var in=p.getOutputStream()){in.write(current.path("content").asText().getBytes(StandardCharsets.UTF_8));}if(!p.waitFor(15,TimeUnit.SECONDS)){p.destroyForcibly();throw new IllegalStateException("Content judge timeout");}report.put("judgeExit",p.exitValue());
            String sum=new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8).trim().split("\\s+")[0];
            if(p.exitValue()==0&&sum.matches("[0-9a-f]{64}")){report.put("observedSha256",sum);report.put("passed",sum.equals(hash)?1:0);report.put("total",1);}else report.put("judgeError",true);
            return;
        }
        String id=request("POST",base+"/tests",Map.of("expectedRevision",current.path("revision").asText(),"target","base"),"judge",cred,202).path("taskId").asText();
        JsonNode result;do{result=request("GET",base+"/tasks/"+id,null,null,null,200);if(result.path("quiescent").asBoolean()&&result.path("copyCleanup").asText().equals("SUCCEEDED"))break;Thread.sleep(250);}while(System.nanoTime()<until);
        report.put("judgeState",result.path("state").asText());report.put("judgeEvidence",result.path("evidence").path("kind").asText());report.put("judgeQuiescent",result.path("quiescent").asBoolean());
        if("PASSED".equals(result.path("state").asText())&&"SUREFIRE_XML".equals(result.path("evidence").path("kind").asText())){report.put("passed",9);report.put("total",9);}
        else {StringBuilder logs=new StringBuilder();for(var entry:result.path("logs"))logs.append(entry.path("text").asText());var m=Pattern.compile("Tests run: 9, Failures: (\\d+), Errors: (\\d+), Skipped: (\\d+)").matcher(logs);if(m.find()){report.put("passed",9-Integer.parseInt(m.group(1))-Integer.parseInt(m.group(2))-Integer.parseInt(m.group(3)));report.put("total",9);}}
    }
}
