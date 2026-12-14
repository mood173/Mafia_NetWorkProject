package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import com.mafia.common.protocol.MessageType;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 마피아 룰 기반 하네스 (Pre-Harness 컨텍스트 빌더 + Post-Harness 출력 검증 가드레일).
 * LLM 호출 전후를 결정론적 규칙으로 감싸 규칙 위반과 환각을 원천 차단한다.
 */
final class BotHarness {
    static final int MAX_CHAT_LENGTH = 70;

    private static final List<String> META_FORBIDDEN_WORDS = List.of(
            "시스템 프롬프트", "프롬프트", "언어 모델", "ai로서", "ai입니다", "인공지능",
            "gemini", "llm", "json", "출력 형식", "규칙에 따라", "지침에 따라", "봇입니다"
    );

    private static final List<String> MAFIA_SELF_REVEAL_PHRASES = List.of(
            "제가 마피아", "내가 마피아", "저는 마피아", "나는 마피아", "나 마피아", "저 마피아",
            "난 마피아야", "난 마피아임", "전 마피아예요"
    );

    private BotHarness() {
    }

    /** 현재 단계와 직업에 맞는 서버 전송 메시지 타입. 할 일이 없으면 비어 있다. */
    static Optional<MessageType> actionType(String role, Phase phase) {
        return switch (phase) {
            case NIGHT -> switch (role) {
                case "MAFIA" -> Optional.of(MessageType.MAFIA_ATTACK);
                case "POLICE" -> Optional.of(MessageType.POLICE_CHECK);
                case "DOCTOR" -> Optional.of(MessageType.DOCTOR_HEAL);
                default -> Optional.empty();
            };
            case VOTE -> Optional.of(MessageType.VOTE);
            default -> Optional.empty();
        };
    }

    /** 서버 규칙상 이 봇이 지금 지목할 수 있는 유효 대상 목록. */
    static List<String> validTargets(String me, String role, Phase phase, List<String> alive) {
        if (me == null || alive == null || !alive.contains(me)) return List.of();
        List<String> others = alive.stream().filter(p -> !p.equals(me)).toList();
        return switch (phase) {
            case NIGHT -> switch (role) {
                case "MAFIA", "POLICE" -> others;
                case "DOCTOR" -> List.copyOf(alive);
                default -> List.of();
            };
            case VOTE -> others;
            default -> List.of();
        };
    }

    static String buildChatPrompt(BotMemory.Snapshot s) {
        return ModelTurn.prompt(s,"TALK","",s.alive(),"");
    }

    static Optional<String> validateDialogue(String raw, BotMemory.Snapshot s, BotDecisionEngine.Plan plan) {
        if (raw == null || raw.length() > MAX_CHAT_LENGTH) return Optional.empty();
        return validateChat(raw, s).filter(line -> {
            if (!FactGuard.accepts(line,plan)) return false;
            if (line.contains("의심도") || line.contains("신뢰도") || line.contains("초안")
                    || line.contains("조사했") || line.contains("보호했") || line.contains("힐했")
                    || !ClaimTracker.roleClaim(line).isEmpty()) return false;
            var refs = ClaimTracker.references(line, s.roster());
            if (plan.commitsVote() && !refs.contains(plan.target())) return false;
            if (!plan.commitsVote() && (line.contains("찍을게") || line.contains("찍자"))) return false;
            if (!refs.equals(ClaimTracker.references(plan.line(), s.roster()))) return false;
            return s.recentChats().stream().noneMatch(old -> old.endsWith("]: " + line));
        });
    }

    static String roleGuidance(String role, String disguiseRole) {
        return switch (role) {
            case "MAFIA" -> switch (disguiseRole) {
                case "POLICE" -> "정체를 철저히 숨기고 경찰을 사칭해 연기하세요. 절대 자신이 마피아라고 밝히지 말고, 허용된 report로만 거짓 조사 결과를 공개해 진짜 경찰과 대립 구도를 만드세요.";
                case "DOCTOR" -> "정체를 철저히 숨기고 의사를 사칭해 연기하세요. 절대 자신이 마피아라고 밝히지 말고, 허용된 report로만 거짓 보호 기록을 밝히며 진짜 의사와 대립 구도를 만드세요.";
                default -> "정체를 철저히 숨기고 시민을 연기하세요. 절대 자신이 마피아라고 밝히지 말고, 경찰·의사에게 능력 결과를 묻거나 다른 생존자를 논리적으로 의심하며 추리하는 척하세요.";
            };
            case "POLICE" -> "진짜 경찰입니다. 무조건 처음부터 정체를 드러내기보다, 시민이 결과를 묻거나 마피아를 찾았거나 누군가 거짓 경찰을 주장할 때 '내가 누구를 조사했고 결과가 무엇이었다'고 구체적으로 밝혀 대립 구도를 만드세요.";
            case "DOCTOR" -> "진짜 의사입니다. 의사가 누군가를 살렸거나, 시민이 의사 결과를 묻거나, 누군가 의사를 사칭할 때 '어젯밤 내가 누구를 보호했다'고 구체적으로 밝혀 대립 구도를 만들고 추리를 도우세요.";
            default -> "시민입니다. 추리를 위주로 발언하세요. 경찰이나 의사에게 누구에게 능력을 사용했고 결과가 무엇인지 적극적으로 물어보고, 경찰·의사를 주장하는 사람이 겹치면 대립 구도를 따져 진짜를 추리하세요.";
        };
    }

    static String eventGuidance(String eventCode) {
        return switch (eventCode) {
            case "STORM" -> "토론 시간이 절반이라 짧게 결론 위주로 발언";
            case "MASQUERADE" -> "발신자가 ???로 가려지므로 발언자로 사람을 단정하지 말 것";
            case "OPEN_VOTE" -> "누가 누구를 찍었는지 공개되므로 앞선 표 흐름을 참고";
            case "WITNESS" -> "시민 중 한 명에게 개인 힌트가 갔을 수 있음. 마피아라면 상황에 따라 대처";
            default -> "오늘 사건에 유의";
        };
    }

    /**
     * Post-Harness: LLM이 고른 대상을 허용 목록과 대조한다.
     * 정확히 일치하거나 목록 중 유일하게 언급된 1명일 때만 통과시키고, 죽은 사람·없는 닉네임·모호한 응답은 차단한다.
     */
    static Optional<String> validateTarget(String rawOutput, List<String> validTargets) {
        return validateTarget(rawOutput, validTargets, validTargets);
    }

    static Optional<String> validateTarget(String rawOutput, List<String> validTargets, List<String> roster) {
        if (rawOutput == null || rawOutput.isBlank() || validTargets == null || validTargets.isEmpty()) {
            return Optional.empty();
        }
        String cleaned = rawOutput.trim()
                .replaceAll("^[\"'`\\[\\(]+|[\"'`\\]\\)\\.,!\\?]+$", "")
                .trim();
        for (String candidate : validTargets) {
            if (cleaned.equals(candidate)) {
                return Optional.of(candidate);
            }
        }
        // 문장 안에 유효 후보가 정확히 1명만 등장한 경우에만 허용 (2명 이상이면 모호하므로 차단)
        String target = ClaimTracker.mentioned(cleaned, roster);
        return validTargets.contains(target) ? Optional.of(target) : Optional.empty();
    }

    /**
     * Post-Harness: 토론 채팅 가드레일.
     * 빈 문자열, 메타/프롬프트 노출, 마피아 자폭, 직전 발언 단순 반복을 차단한다.
     */
    static Optional<String> validateChat(String rawOutput, BotMemory.Snapshot snapshot) {
        if (rawOutput == null || rawOutput.isBlank()) return Optional.empty();
        String cleaned = rawOutput.replace('\r', ' ')
                .replace('\n', ' ')
                .replace('|', ' ')
                .replaceAll("\\s+", " ")
                .trim()
                .replaceAll("^[\"'`]+|[\"'`]+$", "")
                .trim();
        if (cleaned.length() < 2) return Optional.empty();
        if (cleaned.length() > MAX_CHAT_LENGTH) {
            cleaned = cleaned.substring(0, MAX_CHAT_LENGTH).trim();
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        for (String forbidden : META_FORBIDDEN_WORDS) {
            if (lower.contains(forbidden)) return Optional.empty();
        }
        if ("MAFIA".equals(snapshot.role())) {
            for (String phrase : MAFIA_SELF_REVEAL_PHRASES) {
                if (cleaned.contains(phrase)) return Optional.empty();
            }
        }
        if (!snapshot.lastMyChat().isEmpty() && cleaned.equals(snapshot.lastMyChat())) {
            return Optional.empty();
        }
        if (!snapshot.recentChats().isEmpty()) {
            String lastLine = snapshot.recentChats().get(snapshot.recentChats().size() - 1);
            int sep = lastLine.indexOf("]: ");
            String lastContent = sep >= 0 ? lastLine.substring(sep + 3).trim() : lastLine;
            if (cleaned.equals(lastContent)) return Optional.empty();
        }
        return Optional.of(cleaned);
    }
}
