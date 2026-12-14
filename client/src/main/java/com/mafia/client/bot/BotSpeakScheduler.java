package com.mafia.client.bot;

import java.util.*;

/** 한 클라이언트가 소유한 봇의 성격 배정과 밤·투표 호출 분산. 방 전체의 발언권은 서버가 결정한다. */
public final class BotSpeakScheduler {
    private final List<String> names = new ArrayList<>();
    private final List<BotPersonality> deck = new ArrayList<>();

    public synchronized void register(String name) {
        if (!names.contains(name)) names.add(name);
    }

    public synchronized void unregister(String name) { names.remove(name); }

    synchronized BotPersonality nextPersonality() {
        if (deck.isEmpty()) {
            deck.addAll(Arrays.asList(BotPersonality.values()));
            Collections.shuffle(deck);
        }
        return deck.remove(deck.size() - 1);
    }

    public synchronized long nextActionDelayMillis(String name) {
        return 500L + Math.min(4, Math.max(0, names.indexOf(name))) * 250L;
    }
}
