package com.mafia.client.bot;

import java.util.ArrayDeque;

/** 같은 JVM에서 실행되는 봇들이 공유하는 호출 상한 및 429 휴지기. */
final class RequestWindow {
    private final ArrayDeque<Long> sent = new ArrayDeque<>();
    private final int limit;
    private long resumeAt;
    private long calls, skipped, throttled;
    RequestWindow(int limit) { this.limit=Math.max(1,limit); }

    synchronized boolean acquire(long now) {
        while (!sent.isEmpty() && now-sent.peekFirst()>=60_000) sent.removeFirst();
        if (now<resumeAt || sent.size()>=limit) {
            skipped++;
            return false;
        }
        sent.addLast(now);
        calls++;
        return true;
    }

    synchronized void throttle(long now, long seconds) {
        throttled++;
        resumeAt=Math.max(resumeAt,now+1000L*Math.max(1,Math.min(3600,seconds)));
    }

    synchronized String summary() {
        return "호출 "+calls+" / 건너뜀 "+skipped+" / 429 "+throttled;
    }
}
