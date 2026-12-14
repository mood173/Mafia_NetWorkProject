package com.mafia.server.game;

import com.mafia.common.model.*;
import com.mafia.common.protocol.*;
import com.mafia.server.character.RoleAbility;
import com.mafia.server.character.night.DefaultCharacterService;
import com.mafia.server.character.role.RoleCatalog;
import com.mafia.server.engine.GameConfig;
import com.mafia.server.lobby.*;
import com.mafia.server.net.Session;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.mafia.common.protocol.MessageType.*;
import static org.junit.jupiter.api.Assertions.*;

class TrialTest implements RoomChannel, PhaseTimer {
    private final List<Message> events=new ArrayList<>();
    private final Map<String,List<Message>> personal=new HashMap<>();
    private final List<String> names=List.of("M","D","P","A","B","C");
    private GameSession game;
    private Runnable next;
    private long now;
    public Ticket schedule(int seconds,Runnable callback) {
        next=callback;
        return ()->next=null;
    }
    public long nowNanos(){return now;}
    public List<String> players(){return names;}
    public void broadcast(Message m){events.add(m);}
    public void send(String who,Message m){personal.computeIfAbsent(who,k->new ArrayList<>()).add(m);}
    private boolean saw(MessageType t){return events.stream().anyMatch(m->m.type()==t);}
    private boolean got(String who, MessageType t){return personal.getOrDefault(who,List.of()).stream().anyMatch(m->m.type()==t);}
    private void sendToGame(String name, MessageType type, String value){game.onPlayerMessage(name,Message.of(type,value));}

    private void start() {
        var catalog=RoleCatalog.standard();
        Map<String,RoleAbility> roles=new LinkedHashMap<>();
        for(String p:names) roles.put(p,catalog.get(switch(p) {
            case "M" -> RoleName.MAFIA;
            case "D" -> RoleName.DOCTOR;
            case "P" -> RoleName.POLICE;
            default -> RoleName.CITIZEN;
        }));
        game=new GameSession(this,roles,new DefaultCharacterService(),this,
                new PhaseTable(GameConfig.defaults()),new VoteCounter(),new WinChecker());
        game.configure(MatchRules.SOCIAL);
        game.start();
        next.run();
        assertEquals(Phase.DAY_TALK,game.phase());
        assertEquals(40,game.remainingSeconds());
    }

    private void nominate(String player) {
        start();
        next.run();
        for(String name:names) sendToGame(name,VOTE,name.equals(player)?"":player);
        assertEquals(Phase.VOTE,game.phase());
        next.run();
        assertEquals(Phase.DEFENSE,game.phase());
        assertTrue(game.canChat(player));
        assertFalse(game.canChat("C"));
        assertFalse(saw(HISTORY));
    }

    @Test void onlyEligibleMajorityCanExecuteAndHistoryIsPrivateUntilEnd() {
        nominate("M");
        game.restore("M");
        assertTrue(got("M",TRIAL));
        next.run();
        sendToGame("M",VERDICT,"YES");
        assertTrue(got("M",ERROR));
        for(String v:List.of("A","B","C")) sendToGame(v,VERDICT,"YES");
        sendToGame("A",VERDICT,"NO");
        assertTrue(got("A",ERROR));
        game.restore("A");
        assertTrue(personal.get("A").contains(Message.of(RESUME,"true")));
        assertFalse(saw(HISTORY));
        next.run();
        assertEquals(Phase.GAME_END,game.phase());
        assertTrue(saw(HISTORY));
        assertEquals(GAME_END,events.get(events.size()-1).type());
    }

    @Test void timeoutAndInsufficientVotesKeepNomineeAlive() {
        nominate("A");
        next.run();
        sendToGame("B",VERDICT,"YES");
        sendToGame("C",VERDICT,"YES");
        next.run();
        assertTrue(game.alive().contains("A"));
        assertEquals(Phase.NIGHT,game.phase());
        assertFalse(saw(HISTORY));
    }

    @Test void departureDuringDefenseCancelsTrialAndIgnoresStaleDeadline() {
        nominate("A");
        Runnable old=next;
        game.onPlayerLeft("A");
        old.run();
        assertEquals(Phase.NIGHT,game.phase());
        assertEquals(5,game.alive().size());
    }

    @Test void changingTimeInvalidatesOldDeadlineAndVoteChangesLockAtFiveSeconds() {
        start();
        Runnable old=next;
        for(String who:List.of("A","B","C","D")) sendToGame(who,TIME_BALLOT,"+");
        old.run();
        assertEquals(55,game.remainingSeconds());
        assertTrue(events.contains(Message.of(CLOCK_STATE,"true")));
        game.restore("P");
        assertTrue(personal.get("P").contains(Message.of(CLOCK_STATE,"true")));
        next.run();
        sendToGame("A",VOTE,"B");
        sendToGame("A",VOTE,"C");
        now+=15_000_000_000L;
        sendToGame("A",VOTE,"B");
        assertTrue(got("A",ERROR));
        next.run();
        assertTrue(game.canChat("C"));
    }

    @Test void defaultRoomUsesTrialWithoutOpeningSettings() {
        record User(String name) implements Session { public void send(Message m) {} }
        var config=GameConfig.defaults();
        var rooms=new RoomService(config,new GameSessionFactory(config,RoleCatalog.standard(),
                DefaultCharacterService::new,this,new Random(5)),new RoomRegistry(new Random(5)));
        var users=names.stream().map(User::new).toList();
        rooms.create(users.get(0),"test","PUBLIC");
        for(var u:users.subList(1,6)) rooms.join(u,"1");
        for(var u:users) rooms.ready(u,"true");
        game=(GameSession)rooms.gameOf("A");
        for (var phase:List.of(Phase.NIGHT,Phase.DAY_RESULT,Phase.DAY_TALK)) {
            assertEquals(phase,game.phase());
            next.run();
        }
        for(String name:names) sendToGame(name,VOTE,name.equals("A")?"":"A");
        assertEquals(Phase.DEFENSE,game.phase());
        assertEquals(15,game.remainingSeconds());
        assertThrows(IllegalArgumentException.class,()->rooms.chat(users.get(0),"끼어들기"));
        rooms.chat(users.get(3),"제 변론입니다");
        next.run();
        assertEquals(Phase.VERDICT,game.phase());
        assertEquals(10,game.remainingSeconds());
    }

    @Test void tiedNominationsSkipTrial() {
        start();
        next.run();
        sendToGame("P",VOTE,"A");
        sendToGame("D",VOTE,"B");
        next.run();
        assertFalse(saw(TRIAL));
        assertEquals(Phase.NIGHT,game.phase());
        assertEquals(6,game.alive().size());
    }

    @Test void roomOptionsAndGhostChannelStayIsolated() {
        record User(String name,List<Message> inbox) implements Session {
            public void send(Message m){inbox.add(m);}
        }
        var users=names.stream().map(n->new User(n,new ArrayList<>())).toList();
        var config=GameConfig.defaults();
        var rooms=new RoomService(config,new GameSessionFactory(config,RoleCatalog.standard(),
                DefaultCharacterService::new,this,new Random(5)),new RoomRegistry(new Random(5)));
        rooms.create(users.get(0),"test","PUBLIC");
        for(var u:users.subList(1,6)) rooms.join(u,"1");
        assertThrows(IllegalArgumentException.class,()->rooms.rules(users.get(1),MatchRules.SOCIAL.encode()));
        rooms.rules(users.get(0),MatchRules.SOCIAL.encode());
        for(var u:users) rooms.ready(u,"true");
        var civilians=users.stream().filter(u->u.inbox.contains(Message.of(ROLE,"CITIZEN"))).toList();
        game=(GameSession)rooms.gameOf("A");
        game.onPlayerLeft(civilians.get(0).name());
        game.onPlayerLeft(civilians.get(1).name());
        rooms.chat(civilians.get(0),"관전 테스트");
        for(var u:users) assertEquals(civilians.subList(0,2).contains(u),
                u.inbox.stream().anyMatch(m->m.type()==CHAT && m.field(1).equals("관전 테스트")));
    }
}
