package com.mafia.client.bot;

import java.util.*;
import java.util.regex.Pattern;

/**
 * 공개된 본인 보호 주장만 다룬다. 서버의 실제 보호 결과와는 별개다.
 * 기록은 보호 결과가 공개된 아침의 날짜를 키로 쓴다. N번째 밤의 결과는 낮 시작 규칙에서는 N+1일, 아니면 N일 아침에 나온다.
 */
final class HealClaims {
    private record Key(int day,String actor) {}
    /** night: 발언자가 언급한 N번째 밤, dayNumber: 언급한 N일차. 둘 다 0이면 말한 날 아침에 공개된 밤(어젯밤)이다. */
    record Claim(String target,int night,int dayNumber) {}
    private final Map<Key,String> targets=new LinkedHashMap<>();
    private final Set<Key> changed=new HashSet<>();
    private final Set<Key> repeated=new HashSet<>();
    private static final Pattern DONE=Pattern.compile(
            "(?:보호|힐|치료|방어|세이브)(?:를)?\\s*(?:했|함|한\\s*거|$)|살렸|지켰|구했|능력(?:을)?\\s*사용했");
    private static final Pattern SELF=Pattern.compile(
            "(?:자힐|셀프힐|자가치료)(?:을|를)?(?:했|함|이야|임|한거|$)|"
            +"(?:나자신|내자신|제자신|나|저|자기자신|스스로)(?:을|를|에게|한테)?(?:"+DONE+"|지키는게.{0,12}판단했)");
    private static final Pattern SENTENCE=Pattern.compile("[^.!?？。…\\n]+[.!?？。…\\n]*");
    /** "첫날엔 나를 지켰고 어제는 3 살렸어"처럼 과거형 연결어미로 이어진 절은 밤이 다를 수 있다. */
    private static final Pattern CLAUSE=Pattern.compile("(?<=(?:았|었|했|렸|켰|웠)고|는데|지만)\\s+");
    private static final Pattern FIRST_NIGHT=Pattern.compile("첫\\s*날|첫\\s*밤|첫\\s*번째\\s*밤");
    private static final Pattern NTH_NIGHT=Pattern.compile("(?<!\\d)(\\d{1,2})\\s*번째\\s*밤");
    private static final Pattern NTH_DAY=Pattern.compile("(?<!\\d)(\\d{1,2})\\s*일\\s*차");
    /** 인용, 전언, 부정. */
    private static final String HEARSAY=".*(그제|이틀전|첫날이라더|했다면서|했다던|했다는|했다고하|했다고했|했잖아라고|했대|했냐|안했|못했|아니라면).*";
    /** 가정, 추측, 후회. */
    private static final String GUESS=".*(수도|어야|았으면|었으면|였으면|했을|렸을|켰을|했겠|렸겠|켰겠|것같|거같|듯).*";
    /** 다른 사람이 나를 살렸다는 감사 표현, 말로 편을 들었다는 표현. "의사가 나야"는 제외하지 않는다. */
    private static final Pattern OTHERS=Pattern.compile(
            "의사(?:가|님이|께서)(?!\\s*(?:나|저)\\s*(?:야|예요|에요|임|다|고|라|인))|누군가|덕분|덕에|고마|감사|말로|변호|편\\s*(?:을\\s*)?들|쉴드|실드");

    /** 한 발언에서 발언자 본인의 보호 주장을 문장·절 단위로 찾는다. 질문인 문장만 건너뛴다. */
    static List<Claim> claims(String actor,String line,Collection<String> roster) {
        if (actor.equals("???")) return List.of();
        var result=new ArrayList<Claim>();
        var sentences=SENTENCE.matcher(line);
        while (sentences.find()) {
            String sentence=sentences.group().strip();
            if (sentence.contains("?") || sentence.contains("？")) continue;
            for (String clause:CLAUSE.split(sentence)) {
                String target=clauseTarget(actor,clause,roster);
                if (target.isEmpty()) continue;
                result.add(claim(target,clause));
            }
        }
        return result;
    }

    private static Claim claim(String target,String clause) {
        var nth=NTH_NIGHT.matcher(clause);
        var day=NTH_DAY.matcher(clause);
        int night=nth.find() ? Integer.parseInt(nth.group(1)) : FIRST_NIGHT.matcher(clause).find() ? 1 : 0;
        int dayNumber=night==0 && day.find() ? Integer.parseInt(day.group(1)) : 0;
        return new Claim(target,night,dayNumber);
    }

    /** 조사 주장이 가리키는 밤의 공개일. 밤을 밝히지 않았거나 아직 오지 않은 밤이면 오늘이다. */
    static int resultDay(String line,int today,boolean dayFirst) {
        int day=revealDay(claim("",line),today,dayFirst);
        return day==0 ? today : day;
    }

    /** 지난 결과를 다시 말할 때 어느 밤인지 밝힌다. 듣는 쪽이 오늘 결과를 바꾼 것으로 오해하지 않는다. */
    static String restate(String report,int day,boolean dayFirst) {
        int night=day-(dayFirst?1:0);
        String when=(night<=1 ? "첫날 밤엔 " : night+"번째 밤엔 ");
        return report.contains("어젯밤엔 ") ? report.replace("어젯밤엔 ",when) : report.replace("나 경찰인데 ","나 경찰인데 "+when);
    }

    /** 발언 속 첫 보호 주장의 대상. 없으면 빈 문자열. */
    static String target(String actor,String line,Collection<String> roster) {
        var found=claims(actor,line,roster);
        return found.isEmpty() ? "" : found.get(0).target();
    }

    private static String clauseTarget(String actor,String sentence,Collection<String> roster) {
        String compact=sentence.replaceAll("\\s+","");
        if (compact.matches(HEARSAY) || compact.matches(GUESS) || OTHERS.matcher(sentence).find()) return "";
        // 다른 사람의 행동을 인용하거나 자힐의 뜻을 설명하는 문장 제외.
        for (String n:roster) {
            if (!n.equals(actor) && Pattern.compile("(?<![\\p{L}\\p{N}_-])"+Pattern.quote(n)
                    +"(?:님)?(?:이|가|은|는)(?!게|라고)").matcher(sentence).find()) return "";
        }
        String found="";
        for (String n:roster) {
            var pattern=Pattern.compile("(?<![\\p{L}\\p{N}_-])"+Pattern.quote(n)
                    +"(?:님)?\\s*(?:을|를|에게|한테)?\\s*(?:"+DONE+")");
            if (!pattern.matcher(sentence).find()) continue;
            if (!found.isEmpty()) return "";
            found=n;
        }
        if (!found.isEmpty()) return found;
        return SELF.matcher(compact).find()?actor:"";
    }

    /** 언급한 밤을 결과가 공개된 날로 바꾼다. 아직 오지 않은 날이면 0. */
    static int revealDay(Claim claim,int today,boolean dayFirst) {
        int day;
        if (claim.night()>0) day=claim.night()+(dayFirst?1:0);
        else if (claim.dayNumber()>0) {
            // N일차 밤의 결과는 N+1일 아침에 나온다. 그 밤이 아직 오지 않았다면 N일 아침에 공개된 밤을 뜻한다.
            day=claim.dayNumber()+1;
            if (day>today) day=claim.dayNumber();
        } else day=today;
        return day>=1 && day<=today ? day : 0;
    }

    static String report(String actor,String target) {
        return actor.equals(target) ? "나 의사야. 어젯밤엔 자힐했어" : "나 의사야. 어젯밤엔 "+target+" 보호했어";
    }

    String observe(BotMemory.Snapshot s,String actor,String text,boolean dayFirst,boolean limit,SuspicionTracker opinions) {
        String first="";
        for (var claim:claims(actor,text,s.roster())) {
            int day=revealDay(claim,s.day(),dayFirst);
            if (day==0) continue;
            record(day,actor,claim.target(),limit,opinions);
            if (first.isEmpty()) first=claim.target();
        }
        return first;
    }

    private void record(int day,String actor,String target,boolean limit,SuspicionTracker opinions) {
        Key key=new Key(day,actor);
        String previous=targets.putIfAbsent(key,target);
        if (previous!=null && !previous.equals(target) && changed.add(key))
            opinions.adjust(actor,25,"같은 밤 보호 대상 변경");
        if (!limit) return;
        // 이전 밤이 나중에 언급되어도 연속한 두 밤을 비교한다. 위반은 뒤쪽 밤에 기록한다.
        for (int later:new int[]{day,day+1}) {
            Key k=new Key(later,actor);
            String now=targets.get(k);
            if (now!=null && now.equals(targets.get(new Key(later-1,actor))) && repeated.add(k))
                opinions.adjust(actor,25,"연속 보호 제한과 충돌");
        }
    }

    boolean repeated(int day,String actor) { return repeated.contains(new Key(day,actor)); }
    boolean changed(int day,String actor) { return changed.contains(new Key(day,actor)); }
    /** 어느 밤이든 이 사람의 보호 대상 번복이 기록됐는가. 어제 일어난 번복도 오늘 지적할 수 있다. */
    boolean changed(String actor) { return changed.stream().anyMatch(k -> k.actor().equals(actor)); }
    boolean repeated(String actor) { return repeated.stream().anyMatch(k -> k.actor().equals(actor)); }
    String get(int day,String actor) { return targets.getOrDefault(new Key(day,actor),""); }

    String summary() {
        var rows=new ArrayList<String>();
        targets.forEach((key,target)->rows.add(key.day()+"일 "+key.actor()+" → "+target
                +(key.actor().equals(target)?" (자힐)":" (타인 보호)")
                +(changed.contains(key)?" 보호 대상 번복":"")
                +(repeated.contains(key)?" 연속 보호 제한 위반":"")));
        return rows.toString();
    }
}
