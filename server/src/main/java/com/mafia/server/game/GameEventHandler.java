package com.mafia.server.game;
import com.mafia.common.protocol.Message;
/**
 * 판 바깥(로비, 연결 처리)에서 판에 넣는 입력 세 가지: 시작, 플레이어의 요청, 접속 이탈.
 * 바깥은 이 인터페이스만 알고, 판 안의 단계나 규칙은 모른다.
 */
public interface GameEventHandler {
    void start();
    void onPlayerMessage(String playerName, Message message);
    void onPlayerLeft(String playerName);
    /** 시연 모드에서 방장이 지금 단계를 바로 끝낸다(촬영·테스트용). 권한 검사는 SkipPhaseHandler가 한다. */
    void skipPhase(String requester);
}
