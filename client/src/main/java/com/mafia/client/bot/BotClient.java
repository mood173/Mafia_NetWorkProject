package com.mafia.client.bot;

import com.mafia.client.net.MessageListener;
import com.mafia.client.net.SocketConnection;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageCodec;
import com.mafia.common.protocol.MessageType;
import com.mafia.common.protocol.Rejection;
import com.mafia.common.protocol.RejectCode;

import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 실제 TCP로 접속하는 봇 플레이어.
 * 이름은 "방번호-순번"(예: 101-1)이며 로그인 → 지정한 방 입장 → 자동 준비를 한다.
 * 각 인스턴스는 완전히 독립된 BotMemory만 보유하며, 자기 소켓으로 받은 메시지만 기반으로 행동한다.
 * GEMINI_API_KEY가 있으면 마피아 룰 하네스 + Gemini 무료 API로 토론·밤 능력·투표를 수행하고,
 * 키 미설정·호출 실패 시 개인별 추리와 발언 초안을 사용한다.
 */
public final class BotClient implements MessageListener, AutoCloseable {
    private final Random random = new Random();
    private BotDecisionEngine brain = new BotDecisionEngine(random, BotPersonality.ANALYST);
    private String currentTurn = "";
    private BotDecisionEngine.Plan proposal;
    private String submittedLine;
    private LlmBotStrategy.Choice pendingChoice;
    private com.mafia.common.model.MatchRules rules = com.mafia.common.model.MatchRules.CLASSIC;
    private String nominee = "";
    private boolean timeResponded, clockClosed;

    private final String name;
    private final int roomId;
    private final String code;
    private final SocketConnection connection = new SocketConnection(new MessageCodec());
    private final CountDownLatch stopped = new CountDownLatch(1);
    private final CountDownLatch roleReceived = new CountDownLatch(1);
    private final BotMemory memory;
    private final LlmBotStrategy strategy;
    private final BotSpeakScheduler speakScheduler;
    private final ScheduledExecutorService worker;
    private final AtomicInteger rejections = new AtomicInteger();
    private final CountDownLatch admission = new CountDownLatch(1);
    private volatile boolean joined; // 수신 스레드에서만 읽고 쓴다.

    public BotClient(int roomId, int number) {
        this(roomId, number, "", new BotSpeakScheduler());
    }

    /** code가 있으면 비공개방 코드로 입장한다. 이름은 여전히 방번호-순번. */
    public BotClient(int roomId, int number, String code) {
        this(roomId, number, code, new BotSpeakScheduler());
    }

    /** 같은 방의 봇들이 발언 타이밍(성격·호출 간격)만 조율할 때 사용하는 생성자. */
    public BotClient(int roomId, int number, String code, BotSpeakScheduler speakScheduler) {
        this(roomId, number, code, speakScheduler, LlmBotStrategy.createDefault(new Random()));
    }

    BotClient(int roomId, int number, String code, BotSpeakScheduler speakScheduler, LlmBotStrategy strategy) {
        this.roomId = roomId;
        this.code = code;
        this.name = roomId + "-" + number;
        this.memory = new BotMemory(this.name);
        this.strategy = strategy;
        this.speakScheduler = speakScheduler == null ? new BotSpeakScheduler() : speakScheduler;
        this.worker = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "bot-worker-" + this.name);
            t.setDaemon(true);
            return t;
        });
        this.speakScheduler.register(this.name);
        connection.setListener(this);
    }

    boolean awaitAdmission(long millis) throws InterruptedException {
        return admission.await(millis, TimeUnit.MILLISECONDS) && joined && stopped.getCount() != 0;
    }

    public String name() { return name; }

    /** 서버가 개인 메시지로 보낸 직업. 받기 전에는 빈 문자열. */
    public String role() { return memory.role(); }

    /** 테스트 검증용: 이 봇 인스턴스만의 독립 메모리 스냅샷. */
    BotMemory.Snapshot memorySnapshot() { return memory.snapshot(); }

    public void connect(String host, int port) throws IOException {
        connection.connect(host, port);
        connection.send(Message.of(MessageType.LOGIN, name));
    }

    @Override
    public void onMessage(Message message) {
        switch (message.type()) {
            case LOGIN_OK -> connection.send(Message.of(MessageType.JOIN_BOT, Integer.toString(roomId), code));
            case ROOM_LEFT -> close();
            case ROOM_STATE -> {
                boolean inRoom = Arrays.stream(message.field(4).split(",")).anyMatch(e -> e.startsWith(name + ":"));
                if (inRoom && !joined) {
                    joined = true;
                    log(roomId + "번 방 입장, 준비 완료 전송");
                    connection.send(Message.of(MessageType.READY, "true"));
                    admission.countDown();
                }
            }
            case RULES -> rules=com.mafia.common.model.MatchRules.parse(message.field(0));
            case TRIAL -> {
                nominee=message.field(0);
                memory.event("후보 "+nominee);
            }
            case CLOCK_STATE -> {
                clockClosed=Boolean.parseBoolean(message.field(0));
                if (clockClosed) timeResponded=true;
            }
            case TIME_BALLOT -> {
                var now=memory.snapshot();
                if (!timeResponded && now.isAlive() && now.phase()==Phase.DAY_TALK
                        && brain.wantsTime(message.field(0),now.remainingSeconds())) {
                    timeResponded=true;
                    String sign=message.field(0);
                    worker.schedule(() -> {
                        synchronized (connection) {
                            if (!clockClosed && memory.isStillInRevision(now.phaseRevision()) && memory.remainingMillis()>300)
                                connection.send(Message.of(MessageType.TIME_BALLOT,sign));
                        }
                    },300+random.nextInt(700),TimeUnit.MILLISECONDS);
                }
            }
            case GAME_START -> {
                memory.resetForNewGame();
                brain = new BotDecisionEngine(random, speakScheduler.nextPersonality());
                brain.configure(rules);
                nominee="";
                clearProposal();
            }
            case ROLE -> {
                memory.setRole(message.field(0));
                log("직업 배정 완료");
                roleReceived.countDown();
            }
            case PHASE_CHANGE -> {
                Phase next = Phase.valueOf(message.field(0));
                clearProposal();
                memory.onPhaseChange(next, parseSeconds(message.field(1)));
                if (next == Phase.DAY_RESULT) {
                    timeResponded=clockClosed=false;
                    brain.beginDay(memory.snapshot().day());
                }
            }
            case PLAYER_DIED -> memory.onDeath(message.field(0));
            case EVENT -> {
                memory.onEvent(message.field(0), message.field(1));
                log("사건 수신: " + message.field(0));
            }
            case NIGHT_RESULT -> { memory.event("밤 사망 "+message.field(0)); brain.night(message.field(0)); }
            case VOTE_RESULT -> { memory.event("투표 결과 "+message.fields()); brain.voteResult(message.field(0), message.field(1)); }
            case VOTE_CAST -> {
                memory.onVoteCast(message.field(0), message.field(1));
                brain.vote(memory.snapshot().day(), message.field(0), message.field(1));
                reconsider();
            }
            case CHAT -> {
                String body=message.field(1).replaceFirst("^(@[^ ]+ )「[^」]*」 *", "$1");
                memory.onChat(message.field(0), message.field(1));
                var s = memory.snapshot();
                if (s.phase()==Phase.DEFENSE && !name.equals(nominee) && message.field(0).equals(nominee))
                    brain.hearDefense(s,nominee,body);
                if (s.phase() == Phase.DAY_TALK || s.phase() == Phase.VOTE) {
                    clearProposal();
                    brain.hear(s, message.field(0), body);
                    reconsider();
                }
            }
            case TALK_POLL -> offer(message);
            case TALK_GRANT -> respond(message);
            case TALK_SENT -> {
                if (message.field(0).equals(currentTurn) && proposal != null && submittedLine != null) {
                    memory.recordMyChat(submittedLine);
                    brain.delivered(memory.snapshot(), pendingChoice.plan(), submittedLine);
                    brain.rememberChoice(memory.snapshot(),pendingChoice);
                    log("TALK 전송 확인 "+pendingChoice.source());
                    clearProposal();
                }
            }
            case SYSTEM_CHAT -> {
                memory.event("서버 안내 "+message.field(0));
                memory.onSystemChat(message.field(0));
                brain.hint(message.field(0));
            }
            case POLICE_RESULT -> {
                boolean mafia = Boolean.parseBoolean(message.field(1));
                memory.event("개인 조사 결과 "+message.field(0)+(mafia?" 마피아":" 비마피아"));
                memory.onPoliceResult(message.field(0), mafia);
                brain.investigate(memory.snapshot().day() + 1, message.field(0), mafia);
            }
            case GAME_STATE -> handleGameState(message);
            case GAME_END -> {
                memory.onPhaseChange(Phase.GAME_END, 0);
                if (strategy.isLlmEnabled()) log("클라이언트 누적 " + GeminiClient.WINDOW.summary());
                // 판이 끝나도 방에 남는다. 서버가 방을 대기 상태로 돌리므로 바로 다시 준비해 다음 판을 기다린다.
                log("게임 종료 (" + message.field(0) + " 승리), 다시 준비 전송");
                connection.send(Message.of(MessageType.READY, "true"));
            }
            case ERROR -> {
                log("서버 거절: " + message.field(0));
                // 로그인·입장 단계의 거절은 다시 시도할 방법이 없으므로 종료한다.
                if (!joined) close();
                else {
                    rejections.incrementAndGet();
                    Rejection error = Rejection.from(message);
                    if (error.code() == RejectCode.INVALID_TARGET) {
                        for (MessageType request : MessageType.gameCommands()) {
                            if (error.isAbout(request) && memory.reopenAfterDeparture(request)) {
                                submit(memory.snapshot().phaseRevision(), Optional.empty());
                            }
                        }
                    }
                }
            }
            default -> { }
        }
    }

    private void clearProposal() {
        currentTurn = "";
        proposal = null;
        submittedLine = null;
        pendingChoice = null;
    }

    private void offer(Message m) {
        BotMemory.Snapshot s = memory.snapshot();
        if (s.phase() != Phase.DAY_TALK || !s.isAlive() || s.remainingSeconds() <= 1) return;
        clearProposal();
        currentTurn = m.field(0);
        proposal = brain.plan(s, m.field(1));
        if (strategy.isLlmEnabled() && proposal.score()==0 && "HUMAN".equals(m.field(1)))
            proposal=new BotDecisionEngine.Plan(SpeechIntent.STAY_SILENT,"",20,"",brain.context(s));
        if (proposal.score() > 0)
            connection.send(Message.of(MessageType.TALK_BID, currentTurn, Integer.toString(proposal.score())));
    }

    private void respond(Message m) {
        if (!currentTurn.equals(m.field(0)) || proposal == null || worker.isShutdown()) return;
        var plan = proposal;
        var s = memory.snapshot();
        long budget = Math.min(parseSeconds(m.field(1)), memory.remainingMillis() - 650);
        if (budget <= 0) return;
        String report=strategy.isLlmEnabled()?brain.modelReport(s):"";
        worker.schedule(() -> sendLine(plan,s.phaseRevision(),LlmBotStrategy.Choice.local(plan,"LOCAL_TIMEOUT")),
                budget,TimeUnit.MILLISECONDS);
        worker.execute(() -> {
            var choice=strategy.choose(s,plan,report,budget-100);
            sendLine(plan,s.phaseRevision(),choice);
        });
    }

    private void sendLine(BotDecisionEngine.Plan plan, int revision, LlmBotStrategy.Choice choice) {
        synchronized (connection) {
            if (proposal != plan || submittedLine != null || worker.isShutdown()
                    || !memory.isStillInRevision(revision) || memory.remainingMillis() <= 250) return;
            pendingChoice=brain.consistent(memory.snapshot(),choice)?choice:LlmBotStrategy.Choice.local(plan,"LOCAL_CONFLICT");
            submittedLine = BotHarness.validateChat(pendingChoice.plan().line(), memory.snapshot()).orElse("");
            if (submittedLine.isEmpty()) log("TALK 보류 "+pendingChoice.source());
            connection.send(Message.of(MessageType.TALK_LINE, currentTurn, submittedLine));
        }
    }

    private void handleGameState(Message message) {
        Phase phase = Phase.valueOf(message.field(0));
        List<String> alive = message.field(1).isEmpty() ? List.of() : List.of(message.field(1).split(","));
        int remaining = parseSeconds(message.field(2));
        memory.onGameState(phase, alive, remaining);

        BotMemory.Snapshot snap = memory.snapshot();
        if (!snap.isAlive()) return;
        if (phase == Phase.NIGHT || phase == Phase.VOTE) scheduleAction(snap);
        if ((phase==Phase.DEFENSE && name.equals(nominee))
                || (phase==Phase.VERDICT && !name.equals(nominee))) {
            scheduleTrial(snap,nominee);
        }
    }

    private void reconsider() {
        var s=memory.snapshot();
        if (!rules.revote() || s.phase()!=Phase.VOTE || !s.isAlive() || !s.actedThisPhase()
                || memory.remainingMillis()<6000) return;
        brain.newVote(s).ifPresent(target -> {
            brain.changedTo(target);
            sendAction(Message.of(MessageType.VOTE,target));
        });
    }

    private void scheduleTrial(BotMemory.Snapshot s,String candidate) {
        boolean speaking=s.phase()==Phase.DEFENSE;
        long left=memory.remainingMillis();
        boolean local=!speaking && brain.convict(s,candidate);
        Message fallback=speaking ? Message.of(MessageType.CHAT,brain.defend(s))
                : Message.of(MessageType.VERDICT,local?"YES":"NO");
        boolean ask=strategy.isLlmEnabled() && left>2900
                && (speaking || brain.forcedVerdict(s,candidate).isEmpty());
        long delay=Math.min(Math.max(0,left-400),650+random.nextInt(1350));
        long budget=Math.min(3500,left-850);
        worker.schedule(() -> sendTrial(s,fallback),ask?budget+250:delay,TimeUnit.MILLISECONDS);
        if (!ask) return;
        String context=brain.context(s);
        worker.execute(() -> {
            if (!memory.isStillInRevision(s.phaseRevision())) return;
            Message result=speaking ? strategy.defense(s,fallback.field(0),context,budget)
                    .map(v -> Message.of(MessageType.CHAT,v)).orElse(fallback)
                    : strategy.verdict(s,candidate,context,local,budget)
                    .map(v -> Message.of(MessageType.VERDICT,v?"YES":"NO")).orElse(fallback);
            if (memory.isStillInRevision(s.phaseRevision()))
                worker.schedule(() -> sendTrial(s,result), Math.max(0,delay-(left-memory.remainingMillis())),TimeUnit.MILLISECONDS);
        });
    }

    private void sendTrial(BotMemory.Snapshot s,Message result) {
        synchronized (connection) {
            if (!worker.isShutdown() && memory.isStillInRevision(s.phaseRevision()) && memory.remainingMillis()>0
                    && memory.markActedIfPending(s.phaseRevision())) connection.send(result);
        }
    }

    private void scheduleAction(BotMemory.Snapshot snap) {
        if (snap.actedThisPhase()) return;
        if (BotHarness.actionType(snap.role(), snap.phase()).isEmpty()) return;
        if (BotHarness.validTargets(snap.name(), snap.role(), snap.phase(), snap.alive()).isEmpty()) return;

        int revision = snap.phaseRevision();
        long remaining = memory.remainingMillis();
        if (!strategy.isLlmEnabled() || remaining <= 3000) {
            submit(revision, Optional.empty());
            return;
        }
        if (worker.isShutdown()) return;
        // HTTP 응답이 늦어도 다른 작업 스레드에서 한 번만 제출한다.
        worker.schedule(() -> submit(revision, Optional.empty()), remaining - 600, TimeUnit.MILLISECONDS);
        worker.schedule(() -> {
            BotMemory.Snapshot latest = memory.snapshot();
            if (latest.phaseRevision() != revision || !latest.isAlive() || latest.actedThisPhase()) return;
            long budget = memory.remainingMillis();
            List<String> candidates;
            String context;
            synchronized (connection) {
                if (!memory.isStillInRevision(revision)) return;
                candidates = brain.targets(latest);
                context = brain.context(latest);
            }
            var result = candidates.size() == 1 || budget <= 3000 ? Optional.<Message>empty()
                    : strategy.decideAction(latest, budget, candidates, context);
            submit(revision, result);
        }, speakScheduler.nextActionDelayMillis(name), TimeUnit.MILLISECONDS);
    }

    private void submit(int revision, Optional<Message> proposed) {
        // SocketConnection의 수신 콜백과 같은 잠금으로 단계 변경과 전송을 직렬화한다.
        synchronized (connection) {
            BotMemory.Snapshot now = memory.snapshot();
            if (worker.isShutdown() || now.phaseRevision() != revision || now.actedThisPhase()
                    || !now.isAlive() || memory.remainingMillis() == 0) return;
            List<String> candidates = brain.targets(now);
            if (candidates.isEmpty()) return;
            String target = proposed.map(m -> m.field(0)).filter(candidates::contains)
                    .orElseGet(() -> brain.fallbackTarget(now, candidates));
            var type = BotHarness.actionType(now.role(), now.phase());
            if (type.isPresent() && memory.markActedIfPending(revision)) {
                log("행동 판단 "+(proposed.filter(p -> target.equals(p.field(0))).isPresent()?"MODEL"
                        : candidates.size()==1?"FIXED_TARGET":"LOCAL"));
                sendAction(Message.of(type.get(), target));
            }
        }
    }

    private void sendAction(Message action) {
        if (action.type() == MessageType.VOTE) brain.voted(action.field(0));
        if (action.type() == MessageType.MAFIA_ATTACK) brain.attacked(action.field(0));
        if (action.type() == MessageType.DOCTOR_HEAL)
            brain.protect(memory.snapshot().day() + 1, action.field(0));
        memory.recordSubmittedAction(action.type(), action.field(0));
        log("행동 제출");
        connection.send(action);
    }

    private static int parseSeconds(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    @Override
    public void onDisconnected() {
        log("연결 종료");
        speakScheduler.unregister(name);
        worker.shutdownNow();
        stopped.countDown();
        admission.countDown();
    }

    /** 방에 들어간 뒤 서버가 거절한 행동 수. 봇이 규칙에 맞게 행동하는지 확인할 때 쓴다. */
    public int rejections() { return rejections.get(); }

    public boolean awaitRole(long millis) throws InterruptedException {
        return roleReceived.await(millis, TimeUnit.MILLISECONDS);
    }

    public boolean awaitStopped(long millis) throws InterruptedException {
        return stopped.await(millis, TimeUnit.MILLISECONDS);
    }

    @Override
    public void close() {
        speakScheduler.unregister(name);
        worker.shutdownNow();
        connection.close();
        stopped.countDown();
        admission.countDown();
    }

    private void log(String text) {
        System.out.println("[봇 " + name + "] " + text);
    }
}
