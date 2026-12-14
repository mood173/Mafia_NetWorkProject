package com.mafia.server.lobby;

import com.mafia.common.protocol.Message;
import com.mafia.common.protocol.MessageType;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/** Room은 RoomChannel(참가자 목록과 송신)만 맡는다. 단계 내용을 보고 메시지를 덧붙이지 않는다. */
final class RoomBroadcastTest {

    @Test void reconnectReplaysOnlyIntendedMessagesOnce() {
        var room=new RoomRegistry(new Random(1)).create("test",false);
        var a=new RoomServiceTest.FakeSession("a");
        var b=new RoomServiceTest.FakeSession("b");
        room.add(a);room.add(b);
        room.pause(a);
        var finding=Message.of(MessageType.POLICE_RESULT,"b","true");
        var chat=Message.of(MessageType.CHAT,"b","안녕");
        room.send("a",finding);
        room.send("b",Message.of(MessageType.SYSTEM_CHAT,"개인 단서"));
        room.broadcast(chat);
        var back=new RoomServiceTest.FakeSession("a");
        room.replace(a,back);
        assertTrue(a.inbox.isEmpty());
        assertFalse(b.inbox.contains(finding));
        assertEquals(List.of(finding,chat),back.inbox.subList(1,back.inbox.size()));
    }

    @Test void reconnectReplaysTeamChatMissedWhileAway() {
        var room=new RoomRegistry(new Random(1)).create("test",false);
        var a=new RoomServiceTest.FakeSession("a");
        var b=new RoomServiceTest.FakeSession("b");
        room.add(a);room.add(b);
        room.pause(a);
        var line=Message.of(MessageType.TEAM_CHAT,"DEAD","b","끊긴 사이 한 줄");
        room.send("a",line);
        var back=new RoomServiceTest.FakeSession("a");
        room.replace(a,back);
        assertEquals(List.of(Message.of(MessageType.SYSTEM_CHAT,"연결 중단 중 놓친 기록 1건"),line),back.inbox);
    }

    @Test void fullQueueDropsTeamChatBeforeResults() {
        var room=new RoomRegistry(new Random(1)).create("test",false);
        var a=new RoomServiceTest.FakeSession("a");
        room.add(a);
        room.pause(a);
        room.send("a",Message.of(MessageType.TEAM_CHAT,"DEAD","b","버려질 줄"));
        for(int i=0;i<47;i++) room.send("a",Message.of(MessageType.SYSTEM_CHAT,"결과 "+i));
        room.send("a",Message.of(MessageType.POLICE_RESULT,"b","true"));
        var back=new RoomServiceTest.FakeSession("a");
        room.replace(a,back);
        assertTrue(back.inbox.stream().noneMatch(m->m.type()==MessageType.TEAM_CHAT),"넘치면 채팅부터 버린다");
        assertTrue(back.inbox.contains(Message.of(MessageType.POLICE_RESULT,"b","true")));
    }

    @Test
    void broadcastDeliversExactlyWhatGameSessionSent() {
        Room room = new RoomRegistry(new Random(1)).create("테스트방", false);
        RoomServiceTest.FakeSession a = new RoomServiceTest.FakeSession("a");
        RoomServiceTest.FakeSession b = new RoomServiceTest.FakeSession("b");
        room.add(a);
        room.add(b);

        for (String phase : List.of("NIGHT", "DAY_RESULT", "DAY_TALK", "VOTE", "GAME_END")) {
            room.broadcast(Message.of(MessageType.PHASE_CHANGE, phase, "10"));
        }
        assertEquals(5, a.inbox.size(), "단계 안내는 GameSession 몫이라 방은 덧붙이지 않는다");
        assertEquals(a.inbox, b.inbox);
    }
}
