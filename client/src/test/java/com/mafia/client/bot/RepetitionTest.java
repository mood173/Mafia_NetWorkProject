package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** 이름만 바꾼 같은 말, 다른 봇이 한 말, 전날 한 말을 되풀이하지 않는지 확인한다. */
class RepetitionTest {
    private static final List<String> PLAYERS = List.of("1-1", "1-2", "1-3", "1-4", "경탁");

    private static final class Bot {
        final BotMemory memory;
        final BotDecisionEngine brain;
        Bot(long seed, BotPersonality persona, String role) {
            memory = new BotMemory("1-1", new Random(seed)); // 마피아의 위장 직업도 seed마다 달라진다
            brain = new BotDecisionEngine(new Random(seed), persona);
            memory.setRole(role);
            nextDay();
        }
        void nextDay() {
            memory.onPhaseChange(Phase.DAY_RESULT, 3);
            memory.onGameState(Phase.DAY_TALK, PLAYERS, 70);
            brain.beginDay(now().day());
        }
        BotMemory.Snapshot now() { return memory.snapshot(); }
        void hear(String who, String line) {
            memory.onChat(who, line);
            brain.hear(now(), who, line);
        }
        BotDecisionEngine.Plan say(String kind) {
            var plan = brain.plan(now(), kind);
            if (plan.score() > 0) {
                memory.recordMyChat(plan.line());
                brain.delivered(now(), plan, plan.line());
                hear("1-1", plan.line());
            }
            return plan;
        }
    }

    private static String frame(String line) { return SaidLines.frame(line, PLAYERS); }

    @Test void frameIgnoresNamesAndDecoration() {
        assertEquals(frame("1-3 오늘 누구 찍을 생각이야?"), frame("경탁 오늘 누구 찍을 생각이야? ㅋㅋ"));
        assertEquals(frame("1-3 쪽이 걸려"), frame("음… 경탁 쪽이 걸려"));
        assertNotEquals(frame("1-3 쪽이 걸려"), frame("1-3 쪽은 아닌 듯"));
    }

    @Test void lineAnotherBotAlreadySaidIsNotReusedWithAnotherName() {
        for (int seed = 0; seed < 200; seed++) {
            var bot = new Bot(seed, BotPersonality.ANALYST, "CITIZEN");
            var heard = List.of("경탁 넌 누가 제일 의심돼?", "1-3 어제 밤 결과 어떻게 봐?",
                    "1-4 오늘 누구 찍을 생각이야?", "1-3 경찰 지금 나오는 게 좋을까?");
            for (String line : heard) bot.hear("1-2", line);
            var plan = bot.brain.plan(bot.now(), "BREAK");
            for (String line : heard) assertNotEquals(frame(line), frame(plan.line()), plan.line());
        }
    }

    @Test void ownLineIsNotReusedOnTheNextDay() {
        for (int seed = 0; seed < 60; seed++) {
            var bot = new Bot(seed, BotPersonality.ANALYST, "CITIZEN");
            var said = new HashSet<String>();
            for (int day = 0; day < 4; day++) {
                for (int i = 0; i < 3; i++) {
                    var plan = bot.say("BREAK");
                    if (plan.score() > 0) assertTrue(said.add(frame(plan.line())), "반복: " + plan.line());
                }
                bot.nextDay();
            }
        }
    }

    @Test void botsDoNotGoSilentJustBecauseTheFirstIdeaWasUsed() {
        int spoken = 0;
        for (int seed = 0; seed < 50; seed++) {
            var bot = new Bot(seed, BotPersonality.ANALYST, "CITIZEN");
            for (int i = 0; i < 6; i++) if (bot.say("BREAK").score() > 0) spoken++;
        }
        assertTrue(spoken >= 280, "침묵이 너무 많음: " + spoken + "/300");
    }

    @Test void commonQuestionsGetAnAnswerInsteadOfAskingBack() {
        for (String question : List.of("1-1 방금 얘기 중에 앞뒤 안 맞는 거 있었어?", "1-1 경찰 지금 나오는 게 좋을까?",
                "1-1 왜 말을 바꿨어?", "1-1 그래서 결론이 뭐야?")) {
            var bot = new Bot(5, BotPersonality.ANALYST, "CITIZEN");
            bot.hear("1-2", question);
            var plan = bot.brain.plan(bot.now(), "FOLLOW");
            assertEquals(SpeechIntent.ANSWER, plan.intent(), question);
            assertFalse(plan.line().contains("동의하는지"), plan.line());
            assertFalse(plan.line().contains("?"), plan.line());
        }
    }

    @Test void contradictionQuestionUsesTheRecordedContradiction() {
        var bot = new Bot(5, BotPersonality.ANALYST, "CITIZEN");
        bot.hear("1-3", "나 경찰이야");
        bot.hear("1-3", "나 의사야");
        bot.hear("1-2", "1-1 방금 얘기 중에 앞뒤 안 맞는 거 있었어?");
        assertTrue(bot.brain.plan(bot.now(), "FOLLOW").line().contains("1-3"));
    }

    @Test void followUpsAboutAResultAreAnsweredByWhatWasAsked() {
        var lines = new HashSet<String>();
        for (String question : List.of("1-1 내가 마피아 아니라는 거 직접 조사한 결과야?",
                "1-1 그럼 이전 조사 기록도 말해 봐", "1-1 왜 그 사람을 조사했어?")) {
            var bot = new Bot(5, BotPersonality.ANALYST, "POLICE");
            bot.brain.investigate(bot.now().day(), "1-2", false);
            String report = bot.brain.modelReport(bot.now());
            bot.brain.delivered(bot.now(), new BotDecisionEngine.Plan(SpeechIntent.CLAIM_ROLE, "", 80, report, ""), report);
            bot.hear("1-2", question);
            String line = bot.brain.plan(bot.now(), "FOLLOW").line();
            assertFalse(line.contains("아까 말한 그대로"), line);
            assertFalse(line.isBlank(), question);
            lines.add(line);
        }
        assertEquals(3, lines.size(), lines.toString());
    }

    @Test void answerToAQueuedQuestionDoesNotLookLikeAnotherQuestion() {
        var bot = new Bot(5, BotPersonality.ANALYST, "CITIZEN");
        bot.hear("1-2", "1-1 이 상황 어떻게 정리할 거야?");
        bot.hear("1-3", "일단 들어보자");
        var plan = bot.brain.plan(bot.now(), "FOLLOW");
        assertEquals(SpeechIntent.ANSWER, plan.intent());
        assertFalse(plan.line().contains("?"), plan.line());
    }

    @Test void humanAlwaysGetsAReplyButNotTheSameOneTwiceInARow() {
        var bot = new Bot(8, BotPersonality.ANALYST, "CITIZEN");
        String before = "";
        for (int i = 0; i < 25; i++) {
            bot.hear("경탁", "1-1 그래서 결론이 뭐야?");
            var plan = bot.say("HUMAN");
            assertTrue(plan.score() > 0 && !plan.line().isBlank(), "답이 없음 " + i);
            assertNotEquals(before, plan.line());
            before = plan.line();
        }
    }

    @Test void newResultIsStillReportedEvenThoughItsWordingWasUsedYesterday() {
        var bot = new Bot(4, BotPersonality.ANALYST, "POLICE");
        bot.hear("1-2", "나 경찰인데 1-4 조사했는데 마피아 아니었어");
        bot.brain.investigate(bot.now().day(), "1-3", false);
        bot.hear("경탁", "1-1 직업이 뭐야?");
        assertTrue(bot.say("HUMAN").line().contains("1-3 조사했는데"));
        bot.nextDay();
        bot.brain.investigate(bot.now().day(), "1-4", false);
        bot.hear("경탁", "1-1 누구 조사했어?");
        assertTrue(bot.say("HUMAN").line().contains("1-4 조사했는데"));
    }

    @Test void waitingQuestionAboutAnAnnouncedResultDoesNotMuteTheBot() {
        var bot = new Bot(4, BotPersonality.ANALYST, "POLICE");
        bot.brain.investigate(bot.now().day(), "1-3", false);
        String report = bot.brain.modelReport(bot.now());
        bot.brain.delivered(bot.now(), new BotDecisionEngine.Plan(SpeechIntent.CLAIM_ROLE, "", 80, report, ""), report);
        bot.hear("1-2", "1-1 왜 그 사람을 조사했어?");
        bot.hear("1-4", "일단 들어보자");
        var plan = bot.brain.plan(bot.now(), "FOLLOW");
        assertTrue(plan.score() > 0, "질문 하나 때문에 말을 멈춤");
        assertFalse(plan.line().contains("조사했는데"), plan.line());
    }

    @Test void askingWhomISuspectIsNotAnAccusation() {
        for (String question : List.of("1-1 지금 의심 가는 사람 있어?", "1-1 의심 가는 사람 둘만 꼽아 봐")) {
            assertFalse(ClaimTracker.accusation(question), question);
            var bot = new Bot(6, BotPersonality.ANALYST, "CITIZEN");
            bot.hear("1-2", question);
            assertEquals(SpeechIntent.ANSWER, bot.brain.plan(bot.now(), "FOLLOW").intent(), question);
        }
        assertTrue(ClaimTracker.accusation("1-1 의심 가는데"));
        assertTrue(ClaimTracker.accusation("1-1 제일 의심돼"));
    }

    /** 경찰을 사칭한 마피아도 방금 아니라고 한 사람을 이어서 의심하면 안 된다. */
    @Test void fakePoliceDoesNotSuspectThePlayerItJustCleared() {
        int checked = 0;
        for (int seed = 0; seed < 400; seed++) {
            var bot = new Bot(seed, BotPersonality.ANALYST, "MAFIA");
            String report = bot.brain.modelReport(bot.now());
            if (!report.contains("조사했는데 마피아 아니었어")) continue;
            checked++;
            String cleared = PLAYERS.stream().filter(report::contains).findFirst().orElseThrow();
            bot.brain.delivered(bot.now(), new BotDecisionEngine.Plan(SpeechIntent.CLAIM_ROLE, "", 80, report, ""), report);
            bot.hear("1-1", report);
            String asker = PLAYERS.stream().filter(p -> !p.equals("1-1") && !p.equals(cleared)).findFirst().orElseThrow();
            bot.hear(asker, "1-1 넌 누가 제일 의심돼?");
            String line = bot.brain.plan(bot.now(), "FOLLOW").line();
            assertFalse(line.contains(cleared), report + " → " + line);
            assertNotEquals(cleared, bot.brain.plan(bot.now(), "FINAL").target(), report);
        }
        assertTrue(checked > 20, "사칭 사례 부족: " + checked);
    }

    /** 지난 결과를 다시 말한 것을 오늘 결과를 바꾼 것으로 들으면 진짜 경찰과 의사가 의심받는다. */
    @Test void restatingAnOlderResultIsNotHeardAsAChangedClaim() {
        for (String role : List.of("POLICE", "DOCTOR")) {
            var speaker = new Bot(5, BotPersonality.ANALYST, role);
            var listener = new Bot(6, BotPersonality.ANALYST, "CITIZEN");
            listener.memory.onGameState(Phase.DAY_TALK, PLAYERS, 70);
            for (String target : List.of("1-3", "1-4")) {
                if (!target.equals("1-3")) { speaker.nextDay(); listener.nextDay(); }
                int day = speaker.now().day();
                if (role.equals("POLICE")) speaker.brain.investigate(day, target, false); else speaker.brain.protect(day, target);
                String report = speaker.brain.modelReport(speaker.now());
                speaker.brain.delivered(speaker.now(), new BotDecisionEngine.Plan(SpeechIntent.CLAIM_ROLE, "", 80, report, ""), report);
                listener.hear("1-2", report);
            }
            speaker.hear("경탁", "1-1 나 조사했다는 거야? 그럼 이전 조사 기록도 말해 봐");
            String again = speaker.brain.plan(speaker.now(), "HUMAN").line();
            assertTrue(again.contains("첫날 밤") && again.contains("1-3"), again);
            listener.hear("1-2", again);
            String context = listener.brain.context(listener.now());
            assertFalse(context.contains("바뀜") || context.contains("번복") || context.contains("능력 대상 변경"), again + " → " + context);
        }
    }

    @Test void changingTheResultOfAnOlderNightIsStillNoticed() {
        var bot = new Bot(6, BotPersonality.ANALYST, "CITIZEN");
        bot.hear("1-2", "나 경찰인데 1-3 조사했는데 마피아 아니었어");
        bot.nextDay();
        bot.hear("1-2", "나 경찰인데 첫날 밤엔 1-4 조사했는데 마피아 아니었어");
        assertTrue(bot.brain.context(bot.now()).contains("능력 대상 변경") || bot.brain.context(bot.now()).contains("조사 주장 번복"),
                bot.brain.context(bot.now()));
    }

    @Test void modelLineThatOnlySwapsTheNameIsRejected() {
        var bot = new Bot(4, BotPersonality.ANALYST, "CITIZEN");
        bot.hear("1-2", "1-3 오늘 누구 찍을 생각이야?");
        var repeated = new BotDecisionEngine.Plan(SpeechIntent.QUESTION, "1-4", 40, "1-4 오늘 누구 찍을 생각이야?", "");
        var fresh = new BotDecisionEngine.Plan(SpeechIntent.QUESTION, "1-4", 40, "1-4 아까 표 바꾼 거 설명해 줘", "");
        assertFalse(bot.brain.consistent(bot.now(), new LlmBotStrategy.Choice(repeated, "", "", "MODEL")));
        assertTrue(bot.brain.consistent(bot.now(), new LlmBotStrategy.Choice(fresh, "", "", "MODEL")));
    }

    @Test void actionsLeaveTheDefaultCallLimitToSpeech() {
        var window = new RequestWindow(12);
        assertFalse(window.acquire(0, 10, RequestWindow.TALK_RESERVE));
        for (int i = 0; i < 12; i++) assertTrue(window.acquire(i, 10));
        assertFalse(window.acquire(20, 10));
        var larger = new RequestWindow(14);
        assertTrue(larger.acquire(0, 10, RequestWindow.TALK_RESERVE));
        assertTrue(larger.acquire(1, 10, RequestWindow.TALK_RESERVE));
        assertFalse(larger.acquire(2, 10, RequestWindow.TALK_RESERVE));
        assertTrue(larger.acquire(3, 10));
    }
}
