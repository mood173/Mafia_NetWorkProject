package com.mafia.client.bot;

import com.mafia.client.net.MessageListener;
import com.mafia.client.net.SocketConnection;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageCodec;
import com.mafia.common.protocol.MessageType;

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
 * 키 미설정·할당량 초과·타임아웃·검증 실패 시 즉시 RandomBotStrategy로 폴백한다.
 */
public final class BotClient implements MessageListener, AutoCloseable {
    private static final long TALK_POLL_INTERVAL_MS = 1_000L;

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
    private boolean joined; // 수신 스레드에서만 읽고 쓴다.

    public BotClient(int roomId, int number) {
        this(roomId, number, "", new BotSpeakScheduler());
    }

    /** code가 있으면 비공개방 코드로 입장한다. 이름은 여전히 방번호-순번. */
    public BotClient(int roomId, int number, String code) {
        this(roomId, number, code, new BotSpeakScheduler());
    }

    /** 같은 방의 봇들이 발언 타이밍(라운드 로빈·호출 간격)만 조율할 때 사용하는 생성자. */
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
        this.worker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "bot-worker-" + this.name);
            t.setDaemon(true);
            return t;
        });
        this.speakScheduler.register(this.name);
        connection.setListener(this);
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
            case LOGIN_OK -> connection.send(code.isEmpty()
                    ? Message.of(MessageType.JOIN_ROOM, Integer.toString(roomId))
                    : Message.of(MessageType.JOIN_PRIVATE, code));
            case ROOM_STATE -> {
                boolean inRoom = Arrays.stream(message.field(4).split(",")).anyMatch(e -> e.startsWith(name + ":"));
                if (inRoom && !joined) {
                    joined = true;
                    log(roomId + "번 방 입장, 준비 완료 전송");
                    connection.send(Message.of(MessageType.READY, "true"));
                }
            }
            case GAME_START -> {
                memory.resetForNewGame();
                speakScheduler.resetForNewGame();
            }
            case ROLE -> {
                memory.setRole(message.field(0));
                log("직업 " + memory.role());
                roleReceived.countDown();
            }
            case PHASE_CHANGE -> {
                Phase next = Phase.valueOf(message.field(0));
                memory.onPhaseChange(next, parseSeconds(message.field(1)));
            }
            case EVENT -> {
                memory.onEvent(message.field(0), message.field(1));
                log("사건 수신: " + message.field(0));
            }
            case VOTE_CAST -> memory.onVoteCast(message.field(0), message.field(1));
            case CHAT -> handleChat(message.field(0), message.field(1));
            case SYSTEM_CHAT -> memory.onSystemChat(message.field(0));
            case POLICE_RESULT -> memory.onPoliceResult(message.field(0), Boolean.parseBoolean(message.field(1)));
            case GAME_STATE -> handleGameState(message);
            case GAME_END -> {
                memory.onPhaseChange(Phase.GAME_END, 0);
                // 판이 끝나도 방에 남는다. 서버가 방을 대기 상태로 돌리므로 바로 다시 준비해 다음 판을 기다린다.
                log("게임 종료 (" + message.field(0) + " 승리), 다시 준비 전송");
                connection.send(Message.of(MessageType.READY, "true"));
            }
            case ERROR -> {
                log("서버 거절: " + message.field(0));
                // 로그인·입장 단계의 거절은 다시 시도할 방법이 없으므로 종료한다.
                if (!joined) close();
                else rejections.incrementAndGet();
            }
            default -> { }
        }
    }

    private void handleChat(String sender, String text) {
        memory.onChat(sender, text);
        BotMemory.Snapshot snap = memory.snapshot();
        if (snap.phase() != Phase.DAY_TALK) return;
        // 등록된 봇이 보낸 채팅이 아니면(사용자 채팅) 반응형 발언권을 열어 대화가 이어지게 한다.
        boolean fromBot = speakScheduler.isRegisteredBot(sender)
                || ("???".equals(sender) && memory.isOwnMaskedEcho(text));
        if (!fromBot) {
            speakScheduler.onUserChat(sender, text);
        }
    }

    private void handleGameState(Message message) {
        Phase phase = Phase.valueOf(message.field(0));
        List<String> alive = message.field(1).isEmpty() ? List.of() : List.of(message.field(1).split(","));
        int remaining = parseSeconds(message.field(2));
        memory.onGameState(phase, alive, remaining);

        BotMemory.Snapshot snap = memory.snapshot();
        if (!snap.isAlive()) {
            speakScheduler.skipTurnIfCurrent(name);
            return;
        }
        if (phase == Phase.NIGHT || phase == Phase.VOTE) {
            scheduleAction(snap);
        } else if (phase == Phase.DAY_TALK && strategy.isLlmEnabled() && remaining > 2) {
            speakScheduler.onDayTalkStarted(snap.day());
            scheduleDayTalk(snap.phaseRevision());
        }
    }

    private void scheduleAction(BotMemory.Snapshot snap) {
        if (snap.actedThisPhase()) return;
        if (BotHarness.actionType(snap.role(), snap.phase()).isEmpty()) return;
        if (BotHarness.validTargets(snap.name(), snap.role(), snap.phase(), snap.alive()).isEmpty()) return;

        int expectedRevision = snap.phaseRevision();
        // API 키 미설정(즉시 랜덤 폴백)이거나 제한 시간이 3초 이하로 매우 짧은 경우 지연 없이 즉시 전송
        if (!strategy.isLlmEnabled() || snap.remainingSeconds() <= 3) {
            if (!memory.markActedIfPending(expectedRevision)) return;
            strategy.decideAction(snap).ifPresent(this::sendAction);
            return;
        }

        long staggerMs = speakScheduler.nextActionDelayMillis(name);
        if (worker.isShutdown()) return;
        worker.schedule(() -> {
            if (!memory.isStillInRevision(expectedRevision)) return;
            BotMemory.Snapshot latest = memory.snapshot();
            if (latest.actedThisPhase()) return;
            speakScheduler.recordApiCall();
            Optional<Message> action = strategy.decideAction(latest);
            if (action.isPresent() && memory.isStillInRevision(expectedRevision)
                    && memory.markActedIfPending(expectedRevision)) {
                sendAction(action.get());
            }
        }, staggerMs, TimeUnit.MILLISECONDS);
    }

    private void scheduleDayTalk(int expectedRevision) {
        if (worker.isShutdown()) return;
        worker.schedule(() -> runDayTalkStep(expectedRevision), TALK_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
    }

    private void runDayTalkStep(int expectedRevision) {
        if (worker.isShutdown() || !memory.isStillInRevision(expectedRevision)) return;
        BotMemory.Snapshot latest = memory.snapshot();
        if (latest.phase() != Phase.DAY_TALK || !latest.isAlive()) {
            speakScheduler.skipTurnIfCurrent(name);
            return;
        }
        if (speakScheduler.tryAcquireSpeakTurn(name, latest.isStorm())) {
            Optional<Message> chat = strategy.decideChat(latest);
            if (chat.isPresent() && memory.isStillInRevision(expectedRevision)) {
                String text = chat.get().field(0);
                memory.recordMyChat(text);
                log("토론 발언: " + text);
                connection.send(chat.get());
            }
        }
        if (!worker.isShutdown() && memory.isStillInRevision(expectedRevision)) {
            worker.schedule(() -> runDayTalkStep(expectedRevision), TALK_POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void sendAction(Message action) {
        memory.recordMyNightAction(action.type(), action.field(0));
        log(action.type() + " → " + action.field(0));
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
    }

    private void log(String text) {
        System.out.println("[봇 " + name + "] " + text);
    }
}
