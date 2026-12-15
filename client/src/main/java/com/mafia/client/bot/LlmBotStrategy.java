package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageType;

import java.util.List;
import java.util.Optional;
import java.util.Random;

/**
 * Gemini 무료 API + 마피아 룰 하네스 기반 봇 전략.
 * API 키 미설정, 타임아웃(일반 4초 / 폭풍 2초), HTTP 429·오류, 하네스 검증 실패 시
 * 모델 호출 실패 시 토론은 검증된 초안, 게임 행동은 로컬 추리로 이어간다.
 */
final class LlmBotStrategy {
    static final long NORMAL_TIMEOUT_MS = 4_000L;
    static final long STORM_TIMEOUT_MS = 2_000L;

    private final LlmTextGenerator llm;
    private final RandomBotStrategy fallback;

    LlmBotStrategy(LlmTextGenerator llm, RandomBotStrategy fallback) {
        this.llm = llm;
        this.fallback = fallback;
    }

    static LlmBotStrategy createDefault(Random random) {
        return new LlmBotStrategy(new GeminiClient(), new RandomBotStrategy(random));
    }

    boolean isLlmEnabled() {
        return llm.isConfigured();
    }

    /**
     * 밤 능력 또는 투표 행동을 결정한다.
     * LLM 호출 실패·타임아웃·하네스 검증 실패 시 재시도 없이 즉시 RandomBotStrategy로 폴백한다.
     */
    Optional<Message> randomAction(BotMemory.Snapshot snapshot) {
        return fallback.act(snapshot.name(), snapshot.role(), snapshot.phase(), snapshot.alive());
    }

    Optional<Message> decideAction(BotMemory.Snapshot snapshot) {
        return decideAction(snapshot, snapshot.remainingSeconds() * 1000L);
    }

    Optional<Message> decideAction(BotMemory.Snapshot snapshot, long remainingMs) {
        return decideAction(snapshot, remainingMs,
                BotHarness.validTargets(snapshot.name(), snapshot.role(), snapshot.phase(), snapshot.alive()), "");
    }

    Optional<Message> decideAction(BotMemory.Snapshot snapshot, long remainingMs,
                                   List<String> validTargets, String context) {
        if (remainingMs <= 0 || !snapshot.isAlive()) return Optional.empty();
        if (remainingMs <= 3000) return randomAction(snapshot);
        Optional<MessageType> typeOpt = BotHarness.actionType(snapshot.role(), snapshot.phase());
        if (typeOpt.isEmpty()) return Optional.empty();
        if (validTargets.isEmpty()) return Optional.empty();

        if (!llm.isConfigured()) {
            return fallback.act(snapshot.name(), snapshot.role(), snapshot.phase(), snapshot.alive());
        }

        MessageType type = typeOpt.get();
        long timeout=Math.min(remainingMs-800,snapshot.isStorm()?STORM_TIMEOUT_MS:NORMAL_TIMEOUT_MS);
        var result=query(snapshot,"ACTION",context,validTargets,"",timeout)
                .map(ModelTurn.Decision::action).filter(validTargets::contains)
                .map(target -> Message.of(type,target));
        trace(snapshot,"ACTION",result.isPresent()?"MODEL":"LOCAL_INVALID_OR_EMPTY");
        return result.isEmpty() && context.isBlank() ? randomAction(snapshot) : result;
    }

    private Optional<ModelTurn.Decision> query(BotMemory.Snapshot s,String task,String context,
                                               List<String> options,String report,long budget) {
        if (!isLlmEnabled() || budget<500) return Optional.empty();
        String prompt=ModelTurn.prompt(s,task,context,options,report);
        long start=System.nanoTime();
        var raw=task.equals("ACTION")?llm.generateAction(prompt,budget):llm.generate(prompt,budget);
        var decision=raw.flatMap(v -> ModelTurn.parse(s,v));
        trace(s,task,(raw.isEmpty()?"EMPTY":decision.isEmpty()?"INVALID_JSON":"RESPONSE")
                +" rows="+s.history().size()+" chars="+prompt.length()+" ms="+(System.nanoTime()-start)/1_000_000);
        return decision;
    }

    private void trace(BotMemory.Snapshot s,String task,String outcome) {
        if (isLlmEnabled()) System.out.println("[봇 "+s.name()+"] "+task+" "+outcome);
    }

    Optional<String> defense(BotMemory.Snapshot s,String draft,String context,long budget) {
        var result=query(s,"DEFENSE",context,List.of(),draft,budget).map(ModelTurn.Decision::message)
                .filter(FactGuard::safeAppeal).filter(line -> ClaimTracker.references(line,s.roster()).isEmpty())
                .filter(line -> !draft.contains(line)).map(line -> draft+" "+line)
                .filter(line -> line.length()<=100 && BotHarness.validateChat(line,s).isPresent());
        trace(s,"DEFENSE",result.isPresent()?"MODEL":"LOCAL");
        return result;
    }

    Optional<Boolean> verdict(BotMemory.Snapshot s,String who,String context,boolean local,long budget) {
        var result=query(s,"VERDICT",context+" / 후보 "+who+" / 기존 판단 "+(local?"YES":"NO"),List.of(who),"",budget)
                .map(ModelTurn.Decision::verdict).filter(v -> v.equals("YES") || v.equals("NO")).map("YES"::equals);
        trace(s,"VERDICT",result.isPresent()?"MODEL":"LOCAL");
        return result;
    }

    record Choice(BotDecisionEngine.Plan plan,String vote,String note,String source) {
        static Choice local(BotDecisionEngine.Plan plan,String reason){return new Choice(plan,"","",reason);}
    }

    Choice choose(BotMemory.Snapshot s,BotDecisionEngine.Plan fallback,String report,long budget) {
        if (!isLlmEnabled() || budget<600 || s.phase()!=Phase.DAY_TALK || !s.isAlive())
            return Choice.local(fallback,"LOCAL_OFFLINE_OR_TIME");
        var options=s.alive().stream().filter(n -> !n.equals(s.name())).toList();
        var reply=query(s,"TALK",fallback.context(),options,report,budget);
        if (reply.isEmpty()) return Choice.local(fallback,"LOCAL_NO_RESPONSE");
        var d=reply.get();
        if (!d.speak()) return Choice.local(new BotDecisionEngine.Plan(SpeechIntent.STAY_SILENT,"",0,"",""),"MODEL_SILENT");
        SpeechIntent intent;
        try { intent=SpeechIntent.valueOf(d.intent()); }
        catch (IllegalArgumentException e) { return Choice.local(fallback,"LOCAL_INTENT"); }
        boolean claim=d.message().contains("{REPORT}");
        String body=d.message().replace("{REPORT}","").strip();
        boolean literalHeal=!HealClaims.target(s.name(),body,s.roster()).isEmpty();
        // 보호 결과는 실제 선택 또는 사칭 전략에 고정된 대상으로 한 번만 공개한다.
        if (literalHeal && (!claim || report.isEmpty() || !report.contains("의사")))
            return Choice.local(fallback,"LOCAL_UNVERIFIED_HEAL");
        // 결과 문구가 이미 직업을 밝히므로, 본문이 직업을 다시 말하거나 문장 중간에 결과를 끼우면 결과만 보낸다.
        String message=d.message().strip();
        boolean awkward=claim && (body.replace(" ","").matches(".*(경찰|의사)(이야|야|인데|임|이고|이라|라서).*")
                || !(message.startsWith("{REPORT}") || message.endsWith("{REPORT}")));
        String template=literalHeal || awkward ? "{REPORT}" : d.message();
        String line=template.replace("{REPORT}",report);
        String target=d.target();
        if (claim) intent=s.role().equals("MAFIA")?SpeechIntent.FAKE_CLAIM:SpeechIntent.CLAIM_ROLE;
        var plan=new BotDecisionEngine.Plan(intent,target,fallback.score(),line,fallback.context());
        if (intent==SpeechIntent.STAY_SILENT || (!d.vote().isEmpty() && !options.contains(d.vote()))
                || (!target.isEmpty() && !options.contains(target))
                || (plan.commitsVote() && (target.isEmpty() || !target.equals(d.vote()) || !ClaimTracker.references(line,s.roster()).contains(target)))
                || (plan.claim() && (!claim || report.isEmpty() || d.message().indexOf("{REPORT}")!=d.message().lastIndexOf("{REPORT}")))
                || FactGuard.instruction(d.message()) || !FactGuard.allowed(s,template,fallback.context())
                || line.length()>70 || BotHarness.validateChat(line,s).filter(line::equals).isEmpty()
                || s.recentChats().stream().anyMatch(old -> old.endsWith("]: "+line)))
            return Choice.local(fallback,"LOCAL_VALIDATION");
        String note=d.note().length()<=55 && !FactGuard.instruction(d.note()) ? d.note() : "";
        return new Choice(plan,d.vote(),note,"MODEL");
    }

    String dialogue(BotMemory.Snapshot snapshot,BotDecisionEngine.Plan plan,long budget) {
        return choose(snapshot,plan,plan.claim()?plan.line():"",budget).plan().line();
    }
}
