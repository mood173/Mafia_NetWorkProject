package com.mafia.client.bot;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * 봇들의 발언 순서(라운드 로빈)와 전역 API 호출 간격만 조율하는 타이밍 전용 스케줄러.
 * 직업, 힌트, 채팅 내용 등 게임 비밀 정보는 일절 받지 않는다.
 *
 * 토론 호출 정책:
 * - 낮 토론 시작 시 초반 자율 발언 2회(INITIAL_OPENING_SPEAKS)를 봇들이 돌아가며 수행하고 대기한다.
 * - 이후 사용자(비-봇)가 채팅을 칠 때마다 반응형 발언권(최대 2회)을 열어 횟수 제한 없이 대화를 이어간다.
 * - 봇끼리의 채팅으로는 반응형 발언권이 열리지 않아 무한 루프 API 폭주를 차단한다.
 */
public final class BotSpeakScheduler {
    static final int INITIAL_OPENING_SPEAKS = 2;
    static final int REACTIVE_REPLIES_PER_USER_CHAT = 2;
    static final long NORMAL_SPEAK_COOLDOWN_MS = 4_000L;
    static final long STORM_SPEAK_COOLDOWN_MS = 2_000L;
    static final long REACTIVE_COOLDOWN_MS = 2_000L;
    static final long STORM_REACTIVE_COOLDOWN_MS = 1_200L;
    static final long MIN_GLOBAL_API_GAP_MS = 1_000L;
    static final long ACTION_STAGGER_BASE_MS = 500L;
    static final long ACTION_STAGGER_STEP_MS = 250L;
    static final long ACTION_STAGGER_MAX_MS = 1_500L;
    private static final long USER_CHAT_DEDUP_MS = 1_500L;

    private final LongSupplier clockMillis;
    private final List<String> ring = new ArrayList<>();
    private int nextIndex;
    private int currentTalkDay = -1;
    private int remainingOpeningSpeaks;
    private int pendingReactiveReplies;
    private String lastUserChatKey = "";
    private long lastUserChatMillis = Long.MIN_VALUE;
    private long lastSpeakMillis = Long.MIN_VALUE;
    private long lastApiCallMillis = Long.MIN_VALUE;

    public BotSpeakScheduler() {
        this(System::currentTimeMillis);
    }

    BotSpeakScheduler(LongSupplier clockMillis) {
        this.clockMillis = clockMillis;
    }

    public synchronized void register(String botName) {
        if (botName != null && !ring.contains(botName)) {
            ring.add(botName);
        }
    }

    public synchronized void unregister(String botName) {
        int removed = ring.indexOf(botName);
        if (removed < 0) return;
        ring.remove(removed);
        if (ring.isEmpty()) {
            nextIndex = 0;
        } else if (removed < nextIndex) {
            nextIndex--;
        } else if (nextIndex >= ring.size()) {
            nextIndex = 0;
        }
    }

    /** 등록된 봇 닉네임인지 확인한다 (사용자 채팅과 봇 채팅을 구분하는 용도). */
    public synchronized boolean isRegisteredBot(String sender) {
        return sender != null && ring.contains(sender);
    }

    /** 낮 토론이 새로 시작되면 그날의 초반 자율 발언(2회)을 1회만 초기화한다. */
    public synchronized void onDayTalkStarted(int day) {
        if (day == currentTalkDay) return;
        currentTalkDay = day;
        remainingOpeningSpeaks = INITIAL_OPENING_SPEAKS;
        pendingReactiveReplies = 0;
        lastUserChatKey = "";
    }

    /** 새 게임 시작 시 일차 추적 상태를 초기화한다. */
    public synchronized void resetForNewGame() {
        currentTalkDay = -1;
        remainingOpeningSpeaks = 0;
        pendingReactiveReplies = 0;
        lastUserChatKey = "";
    }

    /**
     * 사용자(비-봇)가 채팅을 쳤음을 알린다.
     * 같은 방의 여러 봇이 동일 메시지를 각자 받아 호출하므로 짧은 시간 내 동일 메시지는 1회만 반영한다.
     */
    public synchronized void onUserChat(String sender, String text) {
        long now = clockMillis.getAsLong();
        String key = (sender == null ? "" : sender) + "|" + (text == null ? "" : text);
        if (key.equals(lastUserChatKey) && lastUserChatMillis != Long.MIN_VALUE
                && now - lastUserChatMillis < USER_CHAT_DEDUP_MS) {
            return;
        }
        lastUserChatKey = key;
        lastUserChatMillis = now;
        pendingReactiveReplies = REACTIVE_REPLIES_PER_USER_CHAT;
    }

    /**
     * 낮 토론 발언권을 라운드 로빈 + 쿨다운으로 부여한다.
     * 사용자 채팅에 대한 반응형 발언권이 있으면 우선 부여하고, 없으면 초반 자율 발언(2회) 내에서 부여한다.
     */
    public synchronized boolean tryAcquireSpeakTurn(String botName, boolean storm) {
        if (botName == null) return false;
        if (!ring.contains(botName)) ring.add(botName);
        boolean reactive = pendingReactiveReplies > 0;
        boolean opening = !reactive && remainingOpeningSpeaks > 0;
        if (!reactive && !opening) {
            return false;
        }
        long now = clockMillis.getAsLong();
        long cooldown;
        if (reactive) {
            cooldown = storm ? STORM_REACTIVE_COOLDOWN_MS : REACTIVE_COOLDOWN_MS;
        } else {
            cooldown = storm ? STORM_SPEAK_COOLDOWN_MS : NORMAL_SPEAK_COOLDOWN_MS;
        }
        if (lastSpeakMillis != Long.MIN_VALUE && now - lastSpeakMillis < cooldown) {
            return false;
        }
        if (lastApiCallMillis != Long.MIN_VALUE && now - lastApiCallMillis < MIN_GLOBAL_API_GAP_MS) {
            return false;
        }
        if (!ring.get(nextIndex).equals(botName)) {
            return false;
        }
        if (reactive) {
            pendingReactiveReplies--;
        } else {
            remainingOpeningSpeaks--;
        }
        lastSpeakMillis = now;
        lastApiCallMillis = now;
        nextIndex = (nextIndex + 1) % ring.size();
        return true;
    }

    /** 현재 차례인 봇이 죽어 말할 수 없을 때 다음 봇으로 순서를 넘긴다. */
    public synchronized void skipTurnIfCurrent(String botName) {
        if (ring.isEmpty()) return;
        if (ring.get(nextIndex).equals(botName)) {
            nextIndex = (nextIndex + 1) % ring.size();
        }
    }

    /** 밤 능력·투표 시작 시 여러 봇이 동시에 API를 호출하지 않도록 0.5~1.5초 범위로 분산 지연을 계산한다. */
    public synchronized long nextActionDelayMillis(String botName) {
        if (botName == null) return ACTION_STAGGER_BASE_MS;
        int idx = ring.indexOf(botName);
        if (idx < 0) {
            ring.add(botName);
            idx = ring.size() - 1;
        }
        long delay = ACTION_STAGGER_BASE_MS + (idx * ACTION_STAGGER_STEP_MS);
        return Math.min(delay, ACTION_STAGGER_MAX_MS);
    }

    /** 밤/투표 등 비발언 LLM API 호출 시각을 기록한다. */
    public synchronized void recordApiCall() {
        lastApiCallMillis = clockMillis.getAsLong();
    }
}
