package com.mafia.server.lobby;

import java.util.HashMap;
import java.util.Map;

/** 응답 실패와 취소도 호출로 계산한다. 발언마다 모델을 최대 한 번만 호출한다. */
final class ApiBudgetManager {
    private final int totalLimit, perBot;
    private final Map<String,Integer> grants = new HashMap<>();
    private int total;

    ApiBudgetManager(boolean demo) {
        totalLimit = demo ? 6 : 18;
        perBot = demo ? 3 : 6;
    }

    int used(String name) { return grants.getOrDefault(name, 0); }
    boolean allowed(String name) { return total < totalLimit && used(name) < perBot; }
    boolean reserve(String name) {
        if (!allowed(name)) return false;
        total++;
        grants.merge(name, 1, Integer::sum);
        return true;
    }
}
