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
 * 재시도 없이 즉시 폴백(밤·투표는 RandomBotStrategy, 토론 채팅은 발화 생략)한다.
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
    Optional<Message> decideAction(BotMemory.Snapshot snapshot) {
        Optional<MessageType> typeOpt = BotHarness.actionType(snapshot.role(), snapshot.phase());
        if (typeOpt.isEmpty()) return Optional.empty();
        List<String> validTargets = BotHarness.validTargets(snapshot.name(), snapshot.role(), snapshot.phase(), snapshot.alive());
        if (validTargets.isEmpty()) return Optional.empty();

        if (!llm.isConfigured()) {
            return fallback.act(snapshot.name(), snapshot.role(), snapshot.phase(), snapshot.alive());
        }

        MessageType type = typeOpt.get();
        String prompt = BotHarness.buildActionPrompt(snapshot, type, validTargets);
        long timeoutMs = snapshot.isStorm() ? STORM_TIMEOUT_MS : NORMAL_TIMEOUT_MS;
        Optional<String> raw = llm.generate(prompt, timeoutMs);
        if (raw.isPresent()) {
            Optional<String> validated = BotHarness.validateTarget(raw.get(), validTargets);
            if (validated.isPresent()) {
                return Optional.of(Message.of(type, validated.get()));
            }
        }
        return fallback.act(snapshot.name(), snapshot.role(), snapshot.phase(), snapshot.alive());
    }

    /**
     * 낮 토론 발언을 생성한다.
     * 발언 허용 여부(초반 2회 + 사용자 채팅 반응형)는 BotSpeakScheduler가 조율하며,
     * LLM 미설정·호출 실패·하네스 검증 실패 시 발화를 생략한다.
     */
    Optional<Message> decideChat(BotMemory.Snapshot snapshot) {
        if (!llm.isConfigured()) return Optional.empty();
        if (snapshot.phase() != Phase.DAY_TALK || !snapshot.isAlive()) return Optional.empty();

        String prompt = BotHarness.buildChatPrompt(snapshot);
        long timeoutMs = snapshot.isStorm() ? STORM_TIMEOUT_MS : NORMAL_TIMEOUT_MS;
        Optional<String> raw = llm.generate(prompt, timeoutMs);
        if (raw.isEmpty()) return Optional.empty();
        return BotHarness.validateChat(raw.get(), snapshot)
                .map(text -> Message.of(MessageType.CHAT, text));
    }
}
