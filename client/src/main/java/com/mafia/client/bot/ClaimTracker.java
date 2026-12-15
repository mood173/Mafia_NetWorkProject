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

    /** 이름과 뒤에 붙은 조사를 한 기호로 바꾼다. 대상만 다른 같은 문장을 찾을 때 쓴다. */
    static String maskNames(String text, Collection<String> roster) {
        return WORD.matcher(text).replaceAll(m -> references(m.group(), roster).isEmpty()
                ? java.util.regex.Matcher.quoteReplacement(m.group()) : "〈P〉");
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
                    + "(임|이야|인데|입니다|이에요|맞아|이다|야|이고|고|이었어|$|[.,!]).*")) return role;
        }
        return "";
    }

    // 공개 발언은 검증되지 않은 주장이다. 개인 조사 결과는 SuspicionTracker에서만 확정한다.
    record Report(int day,String speaker,String target,boolean guilty) {}
    private final Map<String,Report> reports=new LinkedHashMap<>();
    private final Map<String,String> subject=new HashMap<>();
    private final Map<String,Integer> seen=new HashMap<>();
    private int sequence;

    /** resultDay는 발언이 가리키는 결과의 공개일이다. 지난 밤 얘기는 그날 기록과만 비교한다. */
    Report readReport(BotMemory.Snapshot s,String speaker,String text,String target,SuspicionTracker opinions,int weight,int resultDay) {
        sequence++;
        if (speaker.equals("???") || s.isMasquerade()) return null;
        String key=s.day()+":"+speaker;
        String t=text.replace(" ","");
        if (!target.isEmpty()) {
            subject.put(key,target);
            seen.put(key,sequence);
        } else if (t.matches("^(너가|네가|니가|넌|너는|너야).*") && references(text,s.roster()).isEmpty()
                && sequence-seen.getOrDefault(key,-100)<=4) target=subject.getOrDefault(key,"");
        if (target.isEmpty() || target.equals(speaker) || !s.alive().contains(target)
                || t.contains("?") || t.matches(".*(아닌가|같아|라면|라고해도|라고했잖|라고했는데).*")) return null;
        boolean clear=t.matches(".*(마피아가?아니|마피아가?아님|비마피아|무혐의|시민으로나왔).*");
        boolean guilty=!clear && t.matches(".*(마피아야|마피아라고|마피아임|마피아로나왔|경크).*");
        if (!clear && !guilty) return null;
        key=resultDay+":"+speaker;
        Report prior=reports.get(key);
        if (!t.contains("조사") && !t.contains("경크") && !t.contains("나왔")
                && !clear && !"경찰".equals(role(speaker)) && (prior==null || !prior.target().equals(target))) return null;
        var claim=new Report(resultDay,speaker,target,guilty);
        if (claim.equals(prior)) return claim;
        if (prior!=null && (!prior.target().equals(target) || prior.guilty()!=guilty)) {
            conflicts.put(speaker,resultDay==s.day() ? "오늘 조사 주장이 달라짐" : "전에 말한 조사 결과가 달라짐");
            opinions.adjust(speaker,22,"조사 주장 번복");
        }
        reports.put(key,claim);
        remember(key+" → "+target+(guilty?" 마피아 주장":" 비마피아 주장"));
        if (!target.equals(s.name()) && !opinions.guilty(speaker) && conflict(speaker).isEmpty())
            opinions.adjust(target,guilty?weight:-weight/2,speaker+" 공개 주장 (미검증)");
        return claim;
    }

    static boolean accusation(String text) {
        if (text.matches(".*(누구|누가|어디|어느|어떻게).*(찍|의심|수상|마피아).*")
                || text.matches(".*의심\\s*(가는|되는|하는|할)\\s*(만한\\s*)?사람.*(\\?|꼽아|말해|골라).*")
                || text.contains("의심 안") || text.replace(" ","").matches(".*(마피아가?아니|마피아가?아님|비마피아).*")) return false;
        return text.matches(".*(수상|의심|마피아같|마피아 같|마피아지|마피아야|마피아라고|마피아로 나왔|찍을게|찍자|몰자|이상한데|범인).*");
    }

    private void remember(String line) {
        if (log.size() == 18) log.removeFirst();
        log.addLast(line);
    }

    void observe(int day, String sender, String text, String target, SuspicionTracker opinions, int resultDay) {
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
        if (roles.containsKey(sender) && text.matches(".*(조사했|조사함).*")
                && !text.contains("설마") && !text.contains("?") && !text.contains("그제")) {
            String old = checks.putIfAbsent(resultDay + ":" + sender, target);
            if (old != null && !old.equals(target)) {
                conflicts.put(sender, "같은 밤 능력 대상이 " + old + "에서 " + target + "로 바뀜");
                opinions.adjust(sender, 25, "능력 대상 변경");
            }
            remember(resultDay + "일 " + sender + " 주장 대상 " + target);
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

    void healConflict(String who,String reason) { conflicts.put(who,reason); }
    String role(String who) { return roles.getOrDefault(who, ""); }
    String conflict(String who) { return conflicts.getOrDefault(who, ""); }
    void report(int day, String text) { ownReports.putIfAbsent(day, text); }
    String report(int day) { return ownReports.getOrDefault(day, ""); }
    /** 내가 마피아가 아니라고 공개한 사람. 사칭으로 지어낸 결과도 포함해 뒤의 말과 어긋나지 않게 한다. */
    boolean vouched(String who) {
        return ownReports.values().stream().anyMatch(r -> r.contains(who + " 조사했는데 마피아 아니"));
    }
    String summary() { return "공개 주장 " + roles + " / 기록 " + log + " / 내 공개 내역 " + ownReports; }
}
