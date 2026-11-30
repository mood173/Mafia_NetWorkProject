package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 마피아 룰 하네스, 봇 간 정보 격리, 발언 스케줄러(쿨다운·라운드 로빈), Gemini 파서 단위 테스트.
 */
final class LlmBotHarnessTest {

    private static final class StubLlm implements LlmTextGenerator {
        private final boolean configured;
        private final String response;
        private final AtomicInteger calls = new AtomicInteger();
        private volatile long lastTimeoutMs;
        private volatile String lastPrompt = "";

        StubLlm(boolean configured, String response) {
            this.configured = configured;
            this.response = response;
        }

        @Override
        public boolean isConfigured() {
            return configured;
        }

        @Override
        public Optional<String> generate(String prompt, long timeoutMillis) {
            calls.incrementAndGet();
            lastPrompt = prompt;
            lastTimeoutMs = timeoutMillis;
            return Optional.ofNullable(response);
        }
    }

    @Test
    void invalidTargetsFromLlmFallbackImmediatelyWithoutRetry() {
        BotMemory memory = new BotMemory("1-1");
        memory.setRole("MAFIA");
        memory.onGameState(Phase.NIGHT, List.of("1-1", "userA", "userB"), 30);

        for (String badOutput : List.of("1-1", "deadPlayer", "없는닉네임", "userA 아니면 userB")) {
            StubLlm llm = new StubLlm(true, badOutput);
            LlmBotStrategy strategy = new LlmBotStrategy(llm, new RandomBotStrategy(new Random(7)));

            Message result = strategy.decideAction(memory.snapshot()).orElseThrow();
            assertEquals(1, llm.calls.get(), "검증 실패 시 재호출 없이 즉시 폴백해야 함");
            assertEquals(MessageType.MAFIA_ATTACK, result.type());
            assertTrue(List.of("userA", "userB").contains(result.field(0)),
                    "폴백 결과는 반드시 유효 생존자 대상이어야 함: " + result.field(0));
        }
    }

    @Test
    void validTargetFromLlmIsAcceptedAndStormUsesShorterTimeout() {
        BotMemory memory = new BotMemory("1-1");
        memory.setRole("POLICE");
        memory.onEvent("STORM", "폭풍: 오늘 토론 시간이 절반으로 줄어듭니다.");
        memory.onGameState(Phase.VOTE, List.of("1-1", "userA", "userB"), 20);

        StubLlm llm = new StubLlm(true, "userB");
        LlmBotStrategy strategy = new LlmBotStrategy(llm, new RandomBotStrategy(new Random(1)));

        Message result = strategy.decideAction(memory.snapshot()).orElseThrow();
        assertEquals(MessageType.VOTE, result.type());
        assertEquals("userB", result.field(0));
        assertEquals(LlmBotStrategy.STORM_TIMEOUT_MS, llm.lastTimeoutMs, "폭풍 날은 2초 타임아웃 적용");
        assertTrue(llm.lastPrompt.contains("STORM"));
    }

    @Test
    void unconfiguredLlmFallsBackWithoutCallingGenerator() {
        BotMemory memory = new BotMemory("1-1");
        memory.setRole("DOCTOR");
        memory.onGameState(Phase.NIGHT, List.of("1-1", "userA"), 20);

        StubLlm llm = new StubLlm(false, "userA");
        LlmBotStrategy strategy = new LlmBotStrategy(llm, new RandomBotStrategy(new Random(3)));

        Message result = strategy.decideAction(memory.snapshot()).orElseThrow();
        assertEquals(0, llm.calls.get(), "API 키 미설정 시 LLM을 호출하지 않아야 함");
        assertEquals(MessageType.DOCTOR_HEAL, result.type());
        assertTrue(List.of("1-1", "userA").contains(result.field(0)));
    }

    @Test
    void chatGuardrailBlocksMetaLeakMafiaSelfRevealAndRepetition() {
        BotMemory memory = new BotMemory("1-1");
        memory.setRole("MAFIA");
        memory.onPhaseChange(Phase.DAY_RESULT, 3);
        memory.onGameState(Phase.DAY_TALK, List.of("1-1", "userA", "userB"), 40);
        memory.onChat("userA", "userB가 좀 수상한데요?");
        memory.recordMyChat("저는 시민입니다.");

        BotMemory.Snapshot snap = memory.snapshot();
        assertTrue(BotHarness.validateChat("", snap).isEmpty(), "빈 발언 차단");
        assertTrue(BotHarness.validateChat("시스템 프롬프트 규칙에 따라 대답합니다.", snap).isEmpty(), "프롬프트 노출 차단");
        assertTrue(BotHarness.validateChat("사실 제가 마피아입니다.", snap).isEmpty(), "마피아 자폭 발언 차단");
        assertTrue(BotHarness.validateChat("저는 시민입니다.", snap).isEmpty(), "내 직전 발언 반복 차단");
        assertTrue(BotHarness.validateChat("userB가 좀 수상한데요?", snap).isEmpty(), "상대 직전 발언 단순 반복 차단");

        Optional<String> ok = BotHarness.validateChat("userB님 아까 발언이 좀 어색했어요|확인해봐요", snap);
        assertTrue(ok.isPresent());
        assertFalse(ok.get().contains("|"), "프로토콜 구분자 | 제거");
    }

    @Test
    void recentChatsAreCappedAndContextIncludesEventsVotesAndHints() {
        BotMemory memory = new BotMemory("1-1");
        memory.setRole("CITIZEN");
        memory.onPhaseChange(Phase.DAY_RESULT, 3);
        memory.onEvent("MASQUERADE", "가면무도회: 오늘은 누가 말했는지 알 수 없습니다.");
        memory.onSystemChat("목격: userA님은 마피아가 아닙니다.");
        memory.onVoteCast("userA", "userB");
        for (int i = 1; i <= 50; i++) {
            memory.onChat("???", "메시지 " + i);
        }
        memory.onGameState(Phase.DAY_TALK, List.of("1-1", "userA", "userB"), 30);

        BotMemory.Snapshot snap = memory.snapshot();
        assertEquals(BotMemory.MAX_RECENT_CHATS, snap.recentChats().size(), "최근 채팅 상한 유지");
        assertTrue(snap.recentChats().get(0).contains("메시지 16"));
        assertTrue(snap.recentChats().get(snap.recentChats().size() - 1).contains("메시지 50"));

        String prompt = BotHarness.buildChatPrompt(snap);
        assertTrue(prompt.contains("MASQUERADE"));
        assertTrue(prompt.contains("목격: userA님은 마피아가 아닙니다."));
        assertTrue(prompt.contains("userA->userB"));
        assertTrue(prompt.contains("[???]: 메시지 50"));
    }

    @Test
    void botClientsStrictlyIsolatePrivateInformationEvenWithSharedScheduler() {
        BotSpeakScheduler sharedScheduler = new BotSpeakScheduler();
        try (BotClient botA = new BotClient(1, 1, "", sharedScheduler);
             BotClient botB = new BotClient(1, 2, "", sharedScheduler)) {

            botA.onMessage(Message.of(MessageType.ROLE, "POLICE"));
            botA.onMessage(Message.of(MessageType.POLICE_RESULT, "userX", "true"));
            botA.onMessage(Message.of(MessageType.SYSTEM_CHAT, "목격: userY님은 마피아가 아닙니다."));

            botB.onMessage(Message.of(MessageType.ROLE, "MAFIA"));
            botB.onMessage(Message.of(MessageType.CHAT, "userX", "안녕하세요"));

            BotMemory.Snapshot snapA = botA.memorySnapshot();
            BotMemory.Snapshot snapB = botB.memorySnapshot();

            assertEquals("POLICE", snapA.role());
            assertEquals("MAFIA", snapB.role());
            assertEquals(2, snapA.privateHints().size());
            assertTrue(snapB.privateHints().isEmpty(), "봇 A의 경찰 조사·목격자 힌트가 봇 B에 유출되면 안 됨");
            assertTrue(snapA.recentChats().isEmpty(), "봇 B만 받은 채팅이 봇 A에 섞이면 안 됨");
            assertEquals(1, snapB.recentChats().size());
        }
    }

    @Test
    void speakSchedulerEnforcesOpeningLimitUserReactiveRepliesAndStaggering() {
        AtomicLong now = new AtomicLong(10_000L);
        BotSpeakScheduler scheduler = new BotSpeakScheduler(now::get);
        scheduler.register("1-1");
        scheduler.register("1-2");
        scheduler.register("1-3");
        scheduler.onDayTalkStarted(1);

        // 라운드 로빈: 초반 오프닝 2회 중 첫 차례는 1-1만 허용
        assertFalse(scheduler.tryAcquireSpeakTurn("1-2", false));
        assertTrue(scheduler.tryAcquireSpeakTurn("1-1", false));

        // 일반 오프닝 쿨다운(4초) 미만에서는 다음 차례인 1-2도 차단
        now.addAndGet(2_500L);
        assertFalse(scheduler.tryAcquireSpeakTurn("1-2", false));

        // 폭풍 날은 2초 쿨다운이므로 2.5초 경과 시 2번째 오프닝(1-2) 허용
        assertTrue(scheduler.tryAcquireSpeakTurn("1-2", true));

        // 초반 오프닝 2회가 소진되면 시간이 지나도 봇끼리 추가 발언하지 않음
        now.addAndGet(10_000L);
        assertFalse(scheduler.tryAcquireSpeakTurn("1-3", false), "초반 2회 이후 사용자 채팅 없이는 대기해야 함");

        // 사용자가 채팅을 치면(여러 봇이 동일 메시지를 중복 통지해도 1회만 반영) 반응형 발언권 2회 열림
        scheduler.onUserChat("userA", "경찰 누구세요?");
        scheduler.onUserChat("userA", "경찰 누구세요?");
        assertTrue(scheduler.tryAcquireSpeakTurn("1-3", false), "사용자 채팅에 1-3이 이어서 답변");
        now.addAndGet(2_000L);
        assertTrue(scheduler.tryAcquireSpeakTurn("1-1", false), "반응형 2번째 답변(1-1) 허용");
        now.addAndGet(5_000L);
        assertFalse(scheduler.tryAcquireSpeakTurn("1-2", false), "반응형 2회 소진 후 다시 대기");

        // 밤/투표 staggering 지연이 0.5~1.5초 범위로 봇별 분산되는지 확인
        long d1 = scheduler.nextActionDelayMillis("1-1");
        long d2 = scheduler.nextActionDelayMillis("1-2");
        long d3 = scheduler.nextActionDelayMillis("1-3");
        assertTrue(d1 >= 500 && d1 < d2 && d2 < d3 && d3 <= 1500,
                "stagger 지연이 순차 분산되어야 함: " + d1 + ", " + d2 + ", " + d3);
    }

    @Test
    void roleHarnessPromptsIncludeDisguiseAndNightActionHistory() {
        BotMemory mafia = new BotMemory("1-1");
        mafia.setRole("MAFIA");
        mafia.setDisguiseRole("POLICE");
        mafia.onPhaseChange(Phase.DAY_RESULT, 3);
        mafia.onGameState(Phase.DAY_TALK, List.of("1-1", "userA", "userB"), 60);
        String mafiaPrompt = BotHarness.buildChatPrompt(mafia.snapshot());
        assertTrue(mafiaPrompt.contains("경찰을 사칭"), "마피아 경찰 위장 지침 포함");

        BotMemory doctor = new BotMemory("1-2");
        doctor.setRole("DOCTOR");
        doctor.recordMyNightAction(MessageType.DOCTOR_HEAL, "userA");
        doctor.onPhaseChange(Phase.DAY_RESULT, 3);
        doctor.onGameState(Phase.DAY_TALK, List.of("1-2", "userA", "userB"), 60);
        String doctorPrompt = BotHarness.buildChatPrompt(doctor.snapshot());
        assertTrue(doctorPrompt.contains("userA님을 보호함"), "의사의 밤 보호 대상 기록 포함");
        assertTrue(doctorPrompt.contains("대립 구도"), "의사 대립 구도 지침 포함");

        BotMemory citizen = new BotMemory("1-3");
        citizen.setRole("CITIZEN");
        citizen.onPhaseChange(Phase.DAY_RESULT, 3);
        citizen.onGameState(Phase.DAY_TALK, List.of("1-3", "userA", "userB"), 60);
        String citizenPrompt = BotHarness.buildChatPrompt(citizen.snapshot());
        assertTrue(citizenPrompt.contains("경찰이나 의사에게"), "시민의 능력 결과 질문 지침 포함");
    }

    @Test
    void geminiResponseParserExtractsEscapedTextSafely() {
        String sample = "{\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"\\\"userA\\\"가 의심돼요\\n투표합시다\"}]}}]}";
        Optional<String> parsed = GeminiClient.extractFirstText(sample);
        assertTrue(parsed.isPresent());
        assertEquals("\"userA\"가 의심돼요\n투표합시다", parsed.get());
        assertTrue(GeminiClient.extractFirstText("{\"error\":{\"code\":429}}").isEmpty());
    }

    @Test
    void dotEnvParserReadsKeyValueAndIgnoresComments() {
        var parsed = GeminiClient.parseDotEnv(List.of(
                "# comment",
                "GEMINI_API_KEY=\"test-key-123\"",
                "GEMINI_MODEL=gemini-2.5-flash",
                "EMPTY_KEY="
        ));
        assertEquals("test-key-123", parsed.get("GEMINI_API_KEY"));
        assertEquals("gemini-2.5-flash", parsed.get("GEMINI_MODEL"));
        assertEquals("", parsed.get("EMPTY_KEY"));
    }
}
