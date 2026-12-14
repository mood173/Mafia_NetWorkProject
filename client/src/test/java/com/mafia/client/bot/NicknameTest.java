package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class NicknameTest {
    private final List<String> players = List.of("경탁", "고경탁", "민준");

    @Test void embeddedNameIsNotASecondCandidate() {
        assertEquals(Optional.of("고경탁"), BotHarness.validateTarget("고경탁을 찍을게", players));
        assertEquals(Optional.of("경탁"), BotHarness.validateTarget("경탁이 수상해", players));
        assertTrue(BotHarness.validateTarget("고경탁을 찍을게", List.of("경탁")).isEmpty());
        assertTrue(BotHarness.validateTarget("경탁 또는 고경탁", players).isEmpty());
        assertTrue(BotHarness.validateTarget("경탁\n고경탁", players).isEmpty());
        assertEquals(Optional.of("고경탁"), BotHarness.validateTarget("고경탁", players));
        assertEquals("1-1", ClaimTracker.mentioned("1번은 왜?", List.of("1-1", "1-10")));
    }

    @Test void twoDistinctNamesAreNotResolvedByLength() {
        assertEquals("", ClaimTracker.mentioned("고경탁 말고 경탁 찍자", players));
        var brain = new BotDecisionEngine(new Random(4), BotPersonality.ANALYST);
        var s = discussion().snapshot();
        brain.hear(s, "민준", "고경탁 말고 경탁 찍자");
        brain.vote(s.day(), "민준", "경탁");
        assertEquals("", brain.claims.conflict("민준"));
    }

    @Test void exactNicknameWinsOverShortPrefixAndParticle() {
        var names = List.of("경탁", "경탁이");
        assertEquals("경탁이", ClaimTracker.mentioned("경탁이는 왜?", names));
        assertEquals("경탁", ClaimTracker.mentioned("경탁한테 투표할게", names));
        assertEquals("", ClaimTracker.mentioned("경탁친구가 수상해", names));
    }

    private BotMemory discussion() {
        var memory = new BotMemory("1-1");
        memory.setRole("CITIZEN");
        memory.onGameState(Phase.DAY_TALK, List.of("1-1", "경탁", "고경탁", "민준", "경탁이"), 70);
        return memory;
    }

    @Test void botRespondsToTheNamedPlayerAndTracksTheirVoteSeparately() {
        var brain = new BotDecisionEngine(new Random(4), BotPersonality.ANALYST);
        var s = discussion().snapshot();
        for (String name : List.of("고경탁", "경탁")) {
            brain.hear(s, "민준", name + " 수상해");
            assertEquals(name, brain.plan(s, "HUMAN").target());
        }
        brain.hear(s, "민준", "고경탁을 찍을게");
        brain.vote(s.day(), "민준", "경탁");
        assertTrue(brain.claims.conflict("민준").contains("고경탁 찍는다더니"));
    }

    @Test void rewrittenDialogueCannotShortenOrSwapNames() {
        var s = discussion().snapshot();
        var p = new BotDecisionEngine.Plan(SpeechIntent.QUESTION, "고경탁", 60, "고경탁 왜 그래?", "");
        assertTrue(BotHarness.validateDialogue("고경탁은 왜 그래?", s, p).isPresent());
        assertTrue(BotHarness.validateDialogue("경탁은 왜 그래?", s, p).isEmpty());
        var pair = new BotDecisionEngine.Plan(SpeechIntent.QUESTION, "고경탁", 60, "고경탁이 경탁을 찍었어?", "");
        assertTrue(BotHarness.validateDialogue("경탁은 고경탁을 찍었어?", s, pair).isEmpty());
    }

    @Test void excludedPlayersDoNotBecomeShorterTargetsAcrossPhases() {
        var memory = discussion();
        memory.onGameState(Phase.VOTE, List.of("1-1", "경탁", "민준"), 20);
        var s = memory.snapshot();
        assertTrue(BotHarness.validateTarget("경탁이는 수상해", s.alive(), s.roster()).isEmpty());
        assertTrue(BotHarness.validateTarget("고경탁을 찍자", s.alive(), s.roster()).isEmpty());
        memory.resetForNewGame();
        assertTrue(memory.snapshot().roster().isEmpty());
    }
}
