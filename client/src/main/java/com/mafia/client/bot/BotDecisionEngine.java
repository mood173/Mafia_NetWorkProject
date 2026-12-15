package com.mafia.client.bot;

import java.util.*;
import static com.mafia.client.bot.SpeechIntent.*;
import static com.mafia.client.bot.ClaimTracker.*;

/** 한 봇에 하나. 소켓 수신 스레드에서 계획을 세우고 확정된 발언만 투표에 반영한다. */
final class BotDecisionEngine {
    record Plan(SpeechIntent intent, String target, int score, String line, String context) {
        boolean claim() { return intent == CLAIM_ROLE || intent == FAKE_CLAIM; }
        boolean commitsVote() { return intent == ACCUSE || intent == PERSUADE || intent == COUNTER_ATTACK; }
    }

    final SuspicionTracker opinions = new SuspicionTracker();
    final ClaimTracker claims = new ClaimTracker();
    final BotPersonality persona;
    private final Random random;
    private final Map<String,Integer> talkCounts = new HashMap<>();
    private final Map<Integer,String> investigations = new HashMap<>();
    private final Map<Integer,String> heals = new HashMap<>();
    private final Set<String> recentLines = new LinkedHashSet<>(); // 오늘 내가 한 말 그대로
    private final SaidLines said = new SaidLines(); // 이번 판에서 누구든 한 말의 틀
    private List<String> roster = List.of();
    private boolean fact; // 초안이 결과나 기록을 전하면 틀이 같아도 말한다
    private String sender = "", text = "", promised = "", focus = "", lastTarget = "";
    private String previousNight = "", yesterday = "", lastVote = "";
    private int pressure, lastDay = -1;
    private String lastAccuser = "";
    private String topic = "";
    private String strongestOtherClaim = "";
    private int consecutiveQuestions;
    private long pressureAt;
    private com.mafia.common.model.MatchRules rules = com.mafia.common.model.MatchRules.CLASSIC;
    private record Question(String asker, String body) {}
    private final Deque<Question> questions = new ArrayDeque<>();
    private final Deque<String> summaries = new ArrayDeque<>();
    private final Map<String,Integer> threats = new HashMap<>();
    private final Map<String,Integer> lastArgument = new HashMap<>();
    private String reconsidered = "";
    private boolean concreteDefense, impossibleReport;
    private String defended = "";
    private final Map<Integer,String> fakeTargets = new HashMap<>();
    private final Map<Integer,String> fakeReports = new HashMap<>();
    final HealClaims publicHeals = new HealClaims();
    private final Deque<String> arguments = new ArrayDeque<>();
    private String lastAttack = "";
    private String lastDeath = "";
    private boolean changedVote;
    private ClaimTracker.Report discussion;
    private int distance;
    private final Set<ClaimTracker.Report> addressed=new HashSet<>();
    private final Deque<String> reflections=new ArrayDeque<>();
    private String leaning="";

    /** 오늘 이미 공개한 조사·보호 결과는 직접 대상을 물을 때만 다시 쓰게 한다. 경찰과 사칭도 같다. */
    String modelReport(BotMemory.Snapshot s) {
        if (!claims.report(s.day()).isEmpty()
                && !(topic.equals(s.name()) && text.matches(".*(누구|누굴|대상|다시|어디).*"))) return "";
        return allowedReport(s);
    }

    String allowedReport(BotMemory.Snapshot s) {
        return report(s,actualRole(s),preferredVote(s).orElseGet(() -> candidates(s).stream().findFirst().orElse("")));
    }

    void rememberChoice(BotMemory.Snapshot s,LlmBotStrategy.Choice choice) {
        if (!choice.source().equals("MODEL")) return;
        if (!choice.vote().isEmpty() && !opinions.cleared(choice.vote())) leaning=choice.vote();
        if (!choice.note().isEmpty() && supportedClaim(s,choice.note(),choice.plan().target())) {
            reflections.addLast(s.day()+"일 "+choice.note());
            while (reflections.size()>memoryDays()*2) reflections.removeFirst();
        }
    }

    boolean consistent(BotMemory.Snapshot s,LlmBotStrategy.Choice choice) {
        if (choice.source().equals("MODEL") && !choice.plan().claim() && said.has(choice.plan().line(),s.roster())) return false;
        if (choice.source().equals("MODEL") && !supportedClaim(s,choice.plan().line(),choice.plan().target())) return false;
        String vote=choice.vote();
        if (!vote.isEmpty() && s.alive().stream().anyMatch(opinions::guilty) && !opinions.guilty(vote)) return false;
        return vote.isEmpty() || (!opinions.cleared(vote) &&
                (opinions.guilty(vote) || promised.isEmpty() || vote.equals(promised)
                        || vote.equals(reconsidered) || opinions.cleared(promised)));
    }

    boolean beforeFirstNight(BotMemory.Snapshot s) { return rules.dayFirst() && s.day()==1; }
    private int memoryDays() { return switch(rules.difficulty()){case 0 -> 1; case 2 -> 5; default -> 3;}; }

    Optional<String> newVote(BotMemory.Snapshot s) {
        if (!rules.revote() || changedVote || lastVote.isEmpty() || !s.alive().contains(lastVote)
                || opinions.guilty(lastVote) || s.remainingSeconds()<=5) return Optional.empty();
        int margin=switch(rules.difficulty()){case 0 -> 30; case 2 -> 10; default -> 17;};
        return candidates(s).stream().filter(p -> !p.equals(lastVote) && !opinions.cleared(p))
                .filter(p -> opinions.guilty(p) || (!claims.conflict(p).isEmpty()
                        || opinions.score(p)>=60) && opinions.score(p)>=opinions.score(lastVote)+margin)
                .findFirst();
    }

    void changedTo(String target) {
        changedVote=true;
        summaries.addLast(lastVote+" → "+target+" ("+opinions.reason(target)+")");
        lastVote=target;
    }

    private String argumentKey(String line, String target) {
        String topic = line.matches(".*(누구|누가|어디|어느|누굴).*(의심|수상|찍|투표|마피아).*") ? "용의자"
                : line.matches(".*(보류|근거가 부족|아직 고민|확신이 없).*") ? "판단보류"
                : line.matches(".*경찰.*(공개|나오|밝).*") ? "경찰공개"
                : line.matches(".*(어떻게 생각|생각 그대로|의견이 궁금).*") ? "의견"
                : "";
        return topic.isEmpty() ? "" : topic+"/"+(topic.equals("판단보류") ? "" : target);
    }
    private boolean changeAttack;
    void attacked(String target) { lastAttack = target; }

    void configure(com.mafia.common.model.MatchRules value) { rules=value; }

    private String argument(SpeechIntent intent, String target) {
        return intent + "/" + target + "/" + opinions.reason(target);
    }

    boolean wantsTime(String sign, int remaining) {
        if (sign.equals("+")) return remaining<40 || !questions.isEmpty() || pressureNow()>0;
        return remaining>20 && questions.isEmpty() && (pressureNow()==0 || persona==BotPersonality.BOLD);
    }

    String defend(BotMemory.Snapshot s) {
        roster = s.roster();
        String role = actualRole(s);
        String suspect = preferredVote(s).orElse(lastAccuser);
        if (suspect.isBlank() || !s.alive().contains(suspect))
            suspect = candidates(s).stream().findFirst().orElse("");
        String evidence = report(s,role,suspect);
        if (!evidence.isEmpty()) {
            claims.report(s.day(),evidence);
            return evidence + pickAny(". 내가 낮에 한 말이랑 대조해 봐", ". 한 번만 더 결과 낼 기회를 줘");
        }
        if (!role.equals("시민"))
            return "나 " + role + "이야. 다음 밤까지 살려 줘. 내일 결과 말할게";
        if (!s.isMasquerade() && !lastAccuser.isBlank() && s.alive().contains(lastAccuser))
            return lastAccuser + " 말만 듣고 나 찍는 거야? 내가 한 말 중 뭐가 모순인지 봐 줘";
        if (!promised.isBlank() && s.alive().contains(promised) && !opinions.cleared(promised))
            return "나 시민이야. 낮에 " + promised + " 지목한 이유부터 다시 생각해 줘";
        if (s.alive().size()==3) return "나 시민이야. 지금 나 보내면 마피아가 이겨. 한 번만 다시 생각해 줘";
        return pickAny("나 시민이야. 지금 한 명 잘못 보내면 더 불리해져", "내 말 중에 뭐가 앞뒤가 안 맞았어? 한 번 더 기회 줘");
    }

    private boolean supportedClaim(BotMemory.Snapshot s,String line,String target) {
        String body=line.replace(" ","");
        if (body.matches(".*(자힐|자기자신|본인보호|스스로보호).*(말이돼|말이되|말이안|불가능|할수없|못하|무슨소리|금지|안되|안돼).*")) return false;
        if (!body.matches(".*(번복|말을?바[꿔꿨꾸]|말이바뀌|말이바뀌었|말이바뀐|주장이?.{0,6}바뀌|주장이?.{0,6}바뀐|말이달라|말이다르).*")) return true;
        var names=references(line,s.roster()).stream().distinct().toList();
        String who=names.isEmpty()?target:names.get(0);
        if (who.isBlank()) return false;
        if (body.matches(".*(힐|보호|지켰|살렸).*")) return publicHeals.changed(who);
        return !claims.conflict(who).isBlank();
    }

    private int resultDay(BotMemory.Snapshot s,String line) { return HealClaims.resultDay(line,s.day(),rules.dayFirst()); }

    private String observeHeal(BotMemory.Snapshot s,String who,String line) {
        String heal=publicHeals.observe(s,who,line,rules.dayFirst(),rules.limitHeal(),opinions);
        if (publicHeals.changed(who)) claims.healConflict(who,"같은 밤 보호 대상이 바뀜");
        else if (publicHeals.repeated(who)) claims.healConflict(who,"연속 보호 금지인데 두 밤 같은 대상을 보호했다고 함");
        return heal;
    }

    void hearDefense(BotMemory.Snapshot s,String who,String line) {
        defended=who;
        said.add(line,s.roster());
        String target = mentioned(line,s.roster());
        claims.observe(s.day(),who,line,target,opinions,resultDay(s,line));
        String heal=observeHeal(s,who,line);
        if (!heal.isBlank()) target=heal;
        impossibleReport |= publicHeals.repeated(who);
        // 여러 줄로 변론해도 앞에서 제시한 근거와 모순을 유지한다.
        boolean report = !heal.isBlank() || (line.matches(".*(조사했|조사함).*") && !line.contains("?"));
        String role = claims.role(who);
        if (report && (role.equals("경찰") || role.equals("의사"))) {
            impossibleReport |= (rules.dayFirst() && s.day()==1)
                    || (role.equals("경찰") && target.equals(who));
            // 셋이 남았는데 경찰을 자처하며 나 이외의 마지막 한 명까지 무혐의라면
            // 그 주장은 시민 팀인 나를 마피아로 지목한 것과 같다.
            if (role.equals("경찰") && s.alive().size()==3 && s.alive().contains(target)
                    && !target.equals(s.name()) && line.contains("마피아 아니")) impossibleReport=true;
            concreteDefense |= !target.isBlank() && !target.equals(who);
        }
    }

    Optional<Boolean> forcedVerdict(BotMemory.Snapshot s,String who) {
        if (who.equals(s.name()) || !s.alive().contains(who)) return Optional.of(false);
        if (opinions.known(who)) return Optional.of(opinions.guilty(who));
        if (s.role().equals("MAFIA")) return Optional.of(true); // 6인 규칙에서 다른 후보는 모두 시민 팀
        if (s.alive().stream().anyMatch(opinions::guilty)) return Optional.of(false);
        // 내 직업과 조사 결과를 제외한 유일한 미확인 생존자만 남았다.
        if (s.alive().stream().filter(p -> !p.equals(s.name()) && !p.equals(who))
                .allMatch(opinions::cleared)) return Optional.of(true);
        String role = claims.role(who);
        if (!role.isEmpty() && !role.equals("시민") && role.equals(actualRole(s))) return Optional.of(true);
        if (defended.equals(who) && impossibleReport) return Optional.of(true);
        return Optional.empty();
    }

    boolean convict(BotMemory.Snapshot s,String who) {
        var forced=forcedVerdict(s,who);
        if (forced.isPresent()) return forced.get();
        int score=opinions.score(who)+(who.equals(lastVote)?17:0);
        if (!claims.conflict(who).isEmpty()) score+=10+10*rules.difficulty();
        else if (defended.equals(who) && concreteDefense) score-=rules.difficulty()==2 ? 13 : 20;
        else if (!defended.equals(who)) score+=5;
        // 세 명일 때는 무산 후 야간 패배 위험도 반영하되 신뢰할 만한 변론은 재평가한다.
        if (s.alive().size()==3) score+=13;
        int noise=switch(rules.difficulty()){case 0 -> 10; case 2 -> 1; default -> 3;};
        return score >= 53-persona.skepticism/2 + random.nextInt(2*noise+1)-noise;
    }

    BotDecisionEngine(Random random, BotPersonality persona) {
        this.random = random;
        this.persona = persona;
    }

    void investigate(int day, String who, boolean mafia) {
        opinions.verify(who, mafia);
        investigations.put(day, who + " 조사했는데 " + (mafia ? "마피아로 나왔어" : "마피아 아니었어"));
    }

    void hint(String message) {
        int at = message.indexOf("목격: ");
        int end = message.indexOf("님은 마피아가 아닙니다");
        if (at >= 0 && end > at + 4) opinions.verify(message.substring(at + 4, end), false);
    }

    void protect(int day, String player) { heals.put(day, player); }
    void night(String deaths) {
        lastDeath = deaths;
        previousNight = deaths.isBlank() ? "어젯밤 사망자 없음" : "어젯밤 사망 " + deaths;
        changeAttack = deaths.isBlank() && !lastAttack.isBlank() && random.nextInt(4)!=0;
    }
    void voteResult(String who, String tally) {
        yesterday = (who.isEmpty() ? "처형 없음" : who + " 처형") + " / 집계 " + tally;
    }

    void beginDay(int day) {
        if (lastDay == day) return;
        if (lastDay>0) {
            while (summaries.size()>=memoryDays()) summaries.removeFirst();
            summaries.addLast(lastDay+"일 · 내 지목 "+promised+" / 투표 "+lastVote+" / 결과 "+yesterday);
        }
        discussion=null;
        addressed.clear();
        leaning="";
        changedVote=false;
        arguments.clear();
        questions.clear();
        threats.replaceAll((k,v) -> v/2);
        recentLines.clear();
        lastArgument.clear();
        concreteDefense=impossibleReport=false;
        defended=reconsidered=focus="";
        lastDay = day;
        talkCounts.clear();
        pressure = 0;
        consecutiveQuestions = 0;
        lastAccuser = strongestOtherClaim = topic = "";
        promised = sender = text = lastTarget = "";
    }

    void vote(int day, String who, String target) {
        claims.vote(day, who, target, opinions);
    }

    private int pressureNow() {
        return Math.max(0, pressure - (int)((System.nanoTime() - pressureAt) / 9_000_000_000L));
    }

    void hear(BotMemory.Snapshot s, String who, String line) {
        sender = who;
        text = line.replaceFirst("^(@[^ ]+ )「[^」]*」 *", "$1").replace(" ...라고 가면이 말했다", "");
        topic = mentioned(text, s.roster());
        said.add(text, s.roster());
        consecutiveQuestions = text.contains("?") ? consecutiveQuestions + 1 : 0;
        if (who.equals(s.name())) return;
        distance++;
        var claim=claims.readReport(s,who,text,topic,opinions,Math.max(7,14-persona.skepticism/3),resultDay(s,text));
        if (claim!=null) {
            discussion=claim;
            distance=0;
            topic=claim.target();
        }
        boolean accusedMe = topic.equals(s.name()) && accusation(text);
        if (accusedMe) {
            pressure = pressureNow() + persona.sensitivity;
            pressureAt = System.nanoTime();
        }
        if (topic.equals(s.name()) && text.contains("?") && !accusedMe) {
            questions.removeIf(q -> q.asker().equals(who));
            if (questions.size()>=3) questions.removeFirst();
            questions.addLast(new Question(who,text));
        }
        if (who.equals("???")) return;
        if (accusedMe) threats.merge(who,1,Integer::sum);
        if (persona==BotPersonality.FOLLOWER && !topic.isBlank() && !topic.equals(s.name())
                && accusation(text) && !who.equals(topic) && s.alive().contains(topic))
            opinions.adjust(topic,8,"다른 참가자의 지목");
        if (persona==BotPersonality.SKEPTIC && !roleClaim(text).isEmpty() && claims.role(who).isEmpty())
            opinions.adjust(who,8,"검증 전 직업 주장");
        if (!roleClaim(text).isEmpty()) strongestOtherClaim = who;
        if (accusedMe) lastAccuser = who;
        talkCounts.merge(who, 1, Integer::sum);
        claims.observe(s.day(), who, text, s.alive().contains(topic) ? topic : "", opinions, resultDay(s, text));
        if (!observeHeal(s,who,text).isEmpty() && claim==null) topic="";
        if (accusedMe && claim==null && !text.contains("왜"))
            opinions.adjust(who, 7 + persona.skepticism / 3, "나를 지목");
        if (text.contains("찍자") && text.length() < 14)
            opinions.adjust(who, 9, "근거 없는 투표 유도");
        if (!claims.role(who).isEmpty() && claims.role(who).equals(actualRole(s))
                && !s.role().equals("CITIZEN") && !s.role().equals("MAFIA"))
            opinions.adjust(who, 30, "내 직업과 충돌");
        if (!promised.isEmpty() && !who.equals(promised) && !claims.conflict(who).isEmpty()
                && !opinions.guilty(promised) && !opinions.cleared(who)
                && opinions.score(who)>opinions.score(promised)+12) reconsidered=who;
        if (!focus.isEmpty() && !who.equals(focus) && topic.equals(focus)
                && (text.contains("무조건 믿") || text.contains("절대 아닐")))
            opinions.adjust(who, 9, "근거 없이 지목 대상을 옹호");
        if (who.equals(focus) && text.length() > 14 && (text.contains("때문") || text.contains("근거")))
            opinions.adjust(who, -8, "지목에 해명");
    }

    private String actualRole(BotMemory.Snapshot s) {
        return switch (s.role().equals("MAFIA") ? s.disguiseRole() : s.role()) {
            case "DOCTOR" -> "의사";
            case "POLICE" -> "경찰";
            default -> "시민";
        };
    }

    private List<String> candidates(BotMemory.Snapshot s) {
        List<String> players = new ArrayList<>(s.alive());
        players.remove(s.name());
        Collections.shuffle(players, random);
        players.sort(Comparator.comparing(claims::vouched).thenComparing(Comparator.comparingInt(opinions::score).reversed()));
        return players;
    }

    private String context(BotMemory.Snapshot s, BotEmotion emotion) {
        return "난이도 "+rules.difficulty()+" / "+(beforeFirstNight(s)?"아직 한 번도 밤이 없었음":"진행 "+s.day()+"일차")
            +" / 성향 " + persona.label + " / " + persona.style + " / 감정 " + emotion
            + "\n" + previousNight + " / 이전 투표 " + yesterday + " / 내 이전 표 " + lastVote
            + "\n" + claims.summary() + "\n내 판단 " + opinions.summary(s.alive())
            + "\n최근 요약 " + summaries + " / 나를 지목한 횟수 " + threats
            + "\n공개 조사 주장(미검증) "+discussion+" / 내 해석(추측) "+reflections
            + "\n오늘 공개 지목 " + promised+" / 내 투표 의향 "+leaning
            + "\n공개 보호 주장(미검증, 자기 보호 가능) "+publicHeals.summary()
            + "\n첫날 낮 시작 "+rules.dayFirst()+" / 연속 보호 금지 "+rules.limitHeal();
    }

    String context(BotMemory.Snapshot s) { return context(s, BotEmotion.NORMAL); }

    /** 자신이 확인한 결과 > 공개 지목 > 의심도. 의심만으로 확정 정보를 덮지 않는다. */
    Optional<String> preferredVote(BotMemory.Snapshot s) {
        List<String> players = candidates(s);
        for (String p : players) if (opinions.guilty(p)) return Optional.of(p);
        if (players.contains(promised) && !opinions.cleared(promised) && !claims.vouched(promised)) return Optional.of(promised);
        if (players.contains(leaning) && !opinions.cleared(leaning) && !claims.vouched(leaning)) return Optional.of(leaning);
        return players.stream().filter(p -> opinions.score(p) >= 53 && !claims.vouched(p)).findFirst();
    }

    List<String> targets(BotMemory.Snapshot s) {
        List<String> allowed = BotHarness.validTargets(s.name(), s.role(), s.phase(), s.alive());
        if (s.phase() == com.mafia.common.model.Phase.VOTE) {
            // 지목을 바꿀 때는 개인 단서나 실제 대상 이탈을 우선한다.
            var preferred = preferredVote(s);
            if (preferred.isPresent() && (opinions.guilty(preferred.get()) || preferred.get().equals(promised)
                    || preferred.get().equals(leaning))) return List.of(preferred.get());
            var viable = allowed.stream().filter(p -> !opinions.cleared(p)).toList();
            return viable.isEmpty() ? allowed : viable;
        }
        if ("MAFIA".equals(s.role()) && changeAttack && allowed.contains(lastAttack)
                && allowed.size()>1)
            return allowed.stream().filter(n -> !n.equals(lastAttack)).toList();
        if ("DOCTOR".equals(s.role()) && rules.limitHeal())
            allowed = allowed.stream().filter(n -> !n.equals(heals.get(s.day()))).toList();
        if ("POLICE".equals(s.role())) {
            var unknown = allowed.stream().filter(p -> !opinions.known(p)).toList();
            if (!unknown.isEmpty()) return unknown;
        }
        return allowed;
    }

    String fallbackTarget(BotMemory.Snapshot s, List<String> targets) {
        if (targets.isEmpty()) return "";
        List<String> ranked = new ArrayList<>(targets);
        Collections.shuffle(ranked, random);
        if (rules.difficulty()==0 && random.nextBoolean()) return ranked.get(0);
        return ranked.stream().max(Comparator.comparingInt(p -> {
            if (s.phase() == com.mafia.common.model.Phase.VOTE) return opinions.score(p);
            return switch (s.role()) {
                case "MAFIA" -> (claims.role(p).equals("경찰") ? 50 : 0) + talkCounts.getOrDefault(p, 0) + threats.getOrDefault(p,0)*10;
                case "DOCTOR" -> (claims.role(p).equals("경찰") ? 45 : 0)
                        + (p.equals(s.name()) ? 10 : 0) - opinions.score(p) / 2;
                default -> opinions.score(p);
            };
        })).orElseThrow();
    }

    void voted(String who) { lastVote = who; }

    private String report(BotMemory.Snapshot s, String role, String target) {
        String existing = claims.report(s.day());
        if (!existing.isEmpty()) return existing;
        if (beforeFirstNight(s)) return "";
        if ("MAFIA".equals(s.role())) {
            if (role.equals("시민")) return "";
            return fakeReports.computeIfAbsent(s.day(),day -> {
                String past=fakeTargets.get(day-1);
                List<String> valid=s.alive().stream().filter(n -> role.equals("경찰")
                        ? !n.equals(s.name()) : !rules.limitHeal() || !n.equals(past)).toList();
                if (valid.isEmpty()) return "";
                String chosen=valid.contains(target) ? target : valid.get(0);
                if (role.equals("의사") && valid.contains(s.name())) chosen=s.name();
                if (role.equals("경찰") && fakeTargets.containsValue(chosen))
                    chosen=valid.stream().filter(n -> !fakeTargets.containsValue(n)).findFirst().orElse(chosen);
                boolean accuse=role.equals("경찰") && rules.difficulty()==2 && claims.role(chosen).equals("경찰")
                        && !fakeTargets.containsValue(chosen);
                fakeTargets.put(day,chosen);
                if (role.equals("의사")) return HealClaims.report(s.name(),chosen);
                return "나 경찰인데 " + chosen + (accuse ? " 조사했더니 마피아야" : " 조사했는데 마피아 아니었어");
            });
        }
        if (role.equals("경찰") && investigations.containsKey(s.day()))
            return "나 경찰인데 " + investigations.get(s.day());
        if (role.equals("의사") && heals.containsKey(s.day()))
            return HealClaims.report(s.name(),heals.get(s.day()));
        return "";
    }

    Plan plan(BotMemory.Snapshot s, String kind) {
        roster = s.roster();
        fact = false;
        Plan plan = draft(s, kind);
        if (plan.score() <= 0) return plan;
        boolean human = kind.equals("HUMAN");
        boolean direct = !kind.equals("BREAK") && !kind.equals("OPEN") && !sender.equals(s.name()) && topic.equals(s.name());
        if (plan.claim() || fact) {
            if (!recentLines.contains(plan.line())) return plan;
            return human && direct ? withLine(plan, "다시 말하면 " + plan.line()) : silent();
        }
        if (!plan.line().isBlank() && !said.has(plan.line(), roster)) return plan;
        // 이름만 바꾼 같은 말이다. 질문에는 다른 답을, 아니면 다른 화제를 꺼낸다.
        if (direct) {
            boolean accused = plan.intent() == DEFEND;
            String[] pool = accused ? DEFENSES : UNSURE;
            String reply = pick(pool);
            if (reply.isEmpty() && !human) return silent();
            while (reply.isEmpty() || reply.equals(s.lastMyChat())) reply = pickAny(pool);
            return new Plan(accused ? DEFEND : ANSWER, plan.target(), plan.score(), reply, plan.context());
        }
        String idea = freshTopic(s);
        return idea.isEmpty() ? silent()
                : new Plan(QUESTION, mentioned(idea, roster), Math.min(plan.score(), 45), idea, plan.context());
    }

    private static Plan silent() { return new Plan(STAY_SILENT, "", 0, "", ""); }
    private static Plan withLine(Plan p, String line) { return new Plan(p.intent(), p.target(), p.score(), line, p.context()); }

    private static final String[] UNSURE = {"그건 좀 더 보고 말할게", "지금은 확실하게 말할 게 없어", "나도 그 부분은 궁금해",
            "일단 다른 사람 의견부터 듣고 싶어", "아직 판단 못 했어", "표 정할 때까지는 생각해 볼게", "솔직히 잘 모르겠어", "조금만 더 들어 보고 정할게"};

    private static final String[] DEFENSES = {"내가 왜 수상해? 뭐가 걸렸는데?", "잠깐, 나 찍기 전에 이유부터 말해줘",
            "내가 한 말 중에 어디가 이상했어?", "나 말고 다른 후보도 봐야지", "근거 없이 나만 미는 게 더 이상해",
            "나 보내고 나면 후회할걸", "의심하는 건 좋은데 근거를 같이 말해 줘"};

    /** 지금 판에서 실제로 일어난 일을 먼저 꺼내고, 없으면 아직 아무도 하지 않은 질문을 고른다. */
    private String freshTopic(BotMemory.Snapshot s) {
        var people = candidates(s);
        if (people.isEmpty()) return "";
        String other = people.get(0);
        List<String> ideas = new ArrayList<>();
        if (!s.isMasquerade()) {
            if (talkCounts.values().stream().mapToInt(Integer::intValue).sum() >= 4)
                people.stream().filter(p -> !talkCounts.containsKey(p)).findFirst().ifPresent(p ->
                        ideas.addAll(List.of(p + " 오늘 말이 없네. 생각 좀 들려줘", p + " 조용한 이유가 있어?")));
            for (String p : people) {
                String role = claims.role(p);
                if (!role.isEmpty()) ideas.add(p + " " + role + (role.equals("의사") ? "라고" : "이라고") + " 한 거 다들 믿어?");
            }
        }
        if (!beforeFirstNight(s)) {
            if (!lastDeath.isBlank()) ideas.addAll(List.of("마피아가 왜 " + lastDeath + " 골랐을까?", lastDeath + " 어제 누구랑 부딪혔지?"));
            else if (!previousNight.isBlank()) ideas.add("어젯밤 아무도 안 죽은 거, 의사가 막은 걸까?");
        }
        if (!yesterday.isBlank()) ideas.add(yesterdayLine());
        if (s.alive().size() <= 4) ideas.add("이제 " + s.alive().size() + "명 남았어. 오늘 잘못 찍으면 위험해");
        String chosen = pick(ideas.toArray(String[]::new));
        return !chosen.isEmpty() ? chosen : pick(other + " 지금 제일 믿는 사람은 누구야?", other + " 의심 가는 사람 둘만 꼽아 봐",
                other + " 지금까지 나온 말 중에 뭐가 제일 걸려?", "한 사람씩 누구 의심하는지 말해 보자",
                "말 적은 사람부터 의견 들어 볼까?", "직업 주장에 반박할 사람 있으면 지금 말해",
                "표 모으기 전에 해명부터 들어 보자", "서로 의심하는 이유를 하나씩만 대 보자",
                "분위기에 그냥 따라가는 사람이 더 걸려", "확실한 단서 없으면 말 바꾼 사람부터 보자",
                "누구 하나 몰아가기 전에 다른 후보도 보자", "투표 때 갑자기 말 바꾸는 사람 잘 보자");
    }

    private String yesterdayLine() {
        String result = yesterday.split(" / ")[0];
        return result.equals("처형 없음") ? "어제는 아무도 처형 못 했잖아. 오늘은 의견 좀 모으자"
                : "어제 " + result.replace(" 처형", "") + " 보낸 거 맞는 선택이었을까?";
    }

    private Plan draft(BotMemory.Snapshot s, String kind) {
        var people = candidates(s);
        if (people.isEmpty() || !s.isAlive()) return new Plan(STAY_SILENT, "", 0, "", "");
        boolean anonymous = s.isMasquerade();
        boolean human = kind.equals("HUMAN");
        boolean fresh = kind.equals("BREAK") || kind.equals("OPEN");
        boolean mine = sender.equals(s.name()) || (anonymous && text.equals(s.lastMyChat()));
        boolean direct = !fresh && !mine && topic.equals(s.name());
        boolean attacked = direct && accusation(text);
        if (discussion!=null && distance<=3 && !mine && !anonymous && !fresh && s.alive().stream().noneMatch(opinions::guilty) && !addressed.contains(discussion)
                && (distance==0 || !direct) && s.alive().contains(discussion.target())) {
            String source=discussion.speaker(), suspect=discussion.target();
            boolean self=suspect.equals(s.name());
            String reply;
            SpeechIntent intent=CHALLENGE;
            if (self && discussion.guilty()) {
                intent=DEFEND;
                reply=pick(source+" 나 조사했다는 거야? 그럼 이전 조사 기록도 말해 봐",
                        source+" 그 결과 못 믿겠어. 왜 나를 골랐는지 말해 봐", source+" 진짜 경찰이면 언제 누구 봤는지 다 말해 봐");
            } else if (self) {
                intent=ANSWER;
                reply=pick(source+" 그 결과 직접 조사해서 나온 거야?", source+" 확인해 줬네. 그럼 이제 누구 의심해?",
                        source+" 좋아, 나는 빠졌네. 다음은 누구 볼 거야?");
            } else if (opinions.known(suspect) && opinions.guilty(suspect)!=discussion.guilty()) {
                fact=true;
                reply=source+" 그거 내가 확인한 "+suspect+" 결과랑 다른데?";
            } else if (discussion.guilty()) {
                reply=persona==BotPersonality.SKEPTIC ? pick(source+" 경찰이라는 근거부터 듣자. 다른 경찰 없어?", source+" 말만으로는 못 믿겠어. 반박할 사람 없어?")
                        : pick(suspect+" 방금 "+source+" 조사 결과 나왔는데 어떻게 설명할 거야?", suspect+" 해명할 거 있으면 지금 해",
                                source+" 말이 맞으면 오늘은 "+suspect+" 쪽이네. 반박 있어?");
            } else reply=pick(source+" 그럼 "+suspect+" 말고 누구 쪽을 의심해?", suspect+" 일단 빼고 보자. 남은 사람 중에 누가 걸려?",
                    source+" 다음 밤에는 누구 볼 생각이야?");
            return new Plan(intent,self?source:suspect,self?145:76+persona.talk,reply,context(s));
        }
        if (discussion!=null && discussion.guilty() && !anonymous && !mine && !fresh && distance<=3
                && s.alive().contains(discussion.target()) && sender.equals(discussion.speaker())
                && text.replace(" ","").matches(".*(바로투표|투표하자|투표하러|빨리찍|바로찍|투표가자).*")) {
            String candidate=discussion.target();
            if (candidate.equals(s.name()))
                return new Plan(DEFEND,sender,141,sender+" 내 해명도 듣기 전에 표부터 모으는 이유가 뭐야?",context(s));
            String reply=opinions.cleared(candidate) ? candidate+" 마피아 아닌 건 내가 확인했어. "+sender+" 말이 이상해"
                    : sender+" 잠깐, "+candidate+" 해명이랑 맞경 있는지 확인하고 찍자";
            return new Plan(CHALLENGE,candidate,105,reply,context(s));
        }
        if (!direct && !fresh && !questions.isEmpty()) {
            var q=questions.peekFirst();
            // 물음표가 들어가면 상대가 다시 질문으로 받아들여 같은 말이 오간다.
            String lead=q.asker().equals("???") ? "아까 질문은, " : q.asker()+" ";
            String answer=report(s,actualRole(s),people.get(0));
            boolean aboutResult=!answer.isEmpty() && q.body().matches(".*(조사|직업|보호|경찰|의사).*");
            if (aboutResult && !recentLines.contains(answer))
                return new Plan(s.role().equals("MAFIA") ? FAKE_CLAIM : CLAIM_ROLE, people.get(0),122,answer,context(s));
            String one=people.stream().filter(p -> !p.equals(q.asker())).findFirst().orElse(people.get(0));
            String reply=aboutResult ? pick(lead+"결과는 이미 말했어. 이제 다른 사람 얘기도 듣자", lead+"능력으로 알아낸 건 다 말했어")
                    : q.body().matches(".*(누구|의심|찍).*")
                    ? pick(lead+one+" 쪽 얘기가 더 궁금해", lead+"굳이 고르면 "+one+"인데 확신은 없어", lead+one+" 말을 좀 더 들어 보고 싶어")
                    : pick(lead+"그건 아직 확신이 없어. 다른 사람 말도 더 들어볼래", lead+"아직 답을 못 정했어. 조금 더 볼게", lead+"그건 표 정하기 전에 말할게");
            if (!reply.isEmpty()) return new Plan(ANSWER,q.asker(),118,reply,context(s));
            questions.pollFirst();
        }
        String role = actualRole(s);
        boolean contest = !mine && !fresh && !role.equals("시민") && roleClaim(text).equals(role);
        String strongest = preferredVote(s).orElse(people.get(0));
        boolean proof = opinions.guilty(strongest);
        BotEmotion emotion = BotEmotion.evaluate(pressureNow(), proof, contest, s.role().equals("MAFIA"));
        String report = report(s, role, strongest);
        String target = strongest;
        int score;
        SpeechIntent intent;
        String line;
        String conflict = people.stream().filter(p -> !claims.conflict(p).isEmpty()).findFirst().orElse("");
        boolean askedYesterday = direct && (text.contains("첫날") || text.contains("1일") || text.contains("그제")
                || text.contains("어제") && !role.equals("의사"));
        int priorDay = text.contains("첫날") || text.contains("1일") ? 1 : s.day() - 1;
        String prior = claims.report(priorDay);
        boolean requestRole = !mine && !fresh && (text.contains(role) || direct && text.contains("직업"));
        boolean firstClaim = claims.report(s.day()).isEmpty();
        if (!direct && !fresh && people.contains(reconsidered) && !reconsidered.equals(promised)
                && !proof && !opinions.cleared(reconsidered)) {
            return new Plan(PERSUADE,reconsidered,115,
                    promised+" 말고 "+reconsidered+" 찍을게. 아까랑 말이 달라졌어", context(s));
        }
        if (beforeFirstNight(s) && direct && text.matches(".*(어제|어젯|밤|조사|보호|첫날|1일).*")) {
            return new Plan(ANSWER,sender,145,pick("아직 첫 밤 전이야. 지금은 발언 보고 판단해야지",
                    "첫 밤 전이라 나온 결과가 없어", "아직 첫 밤 전이라 말하는 거 보고 정해야 돼"),context(s));
        }
        if (askedYesterday && !prior.isBlank() && !text.contains("찍")) {
            intent = ANSWER;
            score = 135;
            fact = true;
            line = "그때 말한 건 이거야. " + HealClaims.restate(prior, priorDay, rules.dayFirst());
        } else if (!report.isEmpty() && firstClaim && (proof || contest || requestRole
                || s.remainingSeconds() < 14 && !role.equals("의사") && persona != BotPersonality.RESERVED)) {
            intent = s.role().equals("MAFIA") ? FAKE_CLAIM : CLAIM_ROLE;
            line = contest && role.equals("경찰") && !anonymous ? "잠깐, " + report : report;
            score = direct ? 146 : proof ? 111 : contest ? 102 : 83;
        } else if (attacked) {
            intent = DEFEND;
            score = 148;
            line = emotion == BotEmotion.ANGRY || emotion == BotEmotion.DESPERATE
                    ? "아까부터 나만 미는데 내가 뭘 잘못 말했어?" : pick(DEFENSES);
            if (!anonymous && !sender.isBlank() && opinions.score(sender) >= 55 && !opinions.cleared(sender)
                    && !proof && !claims.conflict(sender).isEmpty()) {
                intent = COUNTER_ATTACK;
                target = sender;
                line = sender + " 오히려 네가 수상해. " + claims.conflict(sender);
            }
        } else if (direct) {
            score = 145;
            intent = ANSWER;
            String t = text.replace(" ", "");
            if (t.contains("?") && t.matches(".*(앞뒤|모순|안맞는|이상한점).*")) {
                if (!conflict.isEmpty()) target = conflict;
                line = conflict.isEmpty() ? pick("아직은 못 찾았어. 직업 말한 사람부터 비교해 볼게", "모순까지는 모르겠고 더 들어 봐야겠어", "크게 어긋난 말은 아직 못 봤어")
                        : conflict + " 말이 걸려. " + claims.conflict(conflict);
            } else if (t.contains("?") && t.matches(".*경찰.*(나오|나와|공개).*")) {
                line = s.alive().size() <= 3 ? pick("지금은 경찰 나와야 돼. 표 한 번 잘못 주면 끝나", "이제 숨길 때 아니야. 경찰 있으면 말해야 돼")
                        : pick("난 아직 숨는 게 낫다고 봐. 밤에 노려지잖아", "마피아 찾았으면 나오고 아니면 기다리는 게 좋아",
                                "결과가 있으면 나오는 게 낫지. 표 정하기 쉬워져", "경찰 사칭도 나올 수 있으니까 조심해야 돼");
            } else if (t.matches(".*왜.*바[꿨꾸뀌].*")) {
                line = pick("바꾼 게 아니라 새로 나온 말 듣고 다시 본 거야", "상황이 달라져서 판단도 고친 거야", "처음 생각이 틀린 것 같아서 바꿨어");
            } else if (t.matches(".*밝힌이유.*|.*왜.*밝[혔히].*")) {
                line = pick("숨기다 의심받는 것보다 낫다고 봤어", "정보가 있어야 표를 정하니까 먼저 말했어");
            } else if (requestRole || text.contains("조사") || text.contains("보호") || text.contains("힐")) {
                // 오늘 이미 공개한 결과는 대상을 다시 묻는 경우에만 반복한다.
                boolean told = !claims.report(s.day()).isEmpty() && !text.matches(".*(누구|누굴|대상|다시|어디).*");
                line = report.isEmpty() ? role.equals("시민")
                        ? pick("난 시민이야. 직접 확인할 능력은 없어", "나 시민이야. 발언 보고 판단하는 중이야", "나 시민이라 밤에는 할 수 있는 게 없어")
                        : pick("지금은 직업 더 안 밝힐게", "직업은 필요할 때 말할게", "아직 직업 얘기할 때는 아닌 것 같아")
                        : told ? aboutMyResult(s, role, t) : report;
                if (!report.isEmpty() && !told) fact = true;
                if (told && line.isEmpty() && !text.contains("?")) return silent();
                if (report.isEmpty() && line.isEmpty()) { // 직업을 물으면 표현이 겹쳐도 답은 한다
                    fact = true;
                    line = role.equals("시민") ? "난 시민이야" : "직업은 아직 말 안 할래";
                }
                if (!report.isEmpty() && !told) intent = s.role().equals("MAFIA") ? FAKE_CLAIM : CLAIM_ROLE;
            } else if (text.contains("어제") && text.contains("찍") && !lastVote.isEmpty()) {
                fact = true;
                line = "어제 내 표는 " + lastVote + "였어";
            } else if (text.contains("왜") && text.contains("골랐")) {
                line = !report.isBlank() ? whyChosen(s, role) : pick("난 아직 누구로 정한 건 아니야", "딱히 고른 사람은 아직 없어");
            } else if (text.contains("밤 결과") || text.contains("밤에")) {
                line = (!previousNight.isBlank() && lastDeath.isEmpty()) ? pick("아무도 안 죽었다고 힐 성공 확정은 아니잖아. 마피아가 안 골랐을 수도 있고", "다 살아서 다행이긴 한데 단서는 없네", "의사가 막았을 수도 있지. 그래도 확정은 아니야")
                        : pick("밤에 죽은 사람만 보고는 모르겠어. 어제 누구랑 부딪혔는지 볼래", lastDeath + " 죽어서 이득 본 사람이 누군지 생각 중이야", "마피아가 " + lastDeath + " 말을 부담스러워한 것 같아");
                if (s.day() <= 1 && !(!previousNight.isBlank() && lastDeath.isEmpty()))
                    line = pick("첫날 밤인데 아직 단서가 없지. 난 먼저 표 모으려는 사람 볼래", "첫날이라 밤 결과만으로는 잘 모르겠어", "아직 하루치라 오늘 말하는 거 보고 정할래");
            } else if (!promised.isBlank() && people.contains(promised) && !opinions.cleared(promised) && !proof) {
                line = pick("아까 말한 대로 난 " + promised + " 쪽이야. 새 단서 있으면 말해줘", "아직은 " + promised + " 그대로야", "지금도 " + promised + " 제일 걸려");
            } else if (text.contains("누구") || text.contains("누가") || text.contains("어떻게") || text.contains("의심") || text.contains("찍")) {
                line = opinions.score(target) > 40 ? pick("난 " + target + " 쪽이 걸려. " + opinions.reason(target),
                                "지금은 " + target + " 보고 있어. " + opinions.reason(target), target + " 제일 의심돼. " + opinions.reason(target))
                        : !lastAccuser.isBlank() ? pick(lastAccuser + " 쪽이 좀 걸리긴 해. 날 지목한 이유가 궁금해", "나를 먼저 지목한 " + lastAccuser + " 보고 있어")
                        : !strongestOtherClaim.isBlank() ? pick(strongestOtherClaim + " 말부터 확인하고 싶어. 직업 밝혀도 확정은 아니니까",
                                strongestOtherClaim + " 직업이 진짜인지부터 보고 정할래")
                        : claims.vouched(target) ? pick("딱 한 명 고르기엔 아직 근거가 부족해", "내 결과만으로는 못 좁히겠어. 서로 한 말을 비교해 보자")
                        : pick("나는 아직 보류. 첫 표 따라가는 사람이 누군지 보고 싶어", "딱 한 명 고르기엔 아직 근거가 부족해",
                               "굳이 지금 고르면 " + target + ". 근데 해명은 들어보자", "아직 못 정했어. 말이 바뀌는 사람 있으면 그쪽 볼래",
                               target + " 쪽을 조금 더 보고 있긴 해");
            } else if (discussion!=null && distance<=4) {
                line=discussion.speaker()+" 말이 맞는지 "+discussion.target()+" 얘기랑 대조해 보자";
            } else if (!text.contains("?")) {
                return silent();
            } else line = pick(UNSURE);
        } else if (!conflict.isBlank() && !conflict.equals(lastTarget) && !proof) {
            target = conflict;
            score = 81;
            intent = CHALLENGE;
            line = pick(target + " " + claims.conflict(target) + ". 왜 바꿨어?", target + " 아까랑 다른데? " + claims.conflict(target));
        } else if (kind.equals("FINAL") || proof || opinions.score(target) >= 58 && !target.equals(lastTarget)) {
            if (opinions.cleared(target)) return new Plan(STAY_SILENT, "", 0, "", "");
            intent = proof || kind.equals("FINAL") ? PERSUADE : ACCUSE;
            score = proof ? 86 : 53;
            fact = proof;
            line = proof ? target + " 조사 결과 마피아였어. 난 " + target + " 찍을게"
                    : opinions.score(target) >= 50 ? pick(target + " 의심돼. " + opinions.reason(target), "내가 보기엔 " + target + " 수상해. " + opinions.reason(target),
                            target + " 쪽으로 의심이 가. " + opinions.reason(target))
                    : pick("일단 "+target+" 쪽에 한 표 줄게. 아직 확신은 없어",
                            "나는 "+target+" 찍을게. 다른 단서 나오면 다시 볼게", "오늘은 "+target+"한테 투표할게",
                            "고민했는데 "+target+" 찍을게", target+" 찍을게. 틀리면 내일 다시 보자");
        } else if (fresh) {
            intent = kind.equals("BREAK") ? BREAK_SILENCE : QUESTION;
            score = 40;
            target = people.stream().filter(p -> !p.equals(lastTarget))
                    .min(Comparator.comparingInt(p -> talkCounts.getOrDefault(p, 0))).orElse(strongest);
            line = pick(target + " 넌 누가 제일 의심돼?", target + (beforeFirstNight(s) ? " 첫날에는 뭘 기준으로 볼 거야?" : " 어제 밤 결과 어떻게 봐?"),
                    target + " 경찰 지금 나오는 게 좋을까?", target + " 오늘 누구 찍을 생각이야?");
            if (line.isEmpty()) line = freshTopic(s);
            if (kind.equals("OPEN") && !previousNight.isBlank() && random.nextBoolean())
                line = lastDeath.isEmpty() ? pick("다 살았네. 의사 누구 보호했어?", "어젯밤은 조용했네. 다들 어떻게 생각해?")
                        : pick(lastDeath + " 죽었네. 경찰 단서 있어?", lastDeath + " 먼저 갔네. 누가 노렸을까?");
        } else if (mine) {
            return new Plan(STAY_SILENT, "", 0, "", "");
        } else if (text.contains("경찰") && (text.contains("나오") || text.contains("공개")) && !mine) {
            intent = ANSWER;
            score = 51;
            line = s.alive().size() <= 3 ? pick("지금은 경찰 나와야 돼. 표 한 번 잘못 주면 끝나", "이제 숨길 때 아니야. 경찰 있으면 말해야 돼")
                    : pick("마피아 찾은 거 아니면 경찰은 일단 숨자", "난 경찰 나오는 게 나을 듯. 서로 조사 결과를 비교해 보게", "경찰 사칭도 나올 수 있으니까 조심하자");
        } else if (!roleClaim(text).isEmpty() && !anonymous) {
            intent = QUESTION;
            score = 63;
            target = sender;
            line = publicHeals.get(s.day(),sender).equals(sender)
                    ? sender+(s.alive().stream().anyMatch(p -> !p.equals(sender) && claims.role(p).equals("의사"))
                            ? " 자힐했다는 거지? 다른 의사 주장이랑 비교해 보자" : " 자힐했다는 거지? 왜 자신을 골랐어?")
                    : text.contains("조사했") || text.contains("보호했")
                    ? pick(sender + " 근데 왜 그 사람 골랐어?", sender + " 그 사람 고른 이유가 궁금해")
                    : roleClaim(text).equals("시민") ? pick(sender + " 시민이면 지금 누구 보고 있어?", sender + " 시민인 건 알겠어. 의견도 말해 줘")
                    : beforeFirstNight(s) ? sender + " 첫날부터 밝힌 이유가 뭐야?"
                    : pick(sender + " 그럼 어제 누구 봤어?", sender + " 밤에 누구 골랐는지도 말해 줘");
        } else if (text.contains("누구 찍") || text.contains("누가 제일 의심") || text.contains("누구한테 투표")) {
            intent = ANSWER;
            score = 42;
            line = opinions.score(target) >= 45 ? pick("나는 " + target + " 쪽이 걸려. " + opinions.reason(target), "나도 고르라면 " + target + ". " + opinions.reason(target))
                    : pick("난 지금은 보류. 조사 결과 나온 거 있어?", "투표 전에 의심 가는 이유부터 말해보자", "난 아직 고민 중이야. 다들 뭘 보고 정했어?");
        } else if (consecutiveQuestions >= 2 || text.contains("근거") || text.contains("보류")) {
            intent = SUMMARIZE;
            score = 49;
            line = !strongestOtherClaim.isBlank() ? pick(strongestOtherClaim + " 직업 주장, 다른 사람도 동의해?", strongestOtherClaim + " 직업에 반대하는 사람 없어?")
                    : !yesterday.isBlank() ? yesterdayLine()
                    : pick("아직 나온 단서도 없는데 한 명 몰아가면 마피아만 좋지", "난 무작정 찍자는 쪽은 좀 못 믿겠어",
                           "그럼 직업 말한 사람 있으면 맞대응부터 들어보자");
        } else if (accusation(text)) {
            if (!people.contains(topic)) return new Plan(STAY_SILENT, "", 0, "", "");
            target = topic;
            boolean agree = opinions.score(target) >= 50;
            intent = agree ? AGREE : DISAGREE;
            score = 44;
            line = agree ? pick("나도 " + target + " 좀 걸리긴 해. 이유 더 있어?", target + " 얘기는 나도 동의해", "맞아, " + target + " 말은 나도 이상했어")
                    : opinions.cleared(target) ? target + " 마피아 아닌 건 내가 확인했어"
                    : pick(target + " 얘기도 듣고 정하자. 너무 빠르지 않아?", "난 " + target + " 쪽은 아직 잘 모르겠어", target + " 말고 다른 사람도 볼 필요 있어");
        } else {
            intent = persona == BotPersonality.MEDIATOR ? SUMMARIZE : QUESTION;
            target = people.stream().filter(p -> !p.equals(sender) && !p.equals(lastTarget)).findFirst().orElse(strongest);
            score = human ? 53 : 31;
            line = intent == SUMMARIZE ? pick("확실히 확인된 정보부터 맞추자. 누가 단서 있어?", "지금까지 나온 얘기부터 정리하고 가자", "의견이 갈리니까 이유를 하나씩 말해 보자")
                    : pick(target + " 너는 어떻게 생각해?", target + " 지금 의심 가는 사람 있어?",
                            target + " 방금 얘기 중에 앞뒤 안 맞는 거 있었어?", "경찰은 조사 결과 공개할 생각 없어?");
        }
        if (score < 80) score += persona.talk + random.nextInt(15);
        if (human && !direct && !topic.isEmpty() && text.contains("?")) score = Math.max(1, score - 22);
        if (!direct && !fresh && !proof && intent!=ANSWER && intent!=QUESTION && intent!=SUMMARIZE
                && s.spokenThisDay()-lastArgument.getOrDefault(argument(intent,target),-10)<3)
            return new Plan(STAY_SILENT,"",0,"","");
        if (persona==BotPersonality.ROOKIE && intent==QUESTION && !direct) {
            String naive=pick(target+" 나 잘 모르겠는데 누구 말 믿어야 해?", target+" 나 좀 헷갈리는데 네 생각은 어때?");
            if (!naive.isEmpty()) line=naive;
        }
        if (line.isEmpty() || !direct && !proof && arguments.contains(argumentKey(line,target)))
            return new Plan(intent, target, score, "", context(s, emotion)); // plan()이 다른 화제를 고른다
        if (persona == BotPersonality.PLAYFUL && !report.equals(line) && random.nextBoolean()) line += " ㅋㅋ";
        if (persona == BotPersonality.QUIET && score < 80) line = "음… " + line;
        return new Plan(intent, target, score, line, context(s, emotion));
    }

    void delivered(BotMemory.Snapshot s, Plan plan, String actual) {
        if (discussion!=null && distance<=3) addressed.add(discussion);
        lastTarget = plan.target();
        lastArgument.put(argument(plan.intent(),plan.target()),s.spokenThisDay());
        if (plan.intent()==ANSWER || plan.claim()) {
            if (topic.equals(s.name())) questions.removeIf(q -> q.asker().equals(sender));
            else questions.pollFirst();
        }
        if (plan.target().equals(reconsidered)) reconsidered="";
        if (plan.commitsVote() && !promised.isBlank() && !promised.equals(plan.target()))
            summaries.addLast(promised+" → "+plan.target()+" ("+opinions.reason(plan.target())+")");
        while (summaries.size()>memoryDays()) summaries.removeFirst();
        String argument=argumentKey(plan.line(),plan.target());
        if (!argument.isEmpty()) {
            arguments.addLast(argument);
            if (arguments.size()>3) arguments.removeFirst();
        }
        recentLines.add(plan.line());
        recentLines.add(actual);
        said.add(actual,s.roster());
        if (plan.claim()) {
            String authorized=allowedReport(s);
            claims.report(s.day(),authorized.isBlank()?actual:authorized);
            if (actualRole(s).equals("의사")) observeHeal(s,s.name(),authorized);
        }
        if (plan.commitsVote() && !opinions.cleared(plan.target())) promised = plan.target();
        if (plan.intent() == QUESTION || plan.intent() == ACCUSE) focus = plan.target();
    }

    /** 공개한 결과에 대한 질문은 결과를 되풀이하지 않고 물어본 내용에 답한다. */
    private String aboutMyResult(BotMemory.Snapshot s, String role, String question) {
        if (question.matches(".*왜.*(골랐|조사했|보호했|지켰).*")) return whyChosen(s, role);
        if (question.matches(".*(이전|기록|전날|언제).*")) {
            for (int day = s.day()-1; day > 0; day--) if (!claims.report(day).isEmpty()) {
                fact = true;
                return "그전에 말한 건 이거야. " + HealClaims.restate(claims.report(day), day, rules.dayFirst());
            }
            return pick("공개한 건 이번 결과가 처음이야", "이번에 처음 밝히는 거라 전에 말한 기록은 없어");
        }
        if (question.matches(".*(직접|진짜|정말|확실|맞아\\?).*"))
            return pick("응, 밤에 직접 확인한 거야", "맞아. 내가 능력 써서 얻은 결과야", "응, 들은 얘기 아니고 내 결과야");
        if (question.matches(".*(못잡|못찾).*") && s.alive().stream().noneMatch(opinions::guilty))
            return pick("밤마다 한 명만 볼 수 있어서 아직 못 찾았어", "하루에 한 명씩이라 시간이 더 필요해");
        if (question.matches(".*(의심|믿|확정|비교|동의|근거).*"))
            return pick("못 믿겠으면 다음 결과까지 보고 판단해 줘", "다른 주장 나오면 나랑 비교해 봐", "의심하는 건 이해해. 그래도 결과는 그대로야");
        return question.contains("?") ? pick("내 결과는 이미 말했어. 이제 다른 사람 얘기도 듣자", "결과 말고 다른 근거도 같이 보자", "지금은 더 보탤 결과가 없어") : "";
    }

    private String whyChosen(BotMemory.Snapshot s, String role) {
        return role.equals("의사") && publicHeals.get(s.day(), s.name()).equals(s.name())
                ? pick("누가 노려질지 몰라서 나부터 지켰어", "단서가 없어서 나를 지키는 게 안전했어")
                : pick("그때는 그쪽부터 확인하는 게 낫다고 봤어", "확인해 두면 판단이 쉬울 것 같아서 골랐어");
    }

    /** 아직 아무도 하지 않은 말 중에서 고른다. 모두 나왔으면 빈 문자열이다. */
    private String pick(String... options) {
        var unused = Arrays.stream(options).filter(o -> !said.has(o, roster)).toList();
        return unused.isEmpty() ? "" : unused.get(random.nextInt(unused.size()));
    }

    private String pickAny(String... options) { return options[random.nextInt(options.length)]; }
}
