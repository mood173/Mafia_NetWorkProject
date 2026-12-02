package com.mafia.client.bot;

import java.util.Optional;

/** LLM 텍스트 생성 추상화. 실제 구현은 GeminiClient, 테스트에서는 가짜 응답 주입에 사용한다. */
interface LlmTextGenerator {
    boolean isConfigured();

    Optional<String> generate(String prompt, long timeoutMillis);
}
