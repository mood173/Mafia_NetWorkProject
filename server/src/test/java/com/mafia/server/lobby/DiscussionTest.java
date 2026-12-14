package com.mafia.server.lobby;

import com.mafia.client.bot.*;
import com.mafia.common.protocol.*;
import com.mafia.server.ServerMain;
import com.mafia.server.character.night.DefaultCharacterService;
import com.mafia.server.character.role.RoleCatalog;
import com.mafia.server.engine.GameConfig;
import com.mafia.server.game.*;
import com.mafia.server.net.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static com.mafia.common.protocol.MessageType.*;

class DiscussionTest {
    @Test void budgetCountsCancelledAttemptsAndResetsForEachDay() {
        for (boolean demo : List.of(true, false)) {
            var budget = new ApiBudgetManager(demo);
            int perBot = demo ? 3 : 6;
            for (int i=0; i<(demo ? 2 : 3); i++) {
                for (int j=0; j<perBot; j++) assertTrue(budget.reserve("bot"+i));
                assertFalse(budget.reserve("bot"+i));
            }
            assertFalse(budget.reserve("new"));
        }
    }

    @Test void separateBotGroupsDebateWithoutHumanInputAndYieldToTyping() throws Exception {
        var config = new GameConfig(0, 6, 1, 1, 20, 2, GameConfig.defaults().roleCounts());
        var timer = Executors.newSingleThreadScheduledExecutor();
        var accept = Executors.newSingleThreadExecutor();
        var sessions = new SessionRegistry();
        var rooms = new RoomService(config, new GameSessionFactory(config, RoleCatalog.standard(),
                DefaultCharacterService::new, new ScheduledPhaseTimer(timer), new Random(17)),
                new RoomRegistry(new Random()));
        var bots = new ArrayList<BotClient>();
        try (var server = new GameServer("127.0.0.1", 0, new MessageCodec(),
                ServerMain.router(sessions, rooms), sessions, rooms::disconnected)) {
            accept.submit(() -> { server.start(); return null; });
            try (var a = new LobbyNetworkTest.Client("경탁", server.port());
                 var b = new LobbyNetworkTest.Client("민준", server.port())) {
                a.send(CREATE_ROOM, "대화검사", "PUBLIC");
                a.awaitState("경탁:false");
                b.send(JOIN_ROOM, "1");
                b.awaitState("경탁:false,민준:false");
                for (int i = 1; i <= 4; i++) {
                    BotClient bot = new BotClient(1, i);
                    bots.add(bot);
                    bot.connect("127.0.0.1", server.port());
                }
                a.await(ROOM_STATE, m -> m.field(4).split(":true",-1).length == 5);
                a.send(READY,"true");
                b.send(READY,"true");
                var state = a.await(GAME_STATE, m -> m.field(0).equals("DAY_TALK"));
                var alive = List.of(state.field(1).split(","));
                var user = alive.contains(a.name) ? a : b;
                var heard = new HashSet<String>();
                for (int i = 0; i < 3; i++) {
                    Message m = a.await(CHAT, line -> true);
                    System.out.println(m.fields());
                    assertTrue(alive.contains(m.field(0)));
                    heard.add(m.field(0));
                }
                assertTrue(heard.size() >= 2);
                for (int i = 0; i < 3; i++) {
                    user.send(TYPING);
                    Thread.sleep(650);
                }
                assertTrue(a.received.stream().noneMatch(m -> m.type()==CHAT));
                String target = bots.stream().map(BotClient::name).filter(alive::contains)
                        .filter(n -> !heard.contains(n)).findFirst().orElseGet(() -> heard.iterator().next());
                user.send(CHAT, target + " 너 왜 이렇게 수상해?");
                a.await(CHAT, m -> m.field(0).equals(user.name));
                var reply = a.await(CHAT, m -> true);
                System.out.println("지목 답변 " + reply.fields());
                assertEquals(target, reply.field(0));
                assertTrue(bots.stream().allMatch(bot -> bot.rejections()==0));
            }
        } finally {
            bots.forEach(BotClient::close);
            accept.shutdownNow();
            timer.shutdownNow();
        }
    }
}
