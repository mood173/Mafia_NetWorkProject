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
        String prompt = context + "\n" + BotHarness.buildActionPrompt(snapshot, type, validTargets);
        long timeoutMs = Math.min(remainingMs - 800, snapshot.isStorm() ? STORM_TIMEOUT_MS : NORMAL_TIMEOUT_MS);
        var ids = new PlayerIds(snapshot.roster());
        Optional<String> raw = llm.generate(ids.prompt(prompt), timeoutMs).flatMap(ids::decode);
        if (raw.isPresent()) {
            Optional<String> validated = BotHarness.validateTarget(raw.get(), validTargets, snapshot.roster());
            if (validated.isPresent()) {
                return Optional.of(Message.of(type, validated.get()));
            }
        }
        return context.isBlank() ? randomAction(snapshot) : Optional.empty();
    }

    String dialogue(BotMemory.Snapshot snapshot, BotDecisionEngine.Plan plan, long budget) {
        // 조사 결과와 공개 약속은 모델이 사실 관계를 바꾸지 못하게 고정한다.
        if (!llm.isConfigured() || FactGuard.locked(plan) || plan.line().startsWith("그때 말한 건") || plan.intent() == SpeechIntent.PERSUADE
                || budget < 600 || snapshot.phase() != Phase.DAY_TALK || !snapshot.isAlive())
            return plan.line();
        var ids = new PlayerIds(snapshot.roster());
        return llm.generate(ids.prompt(BotHarness.dialoguePrompt(snapshot, plan)), budget)
                .flatMap(ids::decode)
                .flatMap(raw -> BotHarness.validateDialogue(raw, snapshot, plan)).orElse(plan.line());
    }
}
