package com.mafia.client.bot;

import com.mafia.common.protocol.*;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class BotWireTest {
    static class Peer implements AutoCloseable {
        final ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        final BotClient bot;
        final Socket peer;
        final BufferedReader input;
        final PrintWriter output;

        Peer(LlmTextGenerator llm) throws Exception { this(llm,false); }
        Peer(LlmTextGenerator llm,boolean social) throws Exception {
            bot = new BotClient(1, 1, "", new BotSpeakScheduler(),
                    new LlmBotStrategy(llm, new RandomBotStrategy(new Random(1))));
            bot.connect("127.0.0.1", server.getLocalPort());
            peer = server.accept();
            peer.setSoTimeout(5000);
            input = new BufferedReader(new InputStreamReader(peer.getInputStream(), StandardCharsets.UTF_8));
            output = new PrintWriter(peer.getOutputStream(), true, StandardCharsets.UTF_8);
            assertEquals("LOGIN|1-1", input.readLine());
            output.println("LOGIN_OK|1-1");
            assertEquals("JOIN_BOT|1|", input.readLine());
            output.println("ROOM_STATE|1|test|PUBLIC|A|A:false,1-1:false,B:false");
            assertEquals("READY|true", input.readLine());
            if (social) output.println("RULES|11110,90,25,20,15,10,1");
            output.println("GAME_START|A,1-1,B");
            output.println("ROLE|POLICE");
        }

        void noMoreActions() throws Exception {
            peer.setSoTimeout(350);
            assertThrows(SocketTimeoutException.class, input::readLine);
        }

        public void close() throws IOException {
            bot.close();
            peer.close();
            server.close();
        }
    }

    @Test void changesOnceOnContradictoryClaimWhileVotingIsOpen() throws Exception {
        var offline=new LlmTextGenerator(){
            public boolean isConfigured(){return false;}
            public Optional<String> generate(String prompt,long timeout){return Optional.empty();}
        };
        try (var p=new Peer(offline,true)) {
            p.output.println("GAME_STATE|VOTE|1-1,A,B|20");
            String first=p.input.readLine();
            assertTrue(first.matches("VOTE[|][AB]"));
            String other=first.endsWith("A")?"B":"A";
            p.output.println("CHAT|"+other+"|나 시민이야");
            p.output.println("CHAT|"+other+"|나 경찰이야");
            assertEquals("VOTE|"+other,p.input.readLine());
            p.output.println("CHAT|"+other+"|나 의사야");
            p.noMoreActions();
        }
    }

    @Test void modelChoosesNewDialogueAndVoteAfterDelivery() throws Exception {
        var count=new AtomicInteger();
        var fake=new LlmTextGenerator() {
            public boolean isConfigured(){return true;}
            public Optional<String> generate(String prompt,long timeout){
                count.incrementAndGet();
                return Optional.of("""
                    {"speak":true,"intent":"CHALLENGE","target":"〈P2〉","vote":"〈P3〉",
                     "message":"〈P2〉 경찰이면 〈P3〉 얘기를 좀 더 해 봐","note":"경찰 주장 검토 중"}
                    """);
            }
        };
        try(var p=new Peer(fake)) {
            p.output.println("GAME_STATE|DAY_TALK|1-1,A,B|30");
            p.output.println("CHAT|A|조사결과 B가 마피아야");
            p.output.println("TALK_POLL|9|HUMAN");
            assertTrue(p.input.readLine().startsWith("TALK_BID|9|"));
            p.output.println("TALK_GRANT|9|2500");
            assertEquals("TALK_LINE|9|A 경찰이면 B 얘기를 좀 더 해 봐",p.input.readLine());
            p.output.println("TALK_SENT|9");
            p.output.println("GAME_STATE|VOTE|1-1,A,B|20");
            assertEquals("VOTE|B",p.input.readLine());
            assertEquals(1,count.get());
        }
    }

    private static final class SlowLlm implements LlmTextGenerator {
        final AtomicInteger calls = new AtomicInteger();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch finish = new CountDownLatch(1);
        public boolean isConfigured() { return true; }
        public Optional<String> generate(String prompt, long timeoutMillis) {
            calls.incrementAndGet();
            entered.countDown();
            try { finish.await(7, TimeUnit.SECONDS); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            return Optional.of("A");
        }
    }

    @Test void speaksOnlyForOwnDefenseAndJudgesAnotherNominee() throws Exception {
        try (Peer p = new Peer(new SlowLlm())) {
            p.output.println("TRIAL|1-1");
            p.output.println("GAME_STATE|DEFENSE|1-1,A,B|10");
            assertTrue(p.input.readLine().matches("CHAT[|].+"));
            p.output.println("TRIAL|1-1");
            p.output.println("GAME_STATE|VERDICT|1-1,A,B|5");
            p.noMoreActions();
            p.peer.setSoTimeout(5000);
            p.output.println("TRIAL|B");
            p.output.println("GAME_STATE|DEFENSE|1-1,A,B|10");
            p.output.println("CHAT|B|나는 시민이야");
            p.output.println("TRIAL|B");
            p.output.println("GAME_STATE|VERDICT|1-1,A,B|5");
            assertTrue(p.input.readLine().matches("VERDICT[|](YES|NO)"));
            p.noMoreActions();
        }
    }

    @Test void retargetsOnlyOnceForDepartedNightAndVoteTargets() throws Exception {
        for (String phase : List.of("NIGHT", "VOTE")) {
            var llm = new SlowLlm();
            try (Peer p = new Peer(llm)) {
                String action = phase.equals("NIGHT") ? "POLICE_CHECK" : "VOTE";
                p.output.println("GAME_STATE|" + phase + "|1-1,A,B|3");
                String first = p.input.readLine();
                assertTrue(first.equals(action + "|A") || first.equals(action + "|B"));
                String target = first.substring(action.length() + 1);
                p.output.println("PLAYER_DIED|" + target + "|DISCONNECT");
                p.output.println("ERROR|gone|" + action + "|INVALID_TARGET");
                assertEquals(action + (target.equals("A") ? "|B" : "|A"), p.input.readLine());
                p.output.println("ERROR|duplicate|" + action + "|INVALID_TARGET");
                p.noMoreActions();
                assertEquals(0, llm.calls.get());
            }
        }
    }

    @Test void ignoresLateAnswerAfterPhaseChange() throws Exception {
        var llm = new SlowLlm();
        try (Peer p = new Peer(llm)) {
            p.output.println("GAME_STATE|NIGHT|1-1,A,B|10");
            assertTrue(llm.entered.await(3, TimeUnit.SECONDS));
            p.output.println("PHASE_CHANGE|DAY_RESULT|5");
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (!p.bot.memorySnapshot().phase().name().equals("DAY_RESULT") && System.nanoTime() < end)
                Thread.sleep(10);
            assertEquals("DAY_RESULT", p.bot.memorySnapshot().phase().name());
            llm.finish.countDown();
            p.noMoreActions();
        }
    }

    @Test void fallbackBeatsSlowResponseAndExcludesDeadPlayer() throws Exception {
        var llm = new SlowLlm();
        try (Peer p = new Peer(llm)) {
            p.output.println("GAME_STATE|NIGHT|1-1,A,B|5");
            assertTrue(llm.entered.await(3, TimeUnit.SECONDS));
            p.output.println("PLAYER_DIED|A|DISCONNECT");
            assertEquals("POLICE_CHECK|B", p.input.readLine());
            llm.finish.countDown();
            p.noMoreActions();
        }
    }

    @Test void lateChatIsCancelledByANewerHumanMessage() throws Exception {
        var llm = new SlowLlm();
        try (Peer p = new Peer(llm)) {
            p.output.println("GAME_STATE|DAY_TALK|1-1,A,B|20");
            p.output.println("CHAT|A|1-1 너 수상해");
            p.output.println("TALK_POLL|7|HUMAN");
            assertTrue(p.input.readLine().startsWith("TALK_BID|7|"));
            p.output.println("TALK_GRANT|7|1600");
            assertTrue(llm.entered.await(2, TimeUnit.SECONDS));
            p.output.println("CHAT|A|잠깐 다른 얘기부터");
            p.output.println("TALK_POLL|8|HUMAN");
            assertTrue(p.input.readLine().startsWith("TALK_BID|8|"));
            llm.finish.countDown();
            p.noMoreActions();
        }
    }

    @Test void slowChatFallsBackOnlyOnceAndWaitsForServerAck() throws Exception {
        var llm = new SlowLlm();
        try (Peer p = new Peer(llm)) {
            p.output.println("GAME_STATE|DAY_TALK|1-1,A,B|20");
            p.output.println("CHAT|A|1-1 너 수상해");
            p.output.println("TALK_POLL|18|HUMAN");
            assertTrue(p.input.readLine().startsWith("TALK_BID|18|"));
            p.output.println("TALK_GRANT|18|900");
            String response = p.input.readLine();
            assertTrue(response.startsWith("TALK_LINE|18|"));
            assertTrue(response.length() > 13);
            assertEquals(0, p.bot.memorySnapshot().spokenThisDay());
            p.output.println("TALK_SENT|18");
            llm.finish.countDown();
            p.noMoreActions();
            assertEquals(1, p.bot.memorySnapshot().spokenThisDay());
            assertEquals(1, llm.calls.get());
        }
    }
}
