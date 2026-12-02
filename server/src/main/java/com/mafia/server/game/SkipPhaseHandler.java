package com.mafia.server.game;

import com.mafia.common.protocol.*;
import com.mafia.server.engine.MessageHandler;
import com.mafia.server.net.Session;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 시연·테스트용 "다음 단계로"(SKIP_PHASE). 서버를 --demo로 켰을 때만, 방장만 쓸 수 있다.
 * 단계를 끝내는 일은 판(GameSession.skipPhase)이 시간 만료와 같은 길로 한다.
 */
public final class SkipPhaseHandler implements MessageHandler {
    private final boolean demo;
    private final Predicate<String> isHost;
    private final Function<String,GameEventHandler> games;

    public SkipPhaseHandler(boolean demo, Predicate<String> isHost, Function<String,GameEventHandler> games) {
        this.demo = demo; this.isHost = isHost; this.games = games;
    }

    public void handle(Session from, Message message) {
        if (!demo) { refuse(from, "시연 모드(--demo)에서만 넘길 수 있습니다"); return; }
        if (!isHost.test(from.name())) { refuse(from, "방장만 단계를 넘길 수 있습니다"); return; }
        GameEventHandler game = games.apply(from.name());
        if (game == null) refuse(from, "진행 중인 게임 없음");
        else game.skipPhase(from.name());
    }

    private static void refuse(Session from, String reason) {
        from.send(Rejection.of(reason, MessageType.SKIP_PHASE, RejectCode.NOT_ALLOWED_NOW).toMessage());
    }
}
