package com.mafia.client.bot;

import java.util.*;
import java.util.regex.Pattern;

/** 공개 발언의 명시적인 주장과 과거 공개 투표만 기록한다. */
final class ClaimTracker {
    private final Map<String,String> roles = new LinkedHashMap<>();
    private final Map<String,String> promises = new HashMap<>();
    private final Map<String,String> checks = new HashMap<>();
    private final Map<String,String> conflicts = new LinkedHashMap<>();
    private final Deque<String> log = new ArrayDeque<>();
    private final Map<Integer,String> ownReports = new TreeMap<>();

    static boolean mentions(String text, String name) {
        if (name.isBlank()) return false;
        if (name.matches("[0-9]+-[0-9]+")) {
            String number = name.substring(name.indexOf('-') + 1);
            if (Pattern.compile("(?<![0-9-])" + number + "번(?!째)").matcher(text).find()) return true;
        }
        return Pattern.compile("(?<![\\p{L}\\p{N}_-])" + Pattern.quote(name)
                + "(?![a-zA-Z0-9_-])").matcher(text).find();
    }

    static String mentioned(String text, Collection<String> names) {
        return names.stream().filter(n -> mentions(text, n))
                .max(Comparator.comparingInt(String::length)).orElse("");
    }

    static String roleClaim(String text) {
        String t = text.replace(" ", "");
        for (String role : List.of("경찰", "의사", "시민")) {
            if (t.matches(".*(나|난|나는|내가|전|저는|제가|저)(진짜)?" + role
                    + "(임|이야|인데|입니다|이에요|맞아|이다|야|이고|이었어|$|[.,!]).*")) return role;
        }
        return "";
    }

    static boolean accusation(String text) {
        if (text.matches(".*(누구|누가|어디|어느|어떻게).*(찍|의심|수상|마피아).*")
                || text.contains("의심 안") || text.contains("마피아 아니")) return false;
        return text.matches(".*(수상|의심|마피아같|마피아 같|마피아지|마피아야|찍을게|찍자|몰자|이상한데|범인).*");
    }

    private void remember(String line) {
        if (log.size() == 18) log.removeFirst();
        log.addLast(line);
    }

    void observe(int day, String sender, String text, List<String> alive, SuspicionTracker opinions) {
        if (sender.equals("???")) return;
        String role = roleClaim(text);
        if (!role.isBlank()) {
            String old = roles.put(sender, role);
            if (old != null && !old.equals(role)) {
                conflicts.put(sender, old + "이라더니 지금은 " + role);
                opinions.adjust(sender, 25, "직업 주장 변경");
            }
            if (!role.equals(old)) remember(day + "일 " + sender + " " + role + " 주장");
        }
        String target = mentioned(text, alive.stream().filter(n -> !n.equals(sender)).toList());
        if (target.isEmpty()) return;
        if (text.matches(".*(찍을게|찍는다|찍겠|한테 투표할|찍을 거|찍자).*"))
            promises.put(day + ":" + sender, target);
        if (roles.containsKey(sender) && text.matches(".*(조사했|조사함|보호했|힐했).*")
                && !text.contains("설마") && !text.contains("?") && !text.contains("그제")) {
            String old = checks.putIfAbsent(day + ":" + sender, target);
            if (old != null && !old.equals(target)) {
                conflicts.put(sender, "같은 날 능력 대상이 " + old + "에서 " + target + "로 바뀜");
                opinions.adjust(sender, 25, "능력 대상 변경");
            }
            remember(day + "일 " + sender + " 주장 대상 " + target);
        }
    }

    void vote(int day, String voter, String target, SuspicionTracker opinions) {
        String promised = promises.get(day + ":" + voter);
        remember(day + "일 " + voter + " 공개표 " + (target.isBlank() ? "기권" : target));
        if (promised != null && !promised.equals(target)) {
            conflicts.put(voter, promised + " 찍는다더니 " + (target.isEmpty() ? "기권" : target + " 투표"));
            opinions.adjust(voter, 15, "예고와 다른 공개 투표");
        } else if (promised != null) opinions.adjust(voter, -5, "투표 예고와 일치");
    }

    String role(String who) { return roles.getOrDefault(who, ""); }
    String conflict(String who) { return conflicts.getOrDefault(who, ""); }
    void report(int day, String text) { ownReports.putIfAbsent(day, text); }
    String report(int day) { return ownReports.getOrDefault(day, ""); }
    String summary() { return "공개 주장 " + roles + " / 기록 " + log + " / 내 공개 내역 " + ownReports; }
}
