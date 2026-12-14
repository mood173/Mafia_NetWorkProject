package com.mafia.server.lobby;

import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageType;
import com.mafia.server.demo.DemoCharacterService;
import com.mafia.server.demo.DemoRole;
import com.mafia.server.engine.GameConfig;
import com.mafia.server.engine.MessageRouter;
import com.mafia.server.game.GameSessionFactory;
import com.mafia.server.game.PhaseTimer;
import com.mafia.server.net.Session;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

final class RoomServiceTest {

    /** 받은 메시지를 기록하는 테스트용 접속. */
    static final class FakeSession implements Session {
        final String name;
        final List<Message> inbox = new ArrayList<>();
        FakeSession(String name) { this.name = name; }
        public String name() { return name; }
        public synchronized void send(Message message) { inbox.add(message); }
        synchronized List<Message> all(MessageType type) {
            return inbox.stream().filter(m -> m.type() == type).toList();
        }
        synchronized Message last(MessageType type) {
            List<Message> found = all(type);
            assertFalse(found.isEmpty(), name + "에게 " + type + " 없음");
            return found.get(found.size() - 1);
        }
        synchronized void clear() { inbox.clear(); }
    }

    /** 단계가 자동으로 넘어가지 않게 하는 타이머. 게임 시작 직후 상태만 검사한다. */
    static final PhaseTimer FROZEN = new PhaseTimer() {
        public Ticket schedule(int seconds, Runnable callback) { return () -> { }; }
        public long nowNanos() { return 0; }
    };

    private final GameConfig config = GameConfig.defaults();
    private final RoomService rooms = new RoomService(config,
            new GameSessionFactory(config, DemoRole.catalog(), DemoCharacterService::new, FROZEN, new Random(1)),
            new RoomRegistry(new Random(1)));

    private List<FakeSession> fullPublicRoom() {
        List<FakeSession> players = new ArrayList<>();
        for (int i = 0; i < 6; i++) players.add(new FakeSession("p" + i));
        rooms.create(players.get(0), "연습방", "PUBLIC");
        for (int i = 1; i < 6; i++) rooms.join(players.get(i), "1");
        return players;
    }

    @Test
    void creatorEntersPublicRoomAsHostAndRoomIsListed() {
        FakeSession a = new FakeSession("a");
        rooms.create(a, "연습방", "PUBLIC");

        assertEquals(List.of("1", "연습방", "PUBLIC", "a", "a:false"), a.last(MessageType.ROOM_STATE).fields());
        assertTrue(a.all(MessageType.ROOM_CODE).isEmpty(), "공개방은 코드를 보내지 않는다");

        FakeSession viewer = new FakeSession("v");
        rooms.roomList(viewer);
        assertEquals("1,연습방,1,false", viewer.last(MessageType.ROOM_LIST).field(0));
    }

    @Test
    void invalidTitleOrKindIsRejected() {
        FakeSession a = new FakeSession("a");
        assertThrows(IllegalArgumentException.class, () -> rooms.create(a, " ", "PUBLIC"));
        assertThrows(IllegalArgumentException.class, () -> rooms.create(a, "a,b", "PUBLIC"));
        assertThrows(IllegalArgumentException.class, () -> rooms.create(a, "a;b", "PUBLIC"));
        assertThrows(IllegalArgumentException.class, () -> rooms.create(a, "연습방", "SECRET"));
        rooms.create(a, "연습방", "PUBLIC");
        assertThrows(IllegalArgumentException.class, () -> rooms.create(a, "두번째", "PUBLIC"), "이미 방에 있음");
    }

    @Test
    void privateRoomIsHiddenAndJoinedOnlyByCode() {
        FakeSession a = new FakeSession("a"), b = new FakeSession("b");
        rooms.create(a, "비밀방", "PRIVATE");
        String code = a.last(MessageType.ROOM_CODE).field(0);
        assertTrue(code.matches("[A-Z0-9]{6}"), code);

        rooms.roomList(b);
        assertEquals("", b.last(MessageType.ROOM_LIST).field(0));
        assertThrows(IllegalArgumentException.class, () -> rooms.join(b, "1"));
        assertThrows(IllegalArgumentException.class, () -> rooms.joinPrivate(b, "WRONG1"));

        rooms.joinPrivate(b, code.toLowerCase());
        assertEquals("a:false,b:false", b.last(MessageType.ROOM_STATE).field(4));
        // 코드로 들어온 사람은 이미 코드를 안다. 받아 두면 그 사람도 봇을 코드로 넣을 수 있다.
        assertEquals(code, b.last(MessageType.ROOM_CODE).field(0), "코드로 입장한 사람에게도 코드를 보낸다");
        assertEquals(1, a.all(MessageType.ROOM_CODE).size(), "방장에게 다시 보내지는 않는다");
    }

    @Test
    void seventhPlayerIsRejected() {
        fullPublicRoom();
        assertThrows(IllegalArgumentException.class, () -> rooms.join(new FakeSession("p6"), "1"));
    }

    @Test
    void readyChangeIsBroadcastToEveryMember() {
        FakeSession a = new FakeSession("a"), b = new FakeSession("b");
        rooms.create(a, "연습방", "PUBLIC");
        rooms.join(b, "1");

        rooms.ready(a, "true");
        assertEquals("a:true,b:false", a.last(MessageType.ROOM_STATE).field(4));
        assertEquals("a:true,b:false", b.last(MessageType.ROOM_STATE).field(4));

        rooms.ready(a, "false");
        assertEquals("a:false,b:false", b.last(MessageType.ROOM_STATE).field(4));
        assertThrows(IllegalArgumentException.class, () -> rooms.ready(a, "yes"));
        assertThrows(IllegalArgumentException.class, () -> rooms.ready(new FakeSession("x"), "true"), "방 밖");
    }

    @Test
    void allSixReadyStartsGameAndSendsEachRoleOnlyToItsOwner() {
        List<FakeSession> players = fullPublicRoom();
        for (int i = 0; i < 5; i++) rooms.ready(players.get(i), "true");
        assertTrue(players.get(0).all(MessageType.GAME_START).isEmpty(), "5명 준비로는 시작하지 않는다");

        rooms.ready(players.get(5), "true");
        for (FakeSession p : players) {
            assertEquals("p0,p1,p2,p3,p4,p5", p.last(MessageType.GAME_START).field(0));
            assertEquals(1, p.all(MessageType.ROLE).size(), p.name + "는 자기 직업 하나만 받는다");
        }
        assertThrows(IllegalArgumentException.class, () -> rooms.join(new FakeSession("late"), "1"), "진행 중 입장 불가");
        assertThrows(IllegalArgumentException.class, () -> rooms.ready(players.get(0), "false"), "시작 후 준비 변경 불가");

        FakeSession viewer = new FakeSession("v");
        rooms.roomList(viewer);
        assertEquals("1,연습방,6,true", viewer.last(MessageType.ROOM_LIST).field(0));
        assertNotNull(rooms.gameOf("p0"));
    }

    @Test
    void hostLeavingHandsOverHostAndEmptyRoomIsRemoved() {
        FakeSession a = new FakeSession("a"), b = new FakeSession("b");
        rooms.create(a, "연습방", "PUBLIC");
        rooms.join(b, "1");

        rooms.leave(a);
        assertEquals("1", a.last(MessageType.ROOM_LEFT).field(0));
        assertEquals("a", b.last(MessageType.PLAYER_LEAVE).field(0));
        assertEquals("b", b.last(MessageType.ROOM_STATE).field(3), "다음 입장자가 방장");
        assertThrows(IllegalArgumentException.class, () -> rooms.leave(a), "이미 나감");

        rooms.leave(b);
        FakeSession viewer = new FakeSession("v");
        rooms.roomList(viewer);
        assertEquals("", viewer.last(MessageType.ROOM_LIST).field(0));
    }

    @Test
    void disconnectDuringGameMarksPlayerDead() {
        List<FakeSession> players = fullPublicRoom();
        players.forEach(p -> rooms.ready(p, "true"));
        players.get(1).clear();

        rooms.disconnected(players.get(0));
        assertEquals(List.of("p0", "DISCONNECT"), players.get(1).last(MessageType.PLAYER_DIED).fields());
        assertNull(rooms.gameOf("p0"));
    }

    @Test
    void routerHandlersTurnRuleViolationsIntoErrorReplies() {
        MessageRouter router = new MessageRouter();
        LobbyHandlers.register(router, rooms);
        FakeSession a = new FakeSession("a");

        router.dispatch(a, Message.of(MessageType.JOIN_ROOM, "abc"));
        router.dispatch(a, Message.of(MessageType.READY, "true"));
        assertEquals(2, a.all(MessageType.ERROR).size());

        router.dispatch(a, Message.of(MessageType.CREATE_ROOM, "연습방", "PUBLIC"));
        assertEquals("a", a.last(MessageType.ROOM_STATE).field(3));

        router.dispatch(a, Message.of(MessageType.CHAT, "안녕"));
        assertEquals(List.of("a", "안녕"), a.last(MessageType.CHAT).fields(), "CHAT도 로비 핸들러로 등록");
    }

    @Test
    void waitingRoomChatReachesOnlyThatRoom() {
        FakeSession a = new FakeSession("a"), b = new FakeSession("b"), other = new FakeSession("c");
        rooms.create(a, "1번방", "PUBLIC");
        rooms.join(b, "1");
        rooms.create(other, "2번방", "PUBLIC");

        rooms.chat(a, "안녕|하세요");
        assertEquals(List.of("a", "안녕|하세요"), b.last(MessageType.CHAT).fields());
        assertEquals(List.of("a", "안녕|하세요"), a.last(MessageType.CHAT).fields());
        assertTrue(other.all(MessageType.CHAT).isEmpty(), "다른 방에는 전달하지 않는다");
    }

    @Test
    void chatIsRejectedWhenBlankTooLongOutsideRoomOrAtNight() {
        FakeSession outsider = new FakeSession("x");
        assertThrows(IllegalArgumentException.class, () -> rooms.chat(outsider, "안녕"), "방 밖");

        List<FakeSession> players = fullPublicRoom();
        assertThrows(IllegalArgumentException.class, () -> rooms.chat(players.get(0), " "));
        assertThrows(IllegalArgumentException.class, () -> rooms.chat(players.get(0), "가".repeat(501)));

        players.forEach(p -> rooms.ready(p, "true"));
        // 밤에는 마피아가 아닌 사람의 채팅을 거절한다. 마피아는 마피아끼리만 대화한다(TEAM_CHAT).
        FakeSession citizen = players.stream()
                .filter(p -> !p.last(MessageType.ROLE).field(0).equals("MAFIA")).findFirst().orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> rooms.chat(citizen, "밤에 말하기"), "밤 채팅 불가");
        FakeSession mafia = players.stream()
                .filter(p -> p.last(MessageType.ROLE).field(0).equals("MAFIA")).findFirst().orElseThrow();
        rooms.chat(mafia, "누구 노릴까");
        assertFalse(mafia.all(MessageType.TEAM_CHAT).isEmpty(), "마피아는 밤에 마피아 채팅을 받는다");
        assertTrue(citizen.all(MessageType.TEAM_CHAT).isEmpty(), "시민은 밤 마피아 채팅을 받지 않는다");
        assertTrue(citizen.all(MessageType.CHAT).stream().noneMatch(m -> m.field(1).equals("누구 노릴까")), "방 전체로 새지 않는다");
    }

    /** 6명 전원 준비로 시작한 뒤 마피아가 나가 시민 승리로 끝난 방. 남은 5명을 돌려준다. */
    private List<FakeSession> finishedRoom() {
        List<FakeSession> players = fullPublicRoom();
        players.forEach(p -> rooms.ready(p, "true"));
        FakeSession mafia = players.stream()
                .filter(p -> p.last(MessageType.ROLE).field(0).equals("MAFIA")).findFirst().orElseThrow();
        rooms.leave(mafia);
        List<FakeSession> left = new ArrayList<>(players);
        left.remove(mafia);
        assertFalse(left.get(0).all(MessageType.GAME_END).isEmpty(), "마피아가 나가 판이 끝났다");
        left.forEach(FakeSession::clear);
        return left;
    }

    @Test
    void readyAfterGameEndResetsTheRoomToWaitingWithEveryoneNotReady() {
        List<FakeSession> left = finishedRoom();

        rooms.ready(left.get(0), "true");
        String entries = left.get(1).last(MessageType.ROOM_STATE).field(4);
        assertTrue(entries.startsWith(left.get(0).name + ":true"), entries);
        for (FakeSession p : left.subList(1, left.size()))
            assertTrue(entries.contains(p.name + ":false"), p.name + "는 준비 해제 상태로 돌아간다: " + entries);
        assertNull(rooms.gameOf(left.get(0).name), "끝난 판은 방에서 치운다");
    }

    @Test
    void finishedRoomCanBeJoinedAndStartsANewGameWhenSixAreReadyAgain() {
        List<FakeSession> left = finishedRoom();
        FakeSession viewer = new FakeSession("v");
        rooms.roomList(viewer);
        assertEquals("1,연습방,5,false", viewer.last(MessageType.ROOM_LIST).field(0));

        FakeSession newcomer = new FakeSession("new");
        rooms.join(newcomer, "1");
        assertFalse(newcomer.last(MessageType.ROOM_STATE).field(4).contains(":true"), "입장하면서 준비 상태가 초기화된다");

        left.forEach(p -> rooms.ready(p, "true"));
        assertTrue(newcomer.all(MessageType.GAME_START).isEmpty(), "새 사람이 준비하기 전에는 시작하지 않는다");
        rooms.ready(newcomer, "true");
        for (FakeSession p : left) assertEquals(1, p.all(MessageType.GAME_START).size(), p.name + "는 새 판을 받는다");
        assertNotNull(rooms.gameOf("new"));
    }

    @Test
    void chatAfterGameEndStillWorksBeforeReset() {
        List<FakeSession> left = finishedRoom();
        rooms.chat(left.get(0), "수고했어요");
        assertEquals(List.of(left.get(0).name, "수고했어요"), left.get(1).last(MessageType.CHAT).fields());
    }

    @Test
    void pagesStayWithinWireLimitAndNeverExposePrivateRooms() {
        var viewer = new FakeSession("viewer");
        rooms.create(new FakeSession("owner"), "hidden", "PRIVATE");
        for (int i = 0; i < 310; i++) {
            rooms.create(new FakeSession("p" + i), "가".repeat(24), "PUBLIC");
        }
        var codec = new com.mafia.common.protocol.MessageCodec();
        var ids = new java.util.HashSet<String>();
        for (int page = 1; page <= 4; page++) {
            rooms.roomPage(viewer, Integer.toString(page));
            var msg = viewer.last(MessageType.ROOM_PAGE);
            assertEquals("4", msg.field(1));
            assertEquals(Integer.toString(page), msg.field(0));
            assertFalse(codec.encode(msg).contains("hidden"));
            for (String entry : msg.field(2).split(";")) assertTrue(ids.add(entry.split(",")[0]));
        }
        assertEquals(310, ids.size());
        rooms.roomPage(viewer, "999");
        assertEquals("4", viewer.last(MessageType.ROOM_PAGE).field(0));
        rooms.roomList(viewer);
        assertDoesNotThrow(() -> codec.encode(viewer.last(MessageType.ROOM_LIST)));
    }
}
