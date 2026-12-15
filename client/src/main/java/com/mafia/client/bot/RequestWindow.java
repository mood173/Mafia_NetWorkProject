package com.mafia.client.bot;

import java.util.ArrayDeque;

/** 같은 JVM에서 실행되는 봇들이 공유하는 호출 상한 및 429 휴지기. */
final class RequestWindow {
    /** 토론 한 번에 쓰는 분당 호출 수. 기본 한도는 모두 발언에 쓴다. */
    static final int TALK_RESERVE = 12;
    private record Call(long time,int chars) {}
    private final ArrayDeque<Call> sent = new ArrayDeque<>();
    private int input;
    private long tokens;
    private final int maxInput=Integer.getInteger("mafia.maxCharsPerMinute",180000);
    synchronized void tokens(long used){tokens+=Math.max(0,used);}
    private final int limit;
    private long resumeAt;
    private long calls, skipped, throttled;
    RequestWindow(int limit) { this.limit=Math.max(1,limit); }

    synchronized boolean acquire(long now) {
        return acquire(now,0);
    }
    synchronized boolean acquire(long now,int chars) {
        return acquire(now,chars,0);
    }
    /** reserve만큼은 발언 몫으로 남긴다. 남는 호출이 있을 때만 다른 요청을 허용한다. */
    synchronized boolean acquire(long now,int chars,int reserve) {
        while (!sent.isEmpty() && now-sent.peekFirst().time()>=60_000) input-=sent.removeFirst().chars();
        if (now<resumeAt || sent.size()>=limit-reserve || input+chars>maxInput) {
            skipped++;
            return false;
        }
        sent.addLast(new Call(now,chars));
        input+=chars;
        calls++;
        return true;
    }

    synchronized void throttle(long now, long seconds) {
        throttled++;
        resumeAt=Math.max(resumeAt,now+1000L*Math.max(1,Math.min(3600,seconds)));
    }

    synchronized String summary() {
        return "호출 "+calls+" / 건너뜀 "+skipped+" / 429 "+throttled+" / 보고된 토큰 "+tokens;
    }
}
