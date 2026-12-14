package com.mafia.client.bot;

import com.mafia.common.model.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class HealClaimsTest {
    private final List<String> players=List.of("3","55","1-1","1-2","1-3","1-4");
    private final BotMemory memory=new BotMemory("1-1");
    private final BotDecisionEngine brain=new BotDecisionEngine(new Random(1),BotPersonality.ANALYST);

    private BotMemory.Snapshot morning(String role) {
        memory.setRole(role);
        memory.onPhaseChange(Phase.DAY_RESULT,3);
        memory.onGameState(Phase.DAY_TALK,players,90);
        brain.beginDay(memory.snapshot().day());
        return memory.snapshot();
    }

    @Test void subjectAndObjectAreDistinct() {
        for (String line:List.of("어제 1-4 보호했어","1-4를 힐한 거야","자힐했어","나 자신을 지켰어","나는 나를 힐했거든"))
            assertEquals("1-4",HealClaims.target("1-4",line,players),line);
        assertEquals("1-4",HealClaims.target("1-4","첫날 밤에는 나를 지키는 게 안전하다고 판단했어.",players));
        assertEquals("",HealClaims.target("1-4","55가 3을 살렸어",players));
        assertEquals("1-4",HealClaims.target("55","1-4를 힐했어",players));
        assertEquals("1-3",HealClaims.target("55","1-3을살렸어",players));
        for (String line:List.of("1-4가 1-4를 힐하는게 자힐이지;;","1-4가 1-4를 힐했어","1-4가 자힐했어","자힐했어?"))
            assertEquals("",HealClaims.target("55",line,players),line);
    }

    private LlmBotStrategy.Choice challenge(String line) {
        var plan=new BotDecisionEngine.Plan(SpeechIntent.CHALLENGE,"1-4",80,line,"");
        return new LlmBotStrategy.Choice(plan,"","","MODEL");
    }

    @Test void onlyDifferentTargetsForSameNightConflict() {
        var s=morning("CITIZEN");
        brain.hear(s,"1-4","나 의사인데 어제 1-4 보호했어 나 의사인데 어제 1-4 보호했어");
        brain.hear(s,"1-4","첫날이라 위험해서 나 자신을 지켰어");
        brain.hear(s,"55","내가 의사고 내가 3을살렸어");
        brain.hear(s,"55","1-4가 1-4를 힐하는게 자힐이지;;");
        brain.hearDefense(s,"1-4","나 의사야. 어젯밤엔 자힐했어");
        assertEquals("1-4",brain.publicHeals.get(s.day(),"1-4"));
        assertEquals("3",brain.publicHeals.get(s.day(),"55"));
        assertEquals("의사",brain.claims.role("55"));
        assertEquals("",brain.claims.conflict("1-4"));
        var reversal=challenge("1-4는 자힐 발언을 계속 번복하고 있잖아.");
        assertFalse(brain.consistent(s,reversal));
        assertFalse(brain.consistent(s,challenge("1-4 자기 자신을 보호했다는 게 말이 돼?")));
        assertFalse(brain.consistent(s,challenge("첫날 자힐했다면서 왜 이렇게 말을 바꾸지?")));
        brain.hear(s,"1-4","어제 3 보호했어");
        assertTrue(brain.consistent(s,reversal));
        var second=morning("CITIZEN");
        brain.hear(second,"55","왜냐면 나는 나를 힐했거든");
        brain.hear(second,"55","첫날엔 3을 살렸어");
        assertEquals("55",brain.publicHeals.get(second.day(),"55"));
        assertEquals("",brain.claims.conflict("55"));
    }

    /** 낮 시작 규칙에서 첫 밤의 결과는 2일 아침에 나온다. 연속 보호 금지 규칙을 켠 판. */
    private BotDecisionEngine dayFirstBrain() {
        var b=new BotDecisionEngine(new Random(1),BotPersonality.ANALYST);
        b.configure(new MatchRules(true,true,true,false,true,90,30,30,15,10,1));
        return b;
    }

    private BotMemory.Snapshot dayFirstMorning(BotMemory m,BotDecisionEngine b,int day) {
        m.setRole("CITIZEN");
        for (int d=0; d<day; d++) {
            m.onPhaseChange(Phase.DAY_RESULT,3);
            m.onGameState(Phase.DAY_TALK,players,90);
            if (d<day-1) m.onPhaseChange(Phase.NIGHT,30);
        }
        b.beginDay(m.snapshot().day());
        return m.snapshot();
    }

    @Test void firstNightAndYesterdayAreTheSameNightWhenDayComesFirst() {
        var m=new BotMemory("1-1");
        var b=dayFirstBrain();
        var s=dayFirstMorning(m,b,2);
        assertEquals(2,s.day());
        b.hear(s,"1-4","나 의사야. 첫날 밤에는 나를 지켰어");
        b.hear(s,"1-4","어제 자힐했어");
        assertEquals("1-4",b.publicHeals.get(2,"1-4"));
        assertEquals("",b.publicHeals.get(1,"1-4"));
        assertFalse(b.publicHeals.repeated(2,"1-4"));
        assertFalse(b.publicHeals.changed(2,"1-4"));
        assertEquals("",b.claims.conflict("1-4"));
        b.hear(s,"1-4","첫날 밤엔 3 살렸어");
        assertTrue(b.publicHeals.changed(2,"1-4"));
    }

    @Test void consecutiveHealIsCheckedWhicheverNightIsMentionedFirst() {
        var m=new BotMemory("1-1");
        var b=dayFirstBrain();
        var s=dayFirstMorning(m,b,3);
        assertEquals(3,s.day());
        b.hear(s,"1-4","어제 3 보호했어");
        b.hear(s,"1-4","첫날 밤에도 3 지켰어");
        assertEquals("3",b.publicHeals.get(2,"1-4"));
        assertTrue(b.publicHeals.repeated(3,"1-4"));
        assertFalse(b.claims.conflict("1-4").isEmpty());
    }

    @Test void spokenNightsMapToTheMorningTheResultWasRevealed() {
        var night1=new HealClaims.Claim("3",1,0);
        assertEquals(1,HealClaims.revealDay(night1,3,false));
        assertEquals(2,HealClaims.revealDay(night1,3,true));
        assertEquals(0,HealClaims.revealDay(night1,1,true)); // 아직 첫 밤이 오지 않았다.
        var day2=new HealClaims.Claim("3",0,2);
        assertEquals(3,HealClaims.revealDay(day2,3,true));  // 2일차 밤 → 3일 아침
        assertEquals(2,HealClaims.revealDay(day2,2,true));  // 오늘 아침에 공개된 밤
        assertEquals(3,HealClaims.revealDay(new HealClaims.Claim("3",0,0),3,true));
        var claims=HealClaims.claims("1-4","첫날엔 나를 지켰고 어제는 3 살렸어",players);
        assertEquals(List.of(new HealClaims.Claim("1-4",1,0),new HealClaims.Claim("3",0,0)),claims);
        assertEquals(List.of(new HealClaims.Claim("3",2,0)),HealClaims.claims("1-4","2번째 밤에 3 보호했어",players));
    }

    @Test void thanksGuessesAndRegretsAreNotHealClaims() {
        for (String[] c:new String[][]{
                {"1-1","의사가 나 살렸네 고마워"},
                {"1-1","의사가 자기 자신을 지켰을 수도 있지"},
                {"1-4","3을 지켰어야 했는데"},
                {"1-2","1-4 보호했어 말로"},
                {"1-2","누군가 나를 지켰나 봐"},
                {"1-3","의사 덕분에 살았어. 의사가 나 구했어"}})
            assertEquals("",HealClaims.target(c[0],c[1],players),c[1]);
        assertEquals("1-4",HealClaims.target("1-4","의사가 나야. 어제 자힐했어",players));
    }

    @Test void healClaimSurvivesRebuttalOrQuestionInAnotherSentence() {
        assertEquals("3",HealClaims.target("1-4","어제 3 보호했어. 55는 거짓말이야",players));
        assertEquals("1-3",HealClaims.target("1-4","나 의사고 1-3 살렸어. 55가 가짜야",players));
        assertEquals("1-4",HealClaims.target("1-4","자힐했어. 너는?",players));
        assertEquals("1-4",HealClaims.target("1-4","55가 3을 살렸다는데 나는 나를 지켰어",players));
        assertEquals("",HealClaims.target("55","1-4 너 어제 3 살렸고 오늘은 뭐 했어?",players));
    }

    @Test void reversalFromAnEarlierNightCanStillBeRaised() {
        var m=new BotMemory("1-1");
        var b=dayFirstBrain();
        var s=dayFirstMorning(m,b,3);
        b.hear(s,"1-4","첫날 밤엔 3 지켰어");
        b.hear(s,"1-4","첫날 밤엔 나를 지켰어");
        assertTrue(b.publicHeals.changed(2,"1-4"));
        assertFalse(b.publicHeals.changed(3,"1-4"));
        assertFalse(b.claims.conflict("1-4").isEmpty());
        assertTrue(b.consistent(s,challenge("1-4는 첫날 보호 대상을 번복했잖아")));
    }

    private LlmBotStrategy answering(String json) {
        return new LlmBotStrategy(new LlmTextGenerator(){
            public boolean isConfigured(){return true;}
            public Optional<String> generate(String p,long t){return Optional.of(json);}
        },new RandomBotStrategy(new Random(1)));
    }

    @Test void policeReportIsNotRestatedOrRepeated() {
        var s=morning("POLICE");
        brain.investigate(s.day(),"3",false);
        String report=brain.modelReport(s);
        assertTrue(report.startsWith("나 경찰인데"),report);
        var draft=new BotDecisionEngine.Plan(SpeechIntent.ANSWER,"55",80,"왜?","");
        var restated=answering("""
            {"speak":true,"intent":"CLAIM_ROLE","message":"내가 경찰이야 {REPORT}"}
            """).choose(s,draft,report,2000);
        assertEquals(report,restated.plan().line());
        var embedded=answering("""
            {"speak":true,"intent":"CLAIM_ROLE","message":"이미 {REPORT}에서 밝혔잖아"}
            """).choose(s,draft,report,2000);
        assertEquals(report,embedded.plan().line());
        brain.delivered(s,restated.plan(),restated.plan().line());
        assertEquals("",brain.modelReport(s));
    }

    @Test void localAnswerDoesNotRepeatTodaysReport() {
        var s=morning("POLICE");
        brain.investigate(s.day(),"3",false);
        String report=brain.modelReport(s);
        brain.delivered(s,new BotDecisionEngine.Plan(SpeechIntent.CLAIM_ROLE,"",80,report,""),report);
        memory.onChat("1-3","1-1야, 경찰 결과 나왔는데 왜 마피아를 못 잡았어?");
        brain.hear(memory.snapshot(),"1-3","1-1야, 경찰 결과 나왔는데 왜 마피아를 못 잡았어?");
        String line=brain.plan(memory.snapshot(),"HUMAN").line();
        assertFalse(line.contains("조사했는데"),line);
        memory.onChat("1-3","1-1 누구 조사했다고?");
        brain.hear(memory.snapshot(),"1-3","1-1 누구 조사했다고?");
        assertTrue(brain.plan(memory.snapshot(),"HUMAN").line().contains("3 조사했는데"));
    }

    @Test void duplicateModelReportIsEmittedOnce() {
        var s=morning("DOCTOR");
        brain.protect(s.day(),s.name());
        var llm=new LlmTextGenerator(){
            public boolean isConfigured(){return true;}
            public Optional<String> generate(String p,long t){
                return Optional.of("""
                    {"speak":true,"intent":"CLAIM_ROLE","message":"나 자신을 지켰어 {REPORT}"}
                    """);
            }
        };
        var strategy=new LlmBotStrategy(llm,new RandomBotStrategy(new Random(1)));
        var draft=new BotDecisionEngine.Plan(SpeechIntent.ANSWER,"55",80,"왜?","");
        var choice=strategy.choose(s,draft,brain.modelReport(s),2000);
        assertEquals("나 의사야. 어젯밤엔 자힐했어",choice.plan().line());
        brain.delivered(s,choice.plan(),choice.plan().line());
        assertEquals("",brain.modelReport(s));
    }
}
