package com.mafia.client.bot;

import java.util.*;

/** 한 판에서 들은 말을 이름을 뺀 문장 틀로 기억한다. 날이 바뀌어도 지우지 않는다. */
final class SaidLines {
    private final Set<String> frames = new HashSet<>();

    /** "1-3 누구 찍을 거야?"와 "경탁 누구 찍을 거야? ㅋㅋ"는 같은 틀이다. */
    static String frame(String line, Collection<String> roster) {
        String plain = line.replaceFirst("^(음(…|\\.{3}) |다시 말하면 |잠깐, )+", "").replaceAll("ㅋ+", "");
        return ClaimTracker.maskNames(plain, roster).replaceAll("[^\\p{L}\\p{N}〈〉]", "");
    }

    void add(String line, Collection<String> roster) {
        String frame = frame(line, roster);
        if (!frame.isEmpty()) frames.add(frame);
    }

    boolean has(String line, Collection<String> roster) { return frames.contains(frame(line, roster)); }
}
