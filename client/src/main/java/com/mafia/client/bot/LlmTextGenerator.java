package com.mafia.client.bot;

import java.util.Optional;

/** LLM 텍스트 생성 추상화. 실제 구현은 GeminiClient, 테스트에서는 가짜 응답 주입에 사용한다. */
interface LlmTextGenerator {
    boolean isConfigured();

    Optional<String> generate(String prompt, long timeoutMillis);

    /** 투표와 밤 행동 요청. 구현이 호출 한도를 관리하면 발언 몫을 남기고 남는 호출만 쓴다. */
    default Optional<String> generateAction(String prompt, long timeoutMillis) { return generate(prompt, timeoutMillis); }
}
