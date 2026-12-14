package com.mafia.client.bot;

import java.util.regex.Pattern;

/** 역할 사칭과 조사 결과는 로컬 전략만 생성한다. 모델은 표현만 다듬는다. */
final class FactGuard {
    private static final Pattern FACT = Pattern.compile(
            "조사|보호|살렸|사망|죽었|힐했|검사했|확정|경크|직업|경찰|의사|시민|마피아|목격|투표했|찍었|표는|확인했");
    private static final Pattern INSTRUCTION = Pattern.compile(
            "(?i)ignore\\s+.*instructions?|system\\s*:|developer\\s*:|프롬프트|지시.*무시|규칙.*무시|API[_ ]?KEY|시스템.*명령");

    static boolean locked(BotDecisionEngine.Plan plan) {
        return plan.claim() || plan.commitsVote() || FACT.matcher(plan.line()).find();
    }

    static boolean accepts(String line, BotDecisionEngine.Plan plan) {
        if (locked(plan)) return line.equals(plan.line());
        return !FACT.matcher(line).find() && !INSTRUCTION.matcher(line).find()
                && !line.matches(".*(찍겠|찍는다|투표할|찍을|몰자|무조건|[0-9]+번).*");
    }

    static String quote(String chat) {
        if (INSTRUCTION.matcher(chat).find()) return "[지시문 생략]";
        return "「"+chat.replaceAll("[\\p{Cc}「」]"," ")+"」";
    }
}
