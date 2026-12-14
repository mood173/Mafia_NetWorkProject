package com.mafia.client.bot;

import java.util.*;

/** 이 봇 자신이 받은 경찰 결과와 목격 단서만 확정 정보로 사용한다. */
final class SuspicionTracker {
    private final Map<String,Integer> doubt = new HashMap<>(), trust = new HashMap<>();
    private final Map<String,Boolean> verified = new LinkedHashMap<>();
    private final Map<String,String> reason = new HashMap<>();

    void verify(String who, boolean mafia) {
        verified.put(who, mafia);
        reason.put(who, mafia ? "직접 조사한 마피아" : "직접 확인한 비마피아");
    }

    boolean cleared(String who) { return Boolean.FALSE.equals(verified.get(who)); }
    boolean guilty(String who) { return Boolean.TRUE.equals(verified.get(who)); }
    boolean known(String who) { return verified.containsKey(who); }
    String reason(String who) { return reason.getOrDefault(who, "근거 부족"); }

    void adjust(String who, int delta, String why) {
        if (who.isEmpty() || who.equals("???") || known(who)) return;
        doubt.put(who, clamp(doubt.getOrDefault(who, 35) + delta));
        trust.put(who, clamp(trust.getOrDefault(who, 50) - delta / 2));
        reason.put(who, why);
    }

    private int clamp(int n) { return Math.max(0, Math.min(100, n)); }
    int score(String who) {
        if (known(who)) return guilty(who) ? 100 : 0;
        return clamp(doubt.getOrDefault(who, 35) + (50 - trust.getOrDefault(who, 50)) / 3);
    }

    String summary(List<String> others) {
        return others.stream().map(p -> p + " 의심 " + score(p) + " 신뢰 "
                + (known(p) ? 100 - score(p) : trust.getOrDefault(p, 50)) + " (" + reason(p) + ")")
                .toList().toString();
    }
}
