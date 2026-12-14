package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import com.mafia.common.protocol.MessageType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 봇 인스턴스 1개가 자기 소켓으로 직접 받은 정보만 보관하는 독립 메모리.
 * 어떤 static 필드나 공용 상태도 가지지 않으며, 다른 봇의 비밀 정보에 접근할 수 없다.
 */
final class BotMemory {
    static final int MAX_RECENT_CHATS = 35;
    private static final List<String> MAFIA_DISGUISES = List.of("CITIZEN", "POLICE", "DOCTOR");

    private final String name;
    private final Random random;
    private String role = "";
    private String disguiseRole = "";
    private Phase phase = Phase.WAITING;
    private int phaseRevision;
    private int day;
    private long deadlineNanos;
    private String submittedTarget = "";

    synchronized long remainingMillis() {
        return Math.max(0, (deadlineNanos - System.nanoTime()) / 1_000_000L);
    }

    synchronized void onDeath(String player) {
        event("탈락 "+player);
        alive = alive.stream().filter(p -> !p.equals(player)).toList();
        openVotes.remove(player);
        openVotes.values().removeIf(player::equals);
    }

    // 서버가 먼저 PLAYER_DIED를 전송한다. 실제 제출 대상이 사라진 경우에만 다시 연다.
    synchronized boolean reopenAfterDeparture(MessageType request) {
        if (!actedThisPhase || submittedTarget.isEmpty() || alive.contains(submittedTarget)
                || !alive.contains(name) || BotHarness.actionType(role, phase).filter(request::equals).isEmpty()) {
            return false;
        }
        if (phase == Phase.NIGHT && !myNightActions.isEmpty()) myNightActions.remove(myNightActions.size() - 1);
        actedThisPhase = false;
        submittedTarget = "";
        phaseRevision++;
        return true;
    }
    private List<String> alive = List.of();
    private final Set<String> roster = new LinkedHashSet<>();
    private String eventCode = "";
    private String eventDescription = "";
    private final Map<String, String> openVotes = new LinkedHashMap<>();
    // 최근 대사는 중복 검사에만 사용한다. 모델용 기록은 봇마다 독립적이다.
    private final Deque<String> timeline=new ArrayDeque<>();
    private final Deque<String> older=new ArrayDeque<>();
    private int historyChars, omitted;
    synchronized void event(String value) {
        String row=day+"일/"+phase+" "+value;
        timeline.addLast(row);
        historyChars+=row.length();
        while (historyChars>16000 || timeline.size()>500) {
            String old=timeline.removeFirst();
            historyChars-=old.length();
            omitted++;
            if (old.matches(".*(사망|조사|경찰|보호|마피아|투표 결과|처형|변론).*")) {
                if (older.size()>=16) older.removeFirst();
                older.addLast(old.substring(0,Math.min(120,old.length())));
            }
        }
    }
    private List<String> history() {
        if (omitted==0) return List.copyOf(timeline);
        var lines=new java.util.ArrayList<String>();
        lines.add("오래된 "+omitted+"건 중 주요 발췌");
        lines.addAll(older);
        lines.add("이후 전체 기록");
        lines.addAll(timeline);
        return List.copyOf(lines);
    }

    private final Deque<String> recentChats = new ArrayDeque<>();
    private final List<String> privateHints = new ArrayList<>();
    private final List<String> myNightActions = new ArrayList<>();
    private String lastMyChat = "";
    private int spokenThisDay;
    private boolean actedThisPhase;

    BotMemory(String name) {
        this(name, new Random());
    }

    BotMemory(String name, Random random) {
        this.name = name;
        this.random = random;
    }

    synchronized void resetForNewGame() {
        phase = Phase.WAITING;
        phaseRevision++;
        day = 0;
        deadlineNanos = 0;
        submittedTarget = "";
        role = "";
        alive = List.of();
        roster.clear();
        eventCode = "";
        eventDescription = "";
        disguiseRole = "";
        openVotes.clear();
        recentChats.clear();
        timeline.clear(); older.clear(); historyChars=omitted=0;
        privateHints.clear();
        myNightActions.clear();
        lastMyChat = "";
        spokenThisDay = 0;
        actedThisPhase = false;
    }

    synchronized void setRole(String role) {
        this.role = role == null ? "" : role;
        if ("MAFIA".equals(this.role)) {
            this.disguiseRole = MAFIA_DISGUISES.get(random.nextInt(MAFIA_DISGUISES.size()));
        } else {
            this.disguiseRole = "";
        }
    }

    /** 테스트용: 마피아 위장 역할을 고정한다. */
    synchronized void setDisguiseRole(String disguiseRole) {
        this.disguiseRole = disguiseRole == null ? "" : disguiseRole;
    }

    synchronized String role() {
        return role;
    }

    synchronized void onPhaseChange(Phase nextPhase, int seconds) {
        if (nextPhase != phase) {
            phase = nextPhase;
            phaseRevision++;
            actedThisPhase = false;
            submittedTarget = "";
            if (nextPhase == Phase.DAY_RESULT) {
                day++;
                openVotes.clear();
            } else if (nextPhase == Phase.DAY_TALK) {
                spokenThisDay = 0;
            } else if (nextPhase == Phase.VOTE) {
                openVotes.clear();
            } else if (nextPhase == Phase.NIGHT || nextPhase == Phase.GAME_END) {
                eventCode = "";
                eventDescription = "";
                openVotes.clear();
            }
        }
        event("단계 시작 "+seconds+"초");
        deadlineNanos = System.nanoTime() + Math.max(0, seconds) * 1_000_000_000L;
    }

    synchronized void onGameState(Phase nextPhase, List<String> alivePlayers, int seconds) {
        if (nextPhase != phase) {
            onPhaseChange(nextPhase, seconds);
        } else {
            deadlineNanos = System.nanoTime() + Math.max(0, seconds) * 1_000_000_000L;
        }
        alive = List.copyOf(alivePlayers);
        roster.addAll(alivePlayers);
    }

    synchronized void onEvent(String code, String description) {
        event("사건 "+description);
        eventCode = code == null ? "" : code;
        eventDescription = description == null ? "" : description;
    }

    synchronized void onVoteCast(String voter, String target) {
        if (voter == null || voter.isBlank()) return;
        event("공개 투표 "+voter+" → "+target);
        openVotes.put(voter, (target == null || target.isBlank()) ? "기권" : target);
    }

    synchronized void onChat(String sender, String text) {
        if (text == null || text.isBlank()) return;
        String entry = "[" + (sender == null || sender.isBlank() ? "???" : sender) + "]: " + text;
        if (recentChats.size() >= MAX_RECENT_CHATS) {
            recentChats.removeFirst();
        }
        recentChats.addLast(entry);
        event(entry);
    }

    synchronized void onSystemChat(String text) {
        if (text == null || text.isBlank()) return;
        if (text.contains("목격:") || text.contains("마피아가 아닙니다") || text.contains("구했습니다")
                || text.contains("살렸습니다")) {
            privateHints.add(text);
        }
    }

    synchronized void onPoliceResult(String target, boolean isMafia) {
        if (target == null || target.isBlank()) return;
        privateHints.add("경찰 조사 결과: " + target + "님은 " + (isMafia ? "마피아입니다." : "마피아가 아닙니다."));
    }

    synchronized void recordSubmittedAction(MessageType type, String target) {
        if (target == null || target.isBlank()) return;
        submittedTarget = target;
        String label = switch (type) {
            case MAFIA_ATTACK -> "공격";
            case POLICE_CHECK -> "조사";
            case DOCTOR_HEAL -> "보호";
            default -> "";
        };
        if (!label.isEmpty()) {
            myNightActions.add((day + 1) + "일차 밤: " + target + "님을 " + label + "함");
        }
    }

    synchronized boolean markActedIfPending(int expectedRevision) {
        if (phaseRevision != expectedRevision || actedThisPhase) return false;
        actedThisPhase = true;
        return true;
    }

    synchronized void recordMyChat(String text) {
        lastMyChat = text;
        spokenThisDay++;
    }

    synchronized boolean isOwnMaskedEcho(String text) {
        return !lastMyChat.isEmpty() && text != null && text.startsWith(lastMyChat);
    }

    synchronized boolean isStillInRevision(int expectedRevision) {
        return phaseRevision == expectedRevision && alive.contains(name);
    }

    synchronized Snapshot snapshot() {
        return new Snapshot(
                name,
                role,
                disguiseRole,
                phase,
                phaseRevision,
                day,
                (int) ((remainingMillis() + 999) / 1000),
                alive,
                List.copyOf(roster),
                eventCode,
                eventDescription,
                Map.copyOf(openVotes),
                List.copyOf(recentChats),history(),
                List.copyOf(privateHints),
                List.copyOf(myNightActions),
                lastMyChat,
                spokenThisDay,
                actedThisPhase
        );
    }

    record Snapshot(
            String name,
            String role,
            String disguiseRole,
            Phase phase,
            int phaseRevision,
            int day,
            int remainingSeconds,
            List<String> alive,
            List<String> roster,
            String eventCode,
            String eventDescription,
            Map<String, String> openVotes,
            List<String> recentChats,List<String> history,
            List<String> privateHints,
            List<String> myNightActions,
            String lastMyChat,
            int spokenThisDay,
            boolean actedThisPhase
    ) {
        boolean isStorm() {
            return "STORM".equals(eventCode);
        }

        boolean isMasquerade() {
            return "MASQUERADE".equals(eventCode);
        }

        boolean isAlive() {
            return alive.contains(name);
        }
    }
}
