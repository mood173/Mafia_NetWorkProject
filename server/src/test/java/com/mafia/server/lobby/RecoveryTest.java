package com.mafia.server.lobby;

import com.mafia.client.net.*;
import com.mafia.common.protocol.*;
import com.mafia.server.ServerMain;
import com.mafia.server.character.night.DefaultCharacterService;
import com.mafia.server.character.role.RoleCatalog;
import com.mafia.server.engine.GameConfig;
import com.mafia.server.game.GameSessionFactory;
import com.mafia.server.net.*;
import org.junit.jupiter.api.*;
import javax.swing.SwingUtilities;
import java.util.*;
import java.util.concurrent.*;
import static com.mafia.common.protocol.MessageType.*;
import static org.junit.jupiter.api.Assertions.*;

class RecoveryTest {
    private final List<LobbyNetworkTest.Client> peers = new ArrayList<>();
    private final BlockingQueue<Message> messages = new LinkedBlockingQueue<>();
    private final ExecutorService accept = Executors.newSingleThreadExecutor();
    private final CountDownLatch lost = new CountDownLatch(1);
    private GameServer server;
    private final SocketConnection wire = new SocketConnection(new MessageCodec(), SwingUtilities::invokeLater);
    private final GameConnection client = new GameConnection(wire);

    void start(long grace) throws Exception {
        var config = GameConfig.defaults();
        var sessions = new SessionRegistry();
        var rooms = new RoomService(config, new GameSessionFactory(config, RoleCatalog.standard(),
                DefaultCharacterService::new, RoomServiceTest.FROZEN, new Random(2)), new RoomRegistry(new Random()), grace);
        server = new GameServer("127.0.0.1", 0, new MessageCodec(), ServerMain.router(sessions, rooms, true), sessions, s -> {
            rooms.disconnected(s);
            if ("host".equals(s.name())) lost.countDown();
        });
        accept.submit(() -> { server.start(); return null; });
        client.setListener(new MessageListener() {
            public void onMessage(Message m) { messages.add(m); }
            public void onDisconnected() {}
        });
        client.connect("127.0.0.1", server.port());
        client.send(Message.of(LOGIN, "host"));
        await(LOGIN_OK);
        client.send(Message.of(CREATE_ROOM, "test", "PUBLIC"));
        await(ROOM_STATE);
        for (int i = 0; i < 5; i++) {
            var peer = new LobbyNetworkTest.Client("p" + i, server.port());
            peers.add(peer);
            peer.send(JOIN_ROOM, "1");
            peer.send(READY, "true");
        }
        client.send(Message.of(READY, "true"));
        await(GAME_START);
    }

    private Message await(MessageType type) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            Message msg = messages.poll(100, TimeUnit.MILLISECONDS);
            if (msg != null && msg.type() == type) return msg;
        }
        throw new AssertionError("missing " + type);
    }

    @AfterEach void stop() throws Exception {
        SwingUtilities.invokeAndWait(client::close);
        peers.forEach(LobbyNetworkTest.Client::close);
        if (server != null) server.close();
        accept.shutdownNow();
    }

    @Test void reconnectsSameSeatWithRoleAndFreshState() throws Exception {
        start(4000);
        var role = await(ROLE);
        await(RESUME_KEY);
        SwingUtilities.invokeAndWait(wire::close);
        assertTrue(lost.await(2, TimeUnit.SECONDS));
        var room = await(ROOM_STATE);
        assertEquals("host", room.field(3));
        assertEquals(6, room.field(4).split(",").length);
        assertEquals(role, await(ROLE));
        assertEquals("NIGHT", await(GAME_STATE).field(0));
        assertEquals("false", await(RESUME).field(0));
        client.send(Message.of(LEAVE_ROOM));
        await(ROOM_LEFT);
        peers.get(0).await(PLAYER_LEAVE, m -> m.field(0).equals("host"));
    }

    @Test void preservesSubmittedVoteAndRejectsDuplicateAfterResume() throws Exception {
        start(4000);
        await(RESUME_KEY);
        for (String phase : List.of("DAY_RESULT", "DAY_TALK", "VOTE")) {
            client.send(Message.of(SKIP_PHASE));
            Message state;
            do { state = await(GAME_STATE); } while (!phase.equals(state.field(0)));
        }
        client.send(Message.of(VOTE, "p0"));
        while (!await(SYSTEM_CHAT).field(0).contains("투표하셨습니다")) { /* 이전 단계 안내 */ }
        SwingUtilities.invokeAndWait(wire::close);
        assertEquals("true", await(RESUME).field(0));
        client.send(Message.of(VOTE, "p1"));
        assertEquals(RejectCode.ALREADY_DONE, Rejection.from(await(ERROR)).code());
    }

    @Test void expiryReleasesNicknameAndProcessesDeparture() throws Exception {
        start(200);
        await(RESUME_KEY);
        SwingUtilities.invokeAndWait(client::close);
        peers.get(0).await(PLAYER_LEAVE, m -> m.field(0).equals("host"));
        try (var fresh = new LobbyNetworkTest.Client("host", server.port())) {
            fresh.send(ROOM_LIST);
            assertTrue(fresh.await(ROOM_LIST, m -> true).field(0).contains(",5,"));
        }
    }

    @Test void badKeyDoesNotConsumeSeatOrReserveAnotherNickname() throws Exception {
        start(4000);
        await(RESUME_KEY);
        SwingUtilities.invokeAndWait(wire::close);
        assertTrue(lost.await(2, TimeUnit.SECONDS));
        var inbox = new LinkedBlockingQueue<Message>();
        var other = new SocketConnection(new MessageCodec());
        try {
            other.setListener(new MessageListener() {
                public void onMessage(Message msg) { inbox.add(msg); }
                public void onDisconnected() {}
            });
            other.connect("127.0.0.1", server.port());
            other.send(Message.of(RESUME, UUID.randomUUID().toString()));
            assertEquals(ERROR, inbox.poll(2, TimeUnit.SECONDS).type());
            other.send(Message.of(LOGIN, "host"));
            assertEquals(ERROR, inbox.poll(2, TimeUnit.SECONDS).type());
            await(RESUME);
        } finally { other.close(); }
    }
}
