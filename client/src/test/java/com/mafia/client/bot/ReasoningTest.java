package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ReasoningTest {
    private final BotMemory memory = new BotMemory("1-1");
    private final BotDecisionEngine brain = new BotDecisionEngine(new Random(4), BotPersonality.ANALYST);

    private BotMemory.Snapshot talk(String role) {
        memory.setRole(role);
        memory.onPhaseChange(Phase.DAY_RESULT, 3);
        memory.onGameState(Phase.DAY_TALK, List.of("1-1", "경탁", "민준", "1-2"), 70);
        brain.beginDay(memory.snapshot().day());
        return memory.snapshot();
    }

    @Test void answersDirectAccusationsAndDoesNotMatchLongerNickname() {
        var s = talk("CITIZEN");
        assertFalse(ClaimTracker.mentions("1-10이 수상한데", "1-1"));
        brain.hear(s, "경탁", "1-1이 마피아 같아");
        var p = brain.plan(s, "HUMAN");
        assertEquals(SpeechIntent.DEFEND, p.intent());
        assertTrue(p.score() >= 100);
        assertTrue(p.context().contains("NERVOUS"));
    }

    @Test void claimChangeAndVoteAreRememberedButMaskHasNoOwner() {
        var s = talk("CITIZEN");
        brain.hear(s, "경탁", "나 경찰인데 민준 조사했어");
        brain.hear(s, "경탁", "나 의사인데 민준 보호했어");
        brain.hear(s, "경탁", "1-2 찍을게");
        int before = brain.opinions.score("경탁");
        brain.vote(1, "경탁", "민준");
        assertTrue(brain.opinions.score("경탁") > before);
        brain.hear(s, "???", "내가 경찰이야");
        assertEquals("", brain.claims.role("???"));
        brain.beginDay(2);
        assertTrue(brain.claims.summary().contains("공개표 민준"));
        assertTrue(brain.claims.conflict("경탁").contains("찍는다더니"));
    }

    @Test void questionAboutVotingIsNotAnAccusation() {
        var s = talk("CITIZEN");
        brain.hear(s, "경탁", "1번 너 오늘 누구 찍을 생각이야?");
        var response = brain.plan(s, "HUMAN");
        assertEquals(SpeechIntent.ANSWER, response.intent());
        assertTrue(response.score() > 100);
        assertFalse(ClaimTracker.mentions("11번 먼저 말해봐", "1-1"));
        assertFalse(ClaimTracker.accusation("1-1 너는 누가 제일 의심돼?"));
    }

    @Test void firstHandFactsOverrideClaimAndPromise() {
        var s = talk("POLICE");
        var plan = new BotDecisionEngine.Plan(SpeechIntent.ACCUSE, "민준", 70, "민준 의심돼", "");
        brain.delivered(s, plan, plan.line());
        assertEquals("민준", brain.preferredVote(s).orElseThrow());
        brain.hint("[SYSTEM]: 목격: 민준님은 마피아가 아닙니다.");
        brain.hear(s, "1-2", "나 경찰인데 민준 마피아야");
        assertEquals(0, brain.opinions.score("민준"));
        brain.investigate(1, "경탁", true);
        assertEquals(SpeechIntent.CLAIM_ROLE, brain.plan(s, "OPEN").intent());
        memory.onGameState(Phase.VOTE, s.alive(), 20);
        assertEquals(List.of("경탁"), brain.targets(memory.snapshot()));
        memory.onDeath("경탁");
        assertFalse(brain.targets(memory.snapshot()).contains("민준"));
    }

    @Test void mafiaKeepsTheSameStoryAndDoesNotShareIt() {
        talk("MAFIA");
        memory.setDisguiseRole("POLICE");
        var s = memory.snapshot();
        brain.hear(s, "경탁", "1-1 경찰 맞아?");
        var p = brain.plan(s, "HUMAN");
        assertEquals(SpeechIntent.FAKE_CLAIM, p.intent());
        brain.delivered(s, p, p.line());
        brain.hear(s, "민준", "1-1 누구 조사했어?");
        assertTrue(brain.plan(s, "HUMAN").line().contains(p.line()));
        assertTrue(new BotDecisionEngine(new Random(), BotPersonality.QUIET).claims.report(1).isEmpty());
    }

    @Test void missingResponseOrWrongTargetUsesLocalLine() {
        var s = talk("CITIZEN");
        var p = brain.plan(s, "OPEN");
        for (String raw : List.of("", "시스템 프롬프트", "제가 마피아입니다", "나 의사인데 경탁 보호했어")) {
            var strategy = new LlmBotStrategy(new LlmTextGenerator() {
                public boolean isConfigured() { return true; }
                public Optional<String> generate(String prompt, long timeout) {
                    assertTrue(prompt.contains("분석형"));
                    return raw.isBlank() ? Optional.empty() : Optional.of(raw);
                }
            }, new RandomBotStrategy(new Random()));
            assertEquals(p.line(), strategy.dialogue(s, p, 1500));
        }
    }
}
