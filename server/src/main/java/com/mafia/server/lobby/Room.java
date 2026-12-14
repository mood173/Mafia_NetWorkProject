package com.mafia.server.lobby;

import com.mafia.common.model.Phase;
import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageType;
import com.mafia.server.game.GameSession;
import com.mafia.server.game.RoomChannel;
import com.mafia.server.net.Session;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * 방 하나: 참가자(입장 순서 = 방장 순서), 준비 상태, 진행 중인 판.
 * 상태 변경은 RoomService 락 안에서만 한다.
 * RoomChannel 메서드(players/broadcast/send)는 락을 잡지 않는다.
 * GameSession이 자기 락을 잡은 채 타이머 스레드에서 호출하기 때문이다.
 */
public final class Room implements RoomChannel {
    private final int id;
    private final String title;
    private final boolean privateRoom;
    private final String code;
    private final CopyOnWriteArrayList<Session> members = new CopyOnWriteArrayList<>();
    private final Map<String, Boolean> ready = new HashMap<>();
    private final java.util.Set<Session> bots = new java.util.concurrent.CopyOnWriteArraySet<>();
    private GameSession game;
    private ConversationDirector director;
    com.mafia.common.model.MatchRules rules = com.mafia.common.model.MatchRules.DEFAULT;
    Message settings() { return Message.of(MessageType.RULES, rules.encode()); }
    private int eventCount; // 한 판의 사건 횟수. 방장이 대기방에서 정한다

    Room(int id, String title, boolean privateRoom, String code) {
        this.id = id;
        this.title = title;
        this.privateRoom = privateRoom;
        this.code = code;
    }

    int id() { return id; }
    boolean isPrivate() { return privateRoom; }
    String code() { return code; }
    int size() { return members.size(); }
    GameSession game() { return game; }

    void add(Session player) {
        members.add(player);
        ready.put(player.name(), false);
    }

    // 복귀 키가 있는 사람이 놓친 메시지만, 원래 수신자별로 분리한다.
    private final Map<Session,java.util.Deque<Message>> missed = new java.util.concurrent.ConcurrentHashMap<>();
    void pause(Session session) { missed.put(session,new java.util.ArrayDeque<>()); }

    private void deliver(Session player,Message message) {
        var queue=missed.get(player);
        if (queue==null) { player.send(message); return; }
        switch(message.type()) {
            case CHAT, TEAM_CHAT, SYSTEM_CHAT, POLICE_RESULT, NIGHT_RESULT, VOTE_RESULT, VOTE_CAST -> {
                if (queue.size()>=48) { // 넘치면 채팅(CHAT · TEAM_CHAT)부터 버린다
                    var discard=queue.stream().filter(Room::isChat).findFirst();
                    if (discard.isPresent()) queue.removeFirstOccurrence(discard.get());
                    else if (isChat(message)) return;
                    else queue.removeFirst();
                }
                queue.addLast(message);
            }
            default -> { } // 단계, 역할, 행동 상태는 GameSession.restore가 최신 값만 보낸다.
        }
    }

    private static boolean isChat(Message m) {
        return m.type()==MessageType.CHAT || m.type()==MessageType.TEAM_CHAT;
    }

    void replace(Session old, Session replacement) {
        members.set(members.indexOf(old), replacement);
        var queue=missed.remove(old);
        if (queue!=null && !queue.isEmpty()) {
            replacement.send(Message.of(MessageType.SYSTEM_CHAT,"연결 중단 중 놓친 기록 "+queue.size()+"건"));
            queue.forEach(replacement::send);
        }
    }

    void remove(Session player) {
        missed.remove(player);
        members.remove(player);
        bots.remove(player);
        ready.remove(player.name());
    }

    int eventCount() { return eventCount; }
    void setEventCount(int count) { eventCount = count; }
    void markBot(Session session) { bots.add(session); }
    boolean onlyBots() { return !members.isEmpty() && bots.size() == members.size(); }
    List<Session> bots() { return List.copyOf(bots); }
    String host() {
        return members.stream().filter(p -> !bots.contains(p)).findFirst().orElseThrow().name();
    }

    /** ROOM_EVENTS: 이 방의 사건 횟수 */
    Message events() { return Message.of(MessageType.ROOM_EVENTS, Integer.toString(eventCount)); }

    void setReady(String player, boolean value) { ready.put(player, value); }

    boolean allReady() { return ready.values().stream().allMatch(Boolean::booleanValue); }

    void startGame(GameSession session) {
        game = session;
        director = new ConversationDirector(this, session);
    }

    void humanChat(Session sender) { director.humanChat(sender); }

    void discuss(Session sender, Message message) {
        if (game == null) return;
        synchronized (game) {
            if (game.phase() == Phase.DAY_TALK && game.canChat(sender.name()))
                director.receive(sender, message);
        }
    }

    boolean inProgress() { return game != null && game.phase() != Phase.GAME_END; }

    /**
     * 끝난 판을 치우고 전원을 준비 해제로 돌린다. 판이 없거나 진행 중이면 아무것도 하지 않는다.
     * 판이 끝나는 순간(GameSession 락 안, 타이머 스레드)에 하지 않고 다음 방 요청 때 한다. 락 순서를 지키기 위해서다.
     */
    void resetIfFinished() {
        if (game == null || inProgress()) return;
        game = null;
        director = null;
        ready.replaceAll((name, value) -> false);
    }

    /** ROOM_LIST 항목: 번호,이름,인원,진행여부 */
    String listing() { return id + "," + title + "," + members.size() + "," + inProgress(); }

    /** ROOM_STATE: 방번호, 이름, PUBLIC/PRIVATE, 방장, 이름:준비,... */
    Message state() {
        String entries = members.stream()
                .map(p -> p.name() + ":" + ready.getOrDefault(p.name(), false))
                .collect(Collectors.joining(","));
        return Message.of(MessageType.ROOM_STATE, Integer.toString(id), title,
                privateRoom ? "PRIVATE" : "PUBLIC", host(), entries);
    }

    @Override
    public List<String> players() {
        return members.stream().map(Session::name).toList();
    }

    @Override
    public void broadcast(Message message) {
        if (message.type() == MessageType.PHASE_CHANGE && director != null)
            director.phase(message.field(0), Integer.parseInt(message.field(1)));
        for (Session member : members) deliver(member,message);
    }

    @Override
    public void send(String playerName, Message message) {
        for (Session member : members) {
            if (member.name().equals(playerName)) deliver(member,message);
        }
    }
}
