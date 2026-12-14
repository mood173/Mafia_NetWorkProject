package com.mafia.server.lobby;

import com.mafia.common.protocol.Message;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.MessageType;
import com.mafia.server.engine.GameConfig;
import com.mafia.server.game.GameEventHandler;
import com.mafia.server.game.GameSession;
import com.mafia.server.game.GameSessionFactory;
import com.mafia.server.game.event.EventDirector;
import com.mafia.server.net.Session;
import com.mafia.server.net.ClientHandler;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import java.util.Locale;
import java.util.stream.Collectors;

/**
 * 로비·대기방 규칙: 방 생성, 입장, 퇴장, 준비, 6명 전원 준비 시 게임 시작.
 * 판이 끝난 방은 다음 준비·입장 요청 때 대기방(전원 준비 해제)으로 돌아가 다시 쓸 수 있다.
 * 규칙 위반은 IllegalArgumentException(사유)으로 알리고, LobbyHandlers가 ERROR로 바꾼다.
 *
 * 락 순서: RoomService → GameSession 한 방향만 허용한다.
 * GameSession은 Room의 송신 메서드만 부르고 Room은 그때 락을 잡지 않으므로 역방향 대기가 없다.
 * 그래서 게임 시작·퇴장 반영을 이 락 안에서 호출해 방 인원과 판의 참가자가 어긋나지 않게 한다.
 */
public final class RoomService {
    private static final int MAX_TITLE_LENGTH = 24;
    private static final int MAX_CHAT_LENGTH = com.mafia.common.model.RoomRules.MAX_CHAT_LENGTH;

    private record Ticket(String key, GameSession game) {}
    private record Pending(ClientHandler old, GameSession game, long deadline) {}
    private final Map<Session, Ticket> tickets = new HashMap<>();
    private final Map<String, Pending> pending = new HashMap<>();
    private final long graceMillis;
    private final GameConfig config;
    private final GameSessionFactory games;
    private final RoomRegistry registry;

    /** 필요한 것은 전부 밖(조립 지점)에서 받는다. */
    public RoomService(GameConfig config, GameSessionFactory games, RoomRegistry registry) {
        this(config, games, registry, 10_000);
    }

    RoomService(GameConfig config, GameSessionFactory games, RoomRegistry registry, long graceMillis) {
        this.graceMillis = graceMillis;
        this.config = config;
        this.games = games;
        this.registry = registry;
    }

    // 최대 24자 방제와 숫자 필드를 포함해도 한 응답이 8192자 이내다.
    static final int PAGE_SIZE = 100;

    public synchronized void roomList(Session from) {
        sendPage(from, 1, true);
    }

    public synchronized void roomPage(Session from, String raw) {
        int page;
        try { page = Integer.parseInt(raw); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("잘못된 페이지 번호"); }
        sendPage(from, page, false);
    }

    private void sendPage(Session from, int requested, boolean legacy) {
        var rooms = registry.all().stream().filter(r -> !r.isPrivate()).toList();
        int pages = Math.max(1, (rooms.size() + PAGE_SIZE - 1) / PAGE_SIZE);
        int page = Math.max(1, Math.min(requested, pages));
        String list = rooms.stream().skip((long)(page - 1) * PAGE_SIZE).limit(PAGE_SIZE)
                .map(Room::listing).collect(Collectors.joining(";"));
        from.send(legacy ? Message.of(MessageType.ROOM_LIST, list)
                : Message.of(MessageType.ROOM_PAGE, Integer.toString(page), Integer.toString(pages), list));
    }

    public synchronized void joinBot(Session from, String roomId, String code) {
        Room room = registry.byId(Integer.parseInt(roomId))
                .filter(r -> r.code().equals(code))
                .orElseThrow(() -> new IllegalArgumentException("방 번호 또는 코드가 올바르지 않습니다"));
        enter(from, room, true);
    }

    public synchronized void create(Session from, String title, String kind) {
        if (title.isBlank() || title.length() > MAX_TITLE_LENGTH || title.chars().anyMatch(c -> "|,:;".indexOf(c) >= 0))
            throw new IllegalArgumentException("방 이름은 1~24자이며 | , : ; 를 쓸 수 없습니다");
        if (!kind.equals("PUBLIC") && !kind.equals("PRIVATE"))
            throw new IllegalArgumentException("공개 여부는 PUBLIC 또는 PRIVATE입니다");
        requireOutsideRoom(from);
        Room room = registry.create(title, kind.equals("PRIVATE"));
        enter(from, room);
        if (room.isPrivate()) from.send(Message.of(MessageType.ROOM_CODE, room.code()));
    }

    public synchronized void join(Session from, String roomId) {
        int id;
        try { id = Integer.parseInt(roomId); }
        catch (NumberFormatException e) { throw new IllegalArgumentException("방 번호가 올바르지 않습니다"); }
        Room room = registry.byId(id).filter(r -> !r.isPrivate())
                .orElseThrow(() -> new IllegalArgumentException("공개방을 찾을 수 없습니다"));
        enter(from, room);
    }

    public synchronized void joinPrivate(Session from, String code) {
        Room room = registry.byCode(code.trim().toUpperCase(Locale.ROOT))
                .orElseThrow(() -> new IllegalArgumentException("입장 코드가 올바르지 않습니다"));
        enter(from, room);
        // 코드로 들어온 사람은 이미 코드를 안다. 화면에 표시하고 테스트 봇도 이 코드로 넣을 수 있게 돌려준다.
        from.send(Message.of(MessageType.ROOM_CODE, room.code()));
    }

    public synchronized void leave(Session from) {
        if (!exit(from)) throw new IllegalArgumentException("입장한 방이 없습니다");
    }

    /** 연결이 끊긴 사용자 정리. GameServer의 종료 콜백에서 부른다. */
    public synchronized void disconnected(Session from) {
        if (from.name() == null) return;
        Ticket ticket = tickets.remove(from);
        Room room = registry.of(from.name()).orElse(null);
        if (room == null) return;
        if (ticket == null || ticket.game() != room.game() || !room.inProgress()
                || !(from instanceof ClientHandler client)) {
            exit(from);
            return;
        }
        synchronized (ticket.game()) { room.pause(from); }
        client.reserve();
        Pending held = new Pending(client, ticket.game(), System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(graceMillis));
        pending.put(ticket.key(), held);
        CompletableFuture.delayedExecutor(graceMillis, TimeUnit.MILLISECONDS)
                .execute(() -> expire(ticket.key(), held));
    }

    private synchronized void expire(String key, Pending held) {
        if (!pending.remove(key, held)) return;
        try { exit(held.old()); }
        finally { held.old().release(); }
    }

    public synchronized void issueKey(Session from) {
        Room room = roomOf(from);
        if (!room.inProgress() || room.bots().contains(from))
            throw new IllegalArgumentException("게임 중인 참가자만 복귀 키를 받을 수 있습니다");
        grant(from, room.game());
    }

    private void grant(Session from, GameSession game) {
        String key = UUID.randomUUID().toString();
        tickets.put(from, new Ticket(key, game));
        from.send(Message.of(MessageType.RESUME_KEY, key));
    }

    public synchronized void resume(Session from, String key) {
        Pending held = pending.get(key);
        if (held == null || System.nanoTime() - held.deadline() >= 0
                || !(from instanceof ClientHandler current) || !current.takeOver(held.old()))
            throw new IllegalArgumentException("복귀할 수 없는 연결입니다");
        pending.remove(key);
        Room room = roomOf(current);
        // 타이머가 복구 메시지 중간에 다음 단계로 넘어가지 않도록 한다.
        synchronized (held.game()) {
            room.replace(held.old(), current);
            grant(current, held.game());
            current.send(room.state());
            current.send(room.settings());
            held.game().restore(current.name());
        }
    }

    /**
     * 방 채팅. 대기방과 게임 종료 뒤에는 누구나 방 전체에. 진행 중에는 GameSession이
     * 받을 사람을 정한다 (낮 전체, 밤 마피아끼리, 사망자끼리).
     */
    public synchronized void discussion(Session from, Message message) {
        registry.of(from.name()).ifPresent(room -> room.discuss(from, message));
    }

    public synchronized void chat(Session from, String text) {
        Room room = roomOf(from);
        if (text.isBlank() || text.length() > MAX_CHAT_LENGTH)
            throw new IllegalArgumentException("채팅은 1~" + MAX_CHAT_LENGTH + "자입니다");
        GameSession game = room.game();
        if (game != null) {
            synchronized (game) {
                if (room.inProgress()) {
                    // 사망자·밤 마피아는 PR10 방식(TEAM_CHAT)으로, 그 밖은 경탁 방식(canChat + chatMessage 기록)으로.
                    boolean alive = game.alive().contains(from.name());
                    if (!alive && room.rules.ghosts()) { // 경탁: 관전 채널 규칙이 켜져 있으면 [관전] CHAT
                        for (String player : room.players()) if (!game.alive().contains(player))
                            room.send(player, Message.of(MessageType.CHAT, "[관전] " + from.name(), text));
                        return;
                    }
                    if (!alive || game.phase() == Phase.NIGHT) {
                        if (room.bots().contains(from)) throw new IllegalArgumentException("지금은 채팅할 수 없습니다");
                        game.relayChat(from.name(), text);
                        return;
                    }
                    if (!game.canChat(from.name()) || (room.bots().contains(from) && game.phase() != Phase.DEFENSE))
                        throw new IllegalArgumentException("지금은 채팅할 수 없습니다");
                    if (game.phase() == Phase.DAY_TALK) room.humanChat(from);
                    room.broadcast(game.chatMessage(from.name(), text));
                    return;
                }
            }
        }
        room.broadcast(Message.of(MessageType.CHAT, from.name(), text));
    }

    public synchronized void ready(Session from, String value) {
        Room room = roomOf(from);
        room.resetIfFinished(); // 결과를 본 뒤 같은 방에서 다시 준비할 수 있다
        if (room.game() != null) throw new IllegalArgumentException("게임이 진행 중인 방입니다");
        if (!value.equals("true") && !value.equals("false")) throw new IllegalArgumentException("준비 값은 true 또는 false입니다");
        room.setReady(from.name(), Boolean.parseBoolean(value));
        room.broadcast(room.state());
        if (room.size() == config.roomCapacity() && room.allReady()) {
            GameSession game = games.create(room, room.eventCount());
            game.configure(room.rules);
            room.startGame(game);
            game.start();
        }
    }

    /** 방장이 대기방에서 한 판의 사건 횟수를 정한다. 방 전체에 알린다. */
    public synchronized void rules(Session from, String wire) {
        Room room = roomOf(from);
        room.resetIfFinished();
        if (room.game() != null || !room.host().equals(from.name()))
            throw new IllegalArgumentException("대기 중인 방장만 규칙을 바꿀 수 있습니다");
        room.rules = com.mafia.common.model.MatchRules.parse(wire);
        room.broadcast(room.settings());
    }

    public synchronized void events(Session from, String value) {
        Room room = roomOf(from);
        room.resetIfFinished();
        if (room.game() != null) throw new IllegalArgumentException("게임이 진행 중인 방입니다");
        if (!room.host().equals(from.name())) throw new IllegalArgumentException("사건 횟수는 방장만 정할 수 있습니다");
        int count;
        try { count = Integer.parseInt(value); }
        catch (NumberFormatException e) { count = -1; }
        if (count < 0 || count > EventDirector.MAX_EVENTS)
            throw new IllegalArgumentException("사건 횟수는 0~" + EventDirector.MAX_EVENTS + "입니다");
        room.setEventCount(count);
        room.broadcast(room.events());
    }

    /** 이 참가자가 속한 방의 판. 없으면 null. 게임 명령 핸들러가 쓴다. */
    public synchronized GameEventHandler gameOf(String player) {
        return registry.of(player).map(Room::game).orElse(null);
    }

    /** 이 참가자가 지금 방의 방장인가. 시연용 "다음 단계로" 권한 검사에 쓴다. */
    public synchronized boolean isHost(String player) {
        return registry.of(player).map(room -> room.host().equals(player)).orElse(false);
    }

    private Room roomOf(Session player) {
        return registry.of(player.name()).orElseThrow(() -> new IllegalArgumentException("방에 먼저 입장하세요"));
    }

    private void requireOutsideRoom(Session player) {
        if (registry.of(player.name()).isPresent()) throw new IllegalArgumentException("이미 방에 있습니다");
    }

    private void enter(Session player, Room room) {
        enter(player, room, false);
    }

    private void enter(Session player, Room room, boolean bot) {
        requireOutsideRoom(player);
        room.resetIfFinished(); // 끝난 방은 대기방으로 돌아가 다시 들어올 수 있다
        if (room.game() != null) throw new IllegalArgumentException("이미 게임을 시작한 방입니다");
        if (room.size() >= config.roomCapacity()) throw new IllegalArgumentException("방이 가득 찼습니다");
        room.add(player);
        if (bot) room.markBot(player);
        registry.enter(player.name(), room);
        room.broadcast(Message.of(MessageType.PLAYER_JOIN, player.name()));
        room.broadcast(room.state());
        // 늦게 들어온 사람도 방장이 정해 둔 사건 횟수를 알게 한다. 0이면 기본값이라 보내지 않는다.
        player.send(room.settings());
        if (room.eventCount() > 0) player.send(room.events());
    }

    /** 방에서 내보낸다. 방에 없었으면 false. */
    private boolean exit(Session player) {
        Room room = registry.of(player.name()).orElse(null);
        if (room == null) return false;
        tickets.remove(player);
        room.remove(player);
        registry.exit(player.name());
        if (room.game() != null) room.game().onPlayerLeft(player.name());
        if (room.onlyBots()) {
            for (Session bot : room.bots()) {
                room.remove(bot);
                registry.exit(bot.name());
                if (room.game() != null) room.game().onPlayerLeft(bot.name());
                bot.send(Message.of(MessageType.ROOM_LEFT, Integer.toString(room.id())));
            }
        }
        room.resetIfFinished(); // 남은 사람에게 보낼 ROOM_STATE가 지난 판의 준비 표시를 담지 않게
        player.send(Message.of(MessageType.ROOM_LEFT, Integer.toString(room.id())));
        if (room.size() == 0) {
            registry.remove(room);
        } else {
            room.broadcast(Message.of(MessageType.PLAYER_LEAVE, player.name()));
            room.broadcast(room.state());
        }
        return true;
    }
}
