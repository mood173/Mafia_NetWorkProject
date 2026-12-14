package com.mafia.server.game;

import com.mafia.common.model.Phase;
import com.mafia.common.model.MatchRules;
import com.mafia.common.model.Team;
import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageType;
import com.mafia.common.protocol.RejectCode;
import com.mafia.common.protocol.Rejection;
import com.mafia.server.character.*;
import com.mafia.server.game.event.DayContext;
import com.mafia.server.game.event.DayEvent;
import com.mafia.server.game.event.EventDirector;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 한 판을 진행한다. 단계 전환, 투표 접수, 사망 처리, 승패 확인이 모두 여기서 일어난다.
 * 판을 움직이는 것은 네 가지다: 플레이어의 요청, 시간 만료, 전원 제출, 접속 이탈.
 * 규칙은 따로 둔 클래스에 묻는다. 단계는 PhaseTable, 집계는 VoteCounter, 승패는 WinChecker,
 * 밤 능력은 CharacterService가 정한다. 그날의 사건(EventDirector)은 단계 시간, 채팅 전달 모양,
 * 표 접수 알림에만 끼어든다.
 * 생존자는 markDead()에서만, 단계는 transitionTo()에서만 바꾼다.
 * 결과는 RoomChannel로 방에 보낼 뿐이고, 소켓과 화면은 모른다.
 */
public final class GameSession implements GameEventHandler {
    private enum CompletionReason {
        DEADLINE, ALL_NIGHT_ACTIONS_SUBMITTED, ALL_VOTES_CAST, SKIPPED
    }

    private final RoomChannel channel;
    private final Map<String, RoleAbility> roles;
    private final LinkedHashSet<String> alive;
    private final CharacterService characters;
    private final PhaseTimer timer;
    private final PhaseTable phaseRules;
    private final VoteCounter voteCounter;
    private final WinChecker winChecker;
    private final EventDirector events;
    private final Map<String, String> votes = new LinkedHashMap<>();
    /** 이번 밤에 받아들여진 능력: 행동자 → (요청 종류, 대상). 대상이 나가면 행동자에게 다시 고르라고 알리는 데 쓴다. */
    private final Map<String, Map.Entry<MessageType, String>> nightTargets = new LinkedHashMap<>();

    private Phase phase = Phase.WAITING;
    private PhaseTimer.Ticket phaseTimeout;
    private long phaseRevision;
    private long phaseDeadlineNanos;
    private Message finalResult;
    private boolean started;
    private MatchRules rules = MatchRules.CLASSIC;
    private final Map<String,Boolean> judgments = new LinkedHashMap<>();
    private final Map<String,String> clockVotes = new HashMap<>();
    private final Deque<String> history = new ArrayDeque<>();
    private String nominee = "", trialTally = "", lastHeal = "";
    private int day, nights;
    private boolean adjusted;

    public synchronized void configure(MatchRules settings) {
        if (started) throw new IllegalStateException("진행 중 규칙 변경 불가");
        rules = Objects.requireNonNull(settings);
    }

    private void record(String line) {
        if (history.size() == 160) history.removeFirst();
        history.addLast(line.replace('|','｜').replace('\n',' ').replace('\r',' '));
    }

    private int duration(Phase next) {
        int custom = switch(next) {
            case DAY_TALK -> rules.talk();
            case VOTE -> rules.vote();
            case NIGHT -> rules.night();
            case DEFENSE -> rules.defense();
            case VERDICT -> rules.verdict();
            default -> 0;
        };
        int base = custom == 0 ? phaseRules.get(next).seconds() : custom;
        if (next == Phase.DAY_TALK && rules.dayFirst() && day == 1) base = Math.min(40,base);
        return events.seconds(next,base);
    }
    private boolean deferringNightCompletion;
    private long deferredNightCompletion = -1;

    public GameSession(RoomChannel channel, Map<String, RoleAbility> roles,
                       CharacterService characters, PhaseTimer timer,
                       PhaseTable phaseRules, VoteCounter voteCounter, WinChecker winChecker) {
        this(channel, roles, characters, timer, phaseRules, voteCounter, winChecker, EventDirector.none());
    }

    public GameSession(RoomChannel channel, Map<String, RoleAbility> roles,
                       CharacterService characters, PhaseTimer timer,
                       PhaseTable phaseRules, VoteCounter voteCounter, WinChecker winChecker,
                       EventDirector events) {
        this.channel = channel;
        this.roles = Collections.unmodifiableMap(new LinkedHashMap<>(roles));
        this.alive = new LinkedHashSet<>(roles.keySet());
        this.characters = characters;
        this.timer = timer;
        this.phaseRules = phaseRules;
        this.voteCounter = voteCounter;
        this.winChecker = winChecker;
        this.events = events;
    }

    @Override
    public synchronized void start() {
        if (started) throw new IllegalStateException("이미 시작한 판");
        started = true;
        channel.broadcast(Message.of(MessageType.GAME_START, String.join(",", roles.keySet())));
        roles.forEach((name, role) -> channel.send(name, Message.of(MessageType.ROLE, role.name().name())));
        transitionTo(rules.dayFirst() ? Phase.DAY_RESULT : Phase.NIGHT);
    }

    @Override
    public synchronized void onPlayerMessage(String actor, Message message) {
        if (!started || !alive.contains(actor)) {
            reject(actor, message.type(), RejectCode.NOT_ALLOWED_NOW, "살아 있는 참가자만 행동 가능");
            return;
        }
        if (!phaseRules.get(phase).accepts(message.type())) {
            reject(actor, message.type(), RejectCode.NOT_ALLOWED_NOW, "현재 단계에서 할 수 없는 행동");
            return;
        }
        if (message.type() == MessageType.VOTE) submitVote(actor, message.field(0));
        else if (message.type() == MessageType.VERDICT) judge(actor, message.field(0));
        else if (message.type() == MessageType.TIME_BALLOT) adjustTime(actor, message.field(0));
        else submitNightAction(actor, message);
    }

    /**
     * 시연 모드의 "다음 단계로". 시간 만료와 같은 길(completePhase)로 지금 단계를 끝낸다.
     * 그래서 밤 결과·투표 집계·승패 판정·사건이 평소와 똑같이 돌고, 늦게 울리는 타이머는 단계 번호로 버려진다.
     */
    @Override
    public synchronized void skipPhase(String requester) {
        if (!started || phase == Phase.WAITING || phase == Phase.GAME_END) {
            reject(requester, MessageType.SKIP_PHASE, RejectCode.NOT_ALLOWED_NOW, "넘길 단계가 없습니다");
            return;
        }
        channel.broadcast(Message.of(MessageType.SYSTEM_CHAT, "[SYSTEM]: 방장이 단계를 넘겼습니다 (시연 모드)"));
        completePhase(phaseRevision, CompletionReason.SKIPPED);
    }

    private void submitNightAction(String actor, Message message) {
        ActionType action = switch (message.type()) {
            case MAFIA_ATTACK -> ActionType.ATTACK;
            case DOCTOR_HEAL -> ActionType.HEAL;
            case POLICE_CHECK -> ActionType.CHECK;
            default -> null;
        };
        if (action == null) {
            reject(actor, message.type(), RejectCode.UNKNOWN, "별도 채팅 처리 필요");
            return;
        }
        if (!alive.contains(message.field(0))) {
            reject(actor, message.type(), RejectCode.INVALID_TARGET, "살아 있는 대상만 선택 가능");
            return;
        }
        // 판은 단계·생존을 검사한다. 직업/대상 규칙은 캐릭터가 판단한다.
        // 마지막 제출이면 캐릭터가 submit 안에서 바로 밤 마감을 요청하므로,
        // 수락 안내가 밤 결과보다 먼저 가도록 제출하는 동안에는 마감을 미뤘다가 안내 뒤에 실행한다.
        if (rules.limitHeal() && action == ActionType.HEAL
                && roles.get(actor).name() == com.mafia.common.model.RoleName.DOCTOR
                && message.field(0).equals(lastHeal)) {
            reject(actor, message.type(), RejectCode.INVALID_TARGET, "두 밤 연속 같은 사람을 보호할 수 없습니다");
            return;
        }
        SubmitResult result;
        deferringNightCompletion = true;
        try {
            result = characters.submit(actor, new NightAction(action, message.field(0)));
        } finally {
            deferringNightCompletion = false;
        }
        if (!result.accepted()) reject(actor, message.type(), result.code(), result.reason());
        else {
            nightTargets.put(actor, Map.entry(message.type(), message.field(0)));
            notifyActor(actor, message.field(0) + "에게 능력을 사용했습니다.");
        }
        runDeferredNightCompletion();
    }

    /** 미뤄 둔 밤 마감이 있으면 지금 실행한다. 그 사이 판이 끝났으면 completePhase가 무시한다. */
    private void runDeferredNightCompletion() {
        if (deferredNightCompletion < 0) return;
        long revision = deferredNightCompletion;
        deferredNightCompletion = -1;
        completePhase(revision, CompletionReason.ALL_NIGHT_ACTIONS_SUBMITTED);
    }

    /** 캐릭터의 "전원 제출" 콜백. 제출·이탈 처리 중이면 안내·승패 확인 뒤로 미룬다. */
    private synchronized void requestNightCompletion(long revision) {
        if (deferringNightCompletion) deferredNightCompletion = revision;
        else completePhase(revision, CompletionReason.ALL_NIGHT_ACTIONS_SUBMITTED);
    }

    private void submitVote(String actor, String target) {
        if (votes.containsKey(actor) && (!rules.revote() || remainingSeconds() <= 5)) {
            reject(actor, MessageType.VOTE, RejectCode.ALREADY_DONE, "이미 투표함");
            return;
        }
        if (!target.isEmpty() && (!alive.contains(target) || target.equals(actor))) {
            reject(actor, MessageType.VOTE, RejectCode.INVALID_TARGET, "투표 대상 오류");
            return;
        }
        String previous=votes.put(actor, target);
        if (previous!=null && !previous.equals(target)) record(day+"일 · "+actor+" 표 변경 "
                +(previous.isEmpty()?"기권":previous)+" → "+(target.isEmpty()?"기권":target));
        notifyActor(actor, target.isEmpty() ? "기권하셨습니다." : target + "님을 투표하셨습니다.");
        events.onVote(actor, target).forEach(channel::broadcast);
        if (!rules.revote() && hasEveryoneVoted()) completePhase(phaseRevision, CompletionReason.ALL_VOTES_CAST);
    }

    private void adjustTime(String actor, String value) {
        if (adjusted || remainingSeconds()==0 || !Set.of("+","-").contains(value)
                || clockVotes.putIfAbsent(actor,value)!=null) {
            reject(actor, MessageType.TIME_BALLOT, RejectCode.NOT_ALLOWED_NOW, "시간 투표는 하루에 한 번입니다");
            return;
        }
        int count = Collections.frequency(clockVotes.values(), value);
        channel.broadcast(Message.of(MessageType.TIME_BALLOT, value, Integer.toString(count)));
        if (count <= alive.size()/2) return;
        adjusted = true;
        channel.broadcast(Message.of(MessageType.CLOCK_STATE,"true"));
        int left = remainingSeconds();
        int seconds = value.equals("+") ? Math.min(180, left+15) : Math.max(Math.min(left,5), left-15);
        cancelPhaseTimeout();
        long revision = ++phaseRevision;
        phaseDeadlineNanos = timer.nowNanos() + seconds*1_000_000_000L;
        phaseTimeout = timer.schedule(seconds, () -> completePhase(revision, CompletionReason.DEADLINE));
        broadcastState();
        record(day+"일 · 토론 시간 조정 "+value+"15초 요청 "+count+"표 → 남은 시간 "+seconds+"초");
        channel.broadcast(Message.of(MessageType.SYSTEM_CHAT, "토론 시간 조정 · 남은 시간 " + seconds + "초"));
    }

    private void judge(String actor,String value) {
        if (nominee.equals(actor) || !Set.of("YES","NO").contains(value)) {
            reject(actor, MessageType.VERDICT, RejectCode.NOT_ALLOWED_NOW, "찬반 투표 불가");
            return;
        }
        if (judgments.putIfAbsent(actor, value.equals("YES")) != null) {
            reject(actor, MessageType.VERDICT, RejectCode.ALREADY_DONE, "이미 찬반 투표함");
            return;
        }
        notifyActor(actor, value.equals("YES") ? "처형 찬성" : "처형 반대");
        if (judgments.size() == alive.size()-1) completePhase(phaseRevision, CompletionReason.ALL_VOTES_CAST);
    }

    private void finishTrial() {
        int yes = Collections.frequency(judgments.values(), true);
        int eligible = alive.size()-1;
        String eliminated = alive.contains(nominee) && yes > eligible/2 ? nominee : "";
        String summary = nominee + " 처형 " + (eliminated.isEmpty() ? "부결" : "가결")
                + " · 찬성 " + yes + " / 반대 " + (judgments.size()-yes)
                + " / 미투표 " + (eligible-judgments.size()) + " (필요 " + (eligible/2+1) + "표)";
        channel.broadcast(Message.of(MessageType.SYSTEM_CHAT, summary));
        judgments.forEach((who,choice) -> record(who + (choice ? " 찬성" : " 반대")));
        record(summary);
        channel.broadcast(Message.of(MessageType.VOTE_RESULT, eliminated, trialTally));
        if (!eliminated.isEmpty()) markDead(eliminated, "VOTE");
        if (!finishGameIfWon()) transitionTo(Phase.NIGHT);
    }

    private boolean hasEveryoneVoted() {
        return votes.keySet().containsAll(alive);
    }

    @Override
    public synchronized void onPlayerLeft(String actor) {
        if (!started || phase == Phase.GAME_END || !alive.contains(actor)) return;
        markDead(actor, "DISCONNECT");
        // 나간 사람을 고른 표와 능력은 무효가 된다. 고른 사람의 화면은 잠겨 있으므로, 판이 이어지면 다시 고르라고 알린다.
        List<Map.Entry<String, MessageType>> retargets = new ArrayList<>();
        votes.remove(actor);
        judgments.remove(actor);
        clockVotes.remove(actor);
        if (phase == Phase.VOTE) votes.forEach((voter, target) -> { if (target.equals(actor)) retargets.add(Map.entry(voter, MessageType.VOTE)); });
        votes.entrySet().removeIf(vote -> vote.getValue().equals(actor));
        nightTargets.remove(actor);
        nightTargets.forEach((user, action) -> { if (action.getValue().equals(actor)) retargets.add(Map.entry(user, action.getKey())); });
        nightTargets.entrySet().removeIf(action -> action.getValue().getValue().equals(actor));
        // 안 낸 마지막 능력자가 나가면 캐릭터가 여기서 밤 마감을 요청한다.
        // 승패를 먼저 보고(마피아가 나갔으면 그대로 종료), 이어지는 판일 때만 밤을 마감한다.
        deferringNightCompletion = true;
        try {
            characters.onPlayerLeft(actor);
        } finally {
            deferringNightCompletion = false;
        }
        if (finishGameIfWon()) {
            deferredNightCompletion = -1;
            return;
        }
        // INVALID_TARGET 거절은 화면이 그 요청의 버튼만 다시 열게 한다. 새 메시지 없이 기존 거절 응답으로 알린다.
        retargets.forEach(r -> reject(r.getKey(), r.getValue(), RejectCode.INVALID_TARGET,
                actor + "님이 나가서 고른 대상이 사라졌습니다. 다시 고르세요"));
        runDeferredNightCompletion();
        if ((phase == Phase.DEFENSE || phase == Phase.VERDICT) && actor.equals(nominee)) {
            channel.broadcast(Message.of(MessageType.VOTE_RESULT, "", trialTally));
            transitionTo(Phase.NIGHT);
        } else if ((phase == Phase.VOTE && !rules.revote() && hasEveryoneVoted())
                || (phase == Phase.VERDICT && judgments.size() == alive.size()-1)) {
            completePhase(phaseRevision, CompletionReason.ALL_VOTES_CAST);
        }
    }

    /**
     * 단계를 끝내는 곳은 여기 하나다. 시간 만료와 전원 제출이 모두 이리로 들어온다.
     * 신호에 실려 온 단계 번호가 지금 번호와 다르면 이미 지난 단계의 신호이므로 버린다.
     */
    private synchronized void completePhase(long expectedRevision, CompletionReason reason) {
        if (!started || phase == Phase.GAME_END || expectedRevision != phaseRevision) return;
        if (!isCompletionReasonValid(reason)) return;

        cancelPhaseTimeout();
        // 마감 처리 중에 이전 콜백이 다시 와도 같은 단계를 두 번 완료하지 않는다.
        phaseRevision++;
        switch (phase) {
            case NIGHT -> finishNight();
            case VOTE -> finishVoting();
            case DEFENSE -> transitionTo(Phase.VERDICT);
            case VERDICT -> finishTrial();
            case DAY_RESULT, DAY_TALK -> transitionTo(phaseRules.get(phase).next());
            default -> throw new IllegalStateException("마감할 수 없는 단계: " + phase);
        }
    }

    private boolean isCompletionReasonValid(CompletionReason reason) {
        return switch (reason) {
            case DEADLINE -> phase != Phase.WAITING && phase != Phase.GAME_END;
            case ALL_NIGHT_ACTIONS_SUBMITTED -> phase == Phase.NIGHT;
            case ALL_VOTES_CAST -> phase == Phase.VOTE || phase == Phase.VERDICT;
            case SKIPPED -> phase != Phase.WAITING && phase != Phase.GAME_END;
        };
    }

    private void finishNight() {
        NightResult result = characters.endNight();
        lastHeal = "";
        for (var entry : nightTargets.entrySet()) {
            var action = entry.getValue();
            if (action.getKey() == MessageType.DOCTOR_HEAL) lastHeal = action.getValue();
            String verb = switch(action.getKey()) {
                case DOCTOR_HEAL -> "보호";
                case POLICE_CHECK -> "조사";
                default -> "공격";
            };
            record("밤 " + nights + " · " + entry.getKey() + " → " + action.getValue() + " " + verb);
        }
        if (result.savedByDoctor()) record("보호 성공");
        result.findings().forEach((who, finding) -> record(who+" 조사 결과 · "+finding.target()
                + (finding.mafia() ? " 마피아" : " 비마피아")));
        result.deaths().forEach(name -> markDead(name, "ATTACK"));
        result.findings().forEach((officer, finding) -> channel.send(officer,
                Message.of(MessageType.POLICE_RESULT, finding.target(), Boolean.toString(finding.mafia()))));
        channel.broadcast(Message.of(MessageType.NIGHT_RESULT, String.join(",", result.deaths())));
        if (finishGameIfWon()) return;
        transitionTo(Phase.DAY_RESULT);
        // "아침이 밝았습니다" 뒤에 방 전체로 알린다. 누구를 살렸는지는 밝히지 않는다.
        if (result.savedByDoctor())
            channel.broadcast(Message.of(MessageType.SYSTEM_CHAT, "[SYSTEM]: 의사가 시민을 살렸습니다!"));
    }

    private void finishVoting() {
        VoteCounter.Result result = voteCounter.count(votes);
        String tally = result.totals().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .map(entry -> entry.getKey() + ":" + entry.getValue())
                .collect(Collectors.joining(","));
        votes.forEach((who,target) -> record(day + "일 · " + who + " → " + (target.isBlank() ? "기권" : target)));
        if (rules.trial() && !result.eliminated().isEmpty()) {
            nominee = result.eliminated();
            trialTally = tally;
            judgments.clear();
            record("최후의 변론 · " + nominee);
            channel.broadcast(Message.of(MessageType.SYSTEM_CHAT, "최다 득표 " + nominee + " · " + tally));
            transitionTo(Phase.DEFENSE);
            return;
        }
        record(day+"일 · "+(result.eliminated().isEmpty() ? (tally.isEmpty() ? "유효표 없음" : "동률") : result.eliminated()+" 처형"));
        if (rules.trial()) channel.broadcast(Message.of(MessageType.SYSTEM_CHAT,
                (tally.isEmpty() ? "유효표 없음" : "최다 득표 동률") + " · 변론과 찬반 투표 없이 넘어갑니다."));
        channel.broadcast(Message.of(MessageType.VOTE_RESULT, result.eliminated(), tally));
        if (!result.eliminated().isEmpty()) markDead(result.eliminated(), "VOTE");
        if (!finishGameIfWon()) transitionTo(phaseRules.get(Phase.VOTE).next());
    }

    /** 단계를 바꾼다. 이전 타이머를 끄고 단계 번호를 올린 뒤, 방에 알리고 다음 타이머를 건다. */
    private void transitionTo(Phase next) {
        cancelPhaseTimeout();
        phase = next;
        long enteredRevision = ++phaseRevision;
        // 사건은 아침에 작동하고 밤에 들어가거나 판이 끝나면 풀린다. 시간은 작동 중인 사건을 한 번 거친다.
        if (next == Phase.NIGHT || next == Phase.GAME_END) events.endDay();
        Optional<DayEvent> todaysEvent = next == Phase.DAY_RESULT ? events.newDay() : Optional.empty();
        if (next == Phase.DAY_RESULT) {
            day++;
            clockVotes.clear();
            adjusted = false;
        }
        if (next == Phase.NIGHT) {
            nights++;
            nominee = "";
            votes.clear();
        }
        int seconds = duration(next);
        phaseDeadlineNanos = timer.nowNanos() + seconds * 1_000_000_000L;
        if (next == Phase.VOTE) votes.clear();
        switch(next) {
            case DAY_RESULT -> record("── "+day+"일차 ──");
            case NIGHT -> record("── "+nights+"번째 밤 ──");
            case GAME_END -> record("게임 종료");
            default -> { }
        }
        if (next == Phase.NIGHT) nightTargets.clear();
        if (next==Phase.NIGHT && rules.limitHeal())
            alive.forEach(this::sendHealBlock);
        channel.broadcast(Message.of(MessageType.PHASE_CHANGE, next.name(), Integer.toString(seconds)));
        if (next == Phase.DEFENSE || next == Phase.VERDICT)
            channel.broadcast(Message.of(MessageType.TRIAL, nominee));
        broadcastState();
        // 단계 안내는 단계를 바꾸는 이곳에서만 보낸다. 밤이 즉시 끝나는 경우에도 순서가 맞도록 타이머·밤 시작보다 먼저.
        announce(next);
        todaysEvent.ifPresent(this::announceEvent);

        if (next != Phase.GAME_END && next != Phase.WAITING) {
            phaseTimeout = timer.schedule(seconds,
                    () -> completePhase(enteredRevision, CompletionReason.DEADLINE));
        }
        if (next == Phase.NIGHT) {
            characters.beginNight(Set.copyOf(alive), roles, () -> requestNightCompletion(enteredRevision));
        }
    }

    /** 승패가 났으면 게임을 끝내고 전원의 직업을 공개한다. 끝냈으면 true. */
    private boolean finishGameIfWon() {
        // 승리 조건 계산만 하는 조회 책임은 WinChecker.winner()에 있다.
        var winner = winChecker.winner(alive.stream().map(name -> roles.get(name).team()).toList());
        if (winner.isEmpty()) return false;
        transitionTo(Phase.GAME_END);
        String reveal = roles.entrySet().stream()
                .map(entry -> entry.getKey() + ":" + entry.getValue().name())
                .collect(Collectors.joining(","));
        finalResult = Message.of(MessageType.GAME_END, winner.get().name(), reveal);
        history.forEach(line -> channel.broadcast(Message.of(MessageType.HISTORY, line)));
        channel.broadcast(finalResult);
        return true;
    }

    private void markDead(String name, String cause) {
        if (alive.remove(name)) {
            record(name + " · " + switch(cause) {
                case "ATTACK" -> "밤 사망";
                case "VOTE" -> "처형";
                default -> "연결 종료";
            });
            channel.broadcast(Message.of(MessageType.PLAYER_DIED, name, cause));
        }
    }

    /** 거절은 요청한 사람에게만 보낸다. 어떤 요청이 왜 거절됐는지를 함께 담아 화면이 구별하게 한다. */
    private void reject(String name, MessageType request, RejectCode code, String reason) {
        channel.send(name, Rejection.of(reason, request, code).toMessage());
    }

    /** 밤 시작(첫 밤 포함)과 아침(밤 → 낮 결과)에 방 전체로 보내는 시스템 안내. */
    private void announce(Phase next) {
        switch (next) {
            case DEFENSE -> channel.broadcast(Message.of(MessageType.SYSTEM_CHAT,
                    "최후의 변론 · " + nominee + " 님만 채팅할 수 있습니다."));
            case VERDICT -> channel.broadcast(Message.of(MessageType.SYSTEM_CHAT,
                    nominee + " 처형 찬반 투표 · 후보 제외 " + (alive.size()-1) + "명 중 "
                            + ((alive.size()-1)/2+1) + "명 이상 찬성 시 처형합니다."));
            case NIGHT -> channel.broadcast(Message.of(MessageType.SYSTEM_CHAT, "[SYSTEM]: 밤이 찾아왔습니다."));
            case DAY_RESULT -> channel.broadcast(Message.of(MessageType.SYSTEM_CHAT, "[SYSTEM]: 아침이 밝았습니다."));
            default -> { }
        }
    }

    /** 오늘의 사건을 방 전체에 알리고, 사건이 정한 사람에게만 가는 안내가 있으면 보낸다. */
    private void announceEvent(DayEvent event) {
        record(day+"일 · 사건 "+event.description());
        channel.broadcast(Message.of(MessageType.EVENT, event.code(), event.description()));
        Map<String, Team> teams = new LinkedHashMap<>();
        alive.forEach(name -> teams.put(name, roles.get(name).team()));
        event.onStart(new DayContext(List.copyOf(alive), teams, events.random()))
                .forEach(note -> notifyActor(note.to(), note.text()));
    }

    /** 행동을 받아들였다는 개인 안내. 본인에게만 보낸다. */
    private void notifyActor(String name, String text) {
        channel.send(name, Message.of(MessageType.SYSTEM_CHAT, "[SYSTEM]: " + text));
    }

    private void cancelPhaseTimeout() {
        if (phaseTimeout == null) return;
        phaseTimeout.cancel();
        phaseTimeout = null;
    }

    private void sendHealBlock(String player) {
        if (roles.get(player).name()==com.mafia.common.model.RoleName.DOCTOR)
            channel.send(player, Message.of(MessageType.HEAL_BLOCK,lastHeal));
    }

    /** 현재 단계와 본인에게 허용된 정보만 복구한다. */
    public synchronized void restore(String player) {
        boolean acted = switch (phase) {
            case NIGHT -> nightTargets.containsKey(player);
            case VOTE -> votes.containsKey(player);
            case VERDICT -> judgments.containsKey(player);
            default -> false;
        };
        channel.send(player, Message.of(MessageType.ROLE, roles.get(player).name().name()));
        channel.send(player, Message.of(MessageType.GAME_STATE, phase.name(),
                String.join(",", alive), Integer.toString(remainingSeconds())));
        events.active().ifPresent(e -> channel.send(player, Message.of(MessageType.EVENT, e.code(), e.description())));
        channel.send(player, Message.of(MessageType.RESUME, Boolean.toString(acted)));
        if (phase==Phase.NIGHT && rules.limitHeal()) sendHealBlock(player);
        if (phase==Phase.DAY_TALK) channel.send(player,Message.of(MessageType.CLOCK_STATE,
                Boolean.toString(adjusted || clockVotes.containsKey(player))));
        if (phase == Phase.DEFENSE || phase == Phase.VERDICT) channel.send(player, Message.of(MessageType.TRIAL, nominee));
        if (finalResult != null) {
            history.forEach(line -> channel.send(player, Message.of(MessageType.HISTORY, line)));
            channel.send(player, finalResult);
        }
    }

    private void broadcastState() {
        channel.broadcast(Message.of(MessageType.GAME_STATE, phase.name(),
                String.join(",", alive), Integer.toString(remainingSeconds())));
    }

    public synchronized Phase phase() { return phase; }
    public synchronized Set<String> alive() { return Set.copyOf(alive); }

    public synchronized boolean canChat(String name) {
        return alive.contains(name) && (phase == Phase.DAY_TALK || phase == Phase.VOTE
                || phase == Phase.DEFENSE && nominee.equals(name));
    }

    /**
     * 게임 중 채팅 한 줄을 받을 사람에게만 보낸다. 누구에게 갈지는 보낸 사람의 상태와 지금 단계로 서버가 정한다.
     * - 사망자: 어느 단계든 사망자끼리만 (TEAM_CHAT DEAD). 산 사람에게는 가지 않아 정보가 새지 않는다.
     * - 살아 있는 마피아의 밤: 살아 있는 마피아끼리만 (TEAM_CHAT MAFIA). 누구를 공격할지 맞추는 데 쓴다.
     * - 살아 있는 사람의 낮 토론·투표: 방 전체 (그날 사건이 모양을 바꿀 수 있다).
     * 그 밖에는 거절한다. 보낼 대상 고르기와 보내기를 한 락 안에서 해서, 그 사이 단계·생사가 바뀌지 않는다.
     */
    public synchronized void relayChat(String name, String text) {
        if (!started || !roles.containsKey(name)) throw new IllegalArgumentException("이 판의 참가자가 아닙니다");
        if (!alive.contains(name)) {
            Message line = Message.of(MessageType.TEAM_CHAT, "DEAD", name, text);
            for (String member : roles.keySet()) if (!alive.contains(member)) channel.send(member, line);
            return;
        }
        if (phase == Phase.NIGHT && roles.get(name).team() == Team.MAFIA) {
            Message line = Message.of(MessageType.TEAM_CHAT, "MAFIA", name, text);
            for (String member : alive) if (roles.get(member).team() == Team.MAFIA) channel.send(member, line);
            return;
        }
        if (canChat(name)) { channel.broadcast(events.chat(name, text)); return; }
        throw new IllegalArgumentException("지금은 채팅할 수 없습니다 (낮 토론·투표 중, 밤에는 마피아끼리만)");
    }

    /** 게임 중 채팅 한 줄을 방에 전달할 메시지. 채팅을 중계하는 쪽이 canChat을 통과한 뒤 부른다. */
    public synchronized Message chatMessage(String name, String text) {
        // 입력 중 표시를 만들 때 호출하는 빈 본문은 기록하지 않는다.
        if (!text.isBlank() && canChat(name)) {
            String label=phase==Phase.DEFENSE ? "변론" : phase==Phase.VOTE ? "투표 중" : "토론";
            record(day+"일 · "+label+" · "+name+"  "+text);
        }
        if (phase == Phase.DEFENSE) return Message.of(MessageType.CHAT, name, text);
        return events.chat(name, text);
    }

    public synchronized int remainingSeconds() {
        if (phase == Phase.GAME_END) return 0;
        return (int) Math.max(0, (phaseDeadlineNanos - timer.nowNanos() + 999_999_999L) / 1_000_000_000L);
    }
}
