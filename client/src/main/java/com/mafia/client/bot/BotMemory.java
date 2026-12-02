package com.mafia.client.bot;

import com.mafia.common.model.Phase;
import com.mafia.common.protocol.MessageType;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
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
    private int remainingSeconds;
    private List<String> alive = List.of();
    private String eventCode = "";
    private String eventDescription = "";
    private final Map<String, String> openVotes = new LinkedHashMap<>();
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
        remainingSeconds = 0;
        alive = List.of();
        eventCode = "";
        eventDescription = "";
        disguiseRole = "";
        openVotes.clear();
        recentChats.clear();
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
        remainingSeconds = Math.max(0, seconds);
    }

    synchronized void onGameState(Phase nextPhase, List<String> alivePlayers, int seconds) {
        if (nextPhase != phase) {
            onPhaseChange(nextPhase, seconds);
        } else {
            remainingSeconds = Math.max(0, seconds);
        }
        alive = List.copyOf(alivePlayers);
    }

    synchronized void onEvent(String code, String description) {
        eventCode = code == null ? "" : code;
        eventDescription = description == null ? "" : description;
    }

    synchronized void onVoteCast(String voter, String target) {
        if (voter == null || voter.isBlank()) return;
        openVotes.put(voter, (target == null || target.isBlank()) ? "기권" : target);
    }

    synchronized void onChat(String sender, String text) {
        if (text == null || text.isBlank()) return;
        String entry = "[" + (sender == null || sender.isBlank() ? "???" : sender) + "]: " + text;
        if (recentChats.size() >= MAX_RECENT_CHATS) {
            recentChats.removeFirst();
        }
        recentChats.addLast(entry);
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

    synchronized void recordMyNightAction(MessageType type, String target) {
        if (target == null || target.isBlank()) return;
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
                remainingSeconds,
                alive,
                eventCode,
                eventDescription,
                Map.copyOf(openVotes),
                List.copyOf(recentChats),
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
            String eventCode,
            String eventDescription,
            Map<String, String> openVotes,
            List<String> recentChats,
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
