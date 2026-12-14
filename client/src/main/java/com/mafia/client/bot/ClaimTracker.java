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

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}_-]+");
    private static final Pattern SUFFIX = Pattern.compile(
            "(?:님|씨|이)?(?:은|는|이|가|을|를|의|도|만|랑|과|와|아|야|한테|에게|한테서|에게서|으로|로|"
            + "부터|까지|처럼|보다|말고|하고|보고|이라도|라도|인데|이야|인가|이지|맞지|입니다|이다|라고|이라고|네)?(?:도|는|만)?");

    // 한 단어 안에서만 긴 이름을 우선한다. 서로 다른 단어의 이름은 발언 순서대로 보존한다.
    static List<String> references(String text, Collection<String> roster) {
        List<String> result = new ArrayList<>();
        var words = WORD.matcher(text);
        while (words.find()) {
            String word = words.group();
            String best = "";
            for (String name : roster) {
                if (name.length() > best.length() && word.startsWith(name)) best = name;
            }
            if (!best.isEmpty() && SUFFIX.matcher(word.substring(best.length())).matches()) {
                result.add(best);
            } else if (word.matches("[0-9]+번.*") && SUFFIX.matcher(word.substring(word.indexOf('번') + 1)).matches()) {
                String number = word.substring(0, word.indexOf('번'));
                for (String name : roster) {
                    if (name.matches("[0-9]+-" + number)) result.add(name);
                }
            }
        }
        return result;
    }

    static boolean mentions(String text, String name) {
        return !references(text, List.of(name)).isEmpty();
    }

    static String mentioned(String text, Collection<String> names) {
        List<String> refs = references(text, names);
        return !refs.isEmpty() && refs.stream().allMatch(refs.get(0)::equals) ? refs.get(0) : "";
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

    void observe(int day, String sender, String text, String target, SuspicionTracker opinions) {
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
        if (target.isEmpty() || target.equals(sender)) return;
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
