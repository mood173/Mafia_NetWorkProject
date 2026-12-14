package com.mafia.server.lobby;

import com.mafia.common.model.Phase;
import com.mafia.common.protocol.*;
import com.mafia.server.game.GameSession;
import com.mafia.server.net.Session;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.LongSupplier;
import static com.mafia.common.protocol.MessageType.*;

/** 게임 잠금 안에서만 실행. 봇의 개인 정보 없이 점수와 시간으로 방 전체의 토론을 조율한다. */
final class ConversationDirector {
    private final Room room;
    private final GameSession game;
    private final LongSupplier clock;
    private final Map<Session,Integer> bids = new LinkedHashMap<>();
    private final Map<Session,Long> typing = new HashMap<>();
    private final Set<String> spoken = new HashSet<>();
    private ApiBudgetManager budget;
    private long epoch, turn, due, holdUntil, lastActivity, expires;
    private int chain, limit, silence;
    private boolean demo, collecting, human, started;
    private String last = "", line;
    private Session speaker;

    ConversationDirector(Room room, GameSession game) {
        this(room, game, () -> System.nanoTime() / 1_000_000L);
    }

    ConversationDirector(Room room, GameSession game, LongSupplier clock) {
        this.room = room;
        this.game = game;
        this.clock = clock;
    }

    void phase(String phase, int seconds) {
        epoch++;
        clearTurn();
        typing.clear();
        if (!phase.equals("DAY_TALK") || seconds <= 2 || room.bots().isEmpty()) return;
        demo = seconds <= 20;
        budget = new ApiBudgetManager(demo);
        limit = demo ? 3 : 4;
        silence = demo ? 4000 : 7000;
        chain = 0;
        human = started = false;
        last = "";
        typing.clear();
        spoken.clear();
        lastActivity = clock.getAsLong();
        holdUntil = due = lastActivity + (demo ? 350 : 650);
        schedule(epoch);
    }

    private void schedule(long expected) {
        CompletableFuture.delayedExecutor(150, TimeUnit.MILLISECONDS).execute(() -> {
            synchronized (game) {
                if (expected != epoch || game.phase() != Phase.DAY_TALK || game.remainingSeconds() <= 1) return;
                tick();
                schedule(expected);
            }
        });
    }

    private void clearTurn() {
        turn++;
        collecting = false;
        bids.clear();
        speaker = null;
        line = null;
    }

    void humanChat(Session from) {
        if (game.phase() != Phase.DAY_TALK) return;
        typing.remove(from);
        clearTurn();
        chain = 0;
        human = true;
        lastActivity = clock.getAsLong();
        due = lastActivity + 400;
    }

    void receive(Session from, Message m) {
        long now = clock.getAsLong();
        if (m.type() == TYPING) {
            if (!room.bots().contains(from) && typing.getOrDefault(from, 0L) <= now + 1200) {
                typing.put(from, now + 1700);
                String who = game.chatMessage(from.name(),"").field(0);
                room.broadcast(Message.of(TYPING, who));
            }
            return;
        }
        if (budget == null || !room.bots().contains(from) || !Long.toString(turn).equals(m.field(0))) return;
        if (m.type() == TALK_BID && collecting && budget.allowed(from.name())) {
            int score = Math.min(150, Integer.parseInt(m.field(1)));
            if (score > 0) bids.putIfAbsent(from, score);
        }
        if (m.type() == TALK_LINE && speaker == from && line == null && now < expires) {
            line = m.field(1).strip();
            holdUntil = now;
            if (!demo) due = Math.max(due, Math.min(expires-200, now+line.length()*32L));
            if (line.isBlank() || line.length() > 70 || spoken.contains(normalize(line))) {
                clearTurn();
                due = now + 600;
            }
        }
    }

    private boolean eligible(Session bot) {
        return room.bots().contains(bot) && game.canChat(bot.name());
    }

    private static String normalize(String text) {
        return text.replaceAll("[^가-힣a-zA-Z0-9]", "");
    }

    void tick() {
        long now = clock.getAsLong();
        typing.entrySet().removeIf(e -> e.getValue() <= now || !game.canChat(e.getKey().name()));
        if (!typing.isEmpty() || now < due || game.remainingSeconds() <= 1) return;
        if (speaker != null) {
            if (!eligible(speaker) || now >= expires) {
                clearTurn();
                due = now + 250;
            } else if (line != null) {
                last = speaker.name();
                spoken.add(normalize(line));
                speaker.send(Message.of(TALK_SENT, Long.toString(turn)));
                room.broadcast(game.chatMessage(last, line));
                human = false;
                started = true;
                lastActivity = now;
                due = now + (++chain >= limit ? silence : demo ? 550 : 1300);
                clearTurn();
            }
            return;
        }
        if (now < holdUntil) return;
        if (!collecting) {
            boolean restart = now - lastActivity >= silence;
            if (restart) chain = 0;
            String kind = human ? "HUMAN" : !started ? "OPEN" : restart ? "BREAK" : "FOLLOW";
            if (started && !human && game.remainingSeconds() <= (demo ? 5 : 14)) kind = "FINAL";
            Message poll = Message.of(TALK_POLL, Long.toString(turn), kind);
            for (Session bot : room.bots()) {
                if (eligible(bot) && budget.allowed(bot.name())) bot.send(poll);
            }
            collecting = true;
            due = now + 250;
            return;
        }
        collecting = false;
        int best = Integer.MIN_VALUE;
        for (var bid : bids.entrySet()) {
            Session bot = bid.getKey();
            if (!eligible(bot)) continue;
            int score = bid.getValue() - budget.used(bot.name()) * 5;
            if (last.equals(bot.name()) && !human && bid.getValue() < 120) score -= 65;
            if (score > best) { speaker = bot; best = score; }
        }
        if (speaker == null || !budget.reserve(speaker.name())) {
            clearTurn();
            due = now + 900;
            return;
        }
        int timeout = Math.min(demo ? 1600 : 3000, (game.remainingSeconds() - 1) * 1000);
        speaker.send(Message.of(TALK_GRANT, Long.toString(turn), Integer.toString(timeout)));
        holdUntil = now + timeout;
        expires = now + timeout + 2800;
        int pause = human || best >= 85 ? 450 : demo ? 900 : 1450;
        due = now + pause + ThreadLocalRandom.current().nextInt(demo ? 450 : 1200);
    }
}
