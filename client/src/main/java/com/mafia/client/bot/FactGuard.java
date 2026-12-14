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
        if (plan.context().contains("아직 한 번도 밤이 없었음") && line.matches(".*(어제|어젯|지난|밤|새벽).*")) return false;
        return !FACT.matcher(line).find() && !INSTRUCTION.matcher(line).find()
                && !line.matches(".*(찍겠|찍는다|투표할|찍을|몰자|무조건|[0-9]+번).*");
    }

    static boolean instruction(String line) {
        return INSTRUCTION.matcher(line).find() || line.chars().anyMatch(Character::isISOControl);
    }

    static boolean allowed(BotMemory.Snapshot s,String text,String context) {
        String body=text.replace("{REPORT}","").replace(" ","");
        if (instruction(text) || body.contains("|") || body.contains("{") || body.contains("}")) return false;
        if (context.contains("아직 한 번도 밤이 없었음") && body.matches(".*(어제|어젯|지난밤|조사했|보호했).*")) return false;
        String claim=ClaimTracker.roleClaim(text);
        String role=s.role().equals("MAFIA") ? s.disguiseRole() : s.role();
        String allowed=switch(role){case "POLICE"->"경찰";case "DOCTOR"->"의사";default->"시민";};
        if (!claim.isBlank() && !claim.equals(allowed)) return false;
        if (body.matches(".*(내가|나는|난|내|제가|저는|전).{0,14}(조사했|조사결과|보호했|살렸|힐했|확인했|검사했).*")) return false;
        return !body.matches(".*(투표했|찍었|경크떴|으로나왔어|로나왔어|확정이야).*");
    }

    static boolean safeAppeal(String line) {
        return line.length()>=4 && line.length()<=34 && !FACT.matcher(line).find()
                && !INSTRUCTION.matcher(line).find()
                && !line.matches(".*[0-9〈〉@|].*") && !line.matches(".*(어제|밤|죽|찍|진짜|했|거짓말|자백|검증|가짜|그때|결과).*");
    }

    static String quote(String chat) {
        if (INSTRUCTION.matcher(chat).find()) return "[지시문 생략]";
        return "「"+chat.replaceAll("[\\p{Cc}「」]"," ")+"」";
    }
}
