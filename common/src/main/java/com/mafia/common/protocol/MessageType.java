package com.mafia.common.protocol;

import java.util.EnumSet;
import java.util.Set;

/**
 * 메시지 종류 목록 (제안서 10.2에서 시작해 늘려 옴).
 * 괄호 안 숫자는 방향별 필드 개수이고, -1은 그 방향으로는 보내지 않는다는 뜻이다.
 * CHAT과 TEAM_CHAT의 마지막 필드만 '|'가 들어가도 나누지 않는다 (채팅 내용 보호).
 * 필드를 바꿀 때는 두 사람이 같이 바꾸고 노션 설계 문서에 남긴다.
 */
public enum MessageType {
    //                C→S  S→C
    LOGIN           ( 1,  -1),   // 닉네임
    LOGIN_OK        (-1,   1),   // 닉네임
    RESUME_KEY      ( 0,   1),   // 이번 판의 복귀 키 요청 / 개인별 일회용 키
    RESUME          ( 1,   1),   // 키 제출 / 현재 단계 행동 제출 여부
    RULES           ( 1,   1),
    TRIAL           (-1,   1),   // 변론 대상
    VERDICT         ( 1,  -1),   // YES / NO
    TIME_BALLOT     ( 1,   2),   // 방향, 서버 집계
    CLOCK_STATE     (-1,   1),   // 지금 시간 투표 불가 (조정 완료 또는 본인 투표 완료)
    HEAL_BLOCK      (-1,   1),   // 의사 개인에게만 전달
    HISTORY         (-1,   1),   // 종료 시에만 공개
    TYPING          ( 0,   1),   // 입력 중임만 알린다. 초안은 전송하지 않는다.
    TALK_POLL       (-1,   2),   // 차례 번호, 토론 상황
    TALK_BID        ( 2,  -1),   // 차례 번호, 개인 발언 우선순위
    TALK_GRANT      (-1,   2),   // 차례 번호, 응답 제한 시간(ms)
    TALK_LINE       ( 2,  -1),   // 차례 번호, 검증된 대사
    TALK_SENT       (-1,   1),   // 방에 실제로 전달된 발언 확인
    JOIN_BOT        ( 2,  -1),   // 방 번호, 비공개방 코드(공개방은 빈 값)
    ROOM_PAGE       ( 1,   3),   // 페이지 번호 / 현재 페이지, 전체 페이지, 목록
    ROOM_LIST       ( 0,   1),   // (요청) / "번호,이름,인원,진행여부;..."
    CREATE_ROOM     ( 2,  -1),   // 방 이름, PUBLIC 또는 PRIVATE
    ROOM_CODE       (-1,   1),   // 입장 코드
    JOIN_ROOM       ( 1,  -1),   // 방 번호
    JOIN_PRIVATE    ( 1,  -1),   // 입장 코드
    ROOM_STATE      (-1,   5),   // 방번호, 이름, PUBLIC/PRIVATE, 방장, 이름:true,...
    LEAVE_ROOM      ( 0,  -1),
    ROOM_LEFT       (-1,   1),
    PLAYER_JOIN     (-1,   1),   // 닉네임
    PLAYER_LEAVE    (-1,   1),   // 닉네임
    READY           ( 1,  -1),   // true 또는 false
    ROOM_EVENTS     ( 1,   1),   // 한 판의 사건 횟수 0~3. 방장이 대기방에서 정하고, 서버가 방 전체에 알린다
    GAME_START      (-1,   1),   // 참가자 "a,b,c,..."
    ROLE            (-1,   1),   // 직업 (개인 메시지)
    PHASE_CHANGE    (-1,   2),   // 단계, 제한 시간(초)
    CHAT            ( 1,   2),   // 내용 / 보낸 사람, 내용
    SYSTEM_CHAT     (-1,   1),   // 내용
    TEAM_CHAT       (-1,   3),   // 대화방 MAFIA 또는 DEAD, 보낸 사람, 내용. 밤의 마피아끼리·사망자끼리 대화 (그 대화방 사람에게만 보낸다)
    MAFIA_ATTACK    ( 1,  -1),   // 대상
    POLICE_CHECK    ( 1,  -1),   // 대상
    POLICE_RESULT   (-1,   2),   // 대상, true 또는 false (개인 메시지)
    DOCTOR_HEAL     ( 1,  -1),   // 대상
    NIGHT_RESULT    (-1,   1),   // 사망자 (없으면 빈 값)
    VOTE            ( 1,  -1),   // 대상 (기권이면 빈 값)
    VOTE_RESULT     (-1,   2),   // 처형자 (없으면 빈 값), 득표 "a:2,b:1"
    PLAYER_DIED     (-1,   2),   // 닉네임, 원인 ATTACK / VOTE / DISCONNECT
    GAME_STATE      (-1,   3),   // 단계, 생존자 "a,b,...", 남은 시간 (직업 정보 없음)
    GAME_END        (-1,   2),   // 승리 팀, 직업 공개 "a:MAFIA,b:CITIZEN,..."
    EVENT           (-1,   2),   // 사건 코드, 설명 "이름: 내용" (아침에 사건이 있는 날만)
    VOTE_CAST       (-1,   2),   // 투표자, 대상 (기권이면 빈 값). 공개 투표 사건이 있는 날만
    SKIP_PHASE      ( 0,  -1),   // (시연 모드 전용) 방장이 지금 단계를 바로 끝낸다. 촬영·테스트용
    ERROR           (-1,   3);   // 실패 사유, 거절된 요청 종류(없으면 빈 값), 사유 코드. Rejection으로만 만들고 읽는다

    private final int toServerFields;
    private final int toClientFields;

    MessageType(int toServerFields, int toClientFields) {
        this.toServerFields = toServerFields;
        this.toClientFields = toClientFields;
    }

    /** 이 방향의 필드 개수. 보내지 않는 방향이면 -1. */
    public int fields(Direction direction) {
        return direction == Direction.CLIENT_TO_SERVER ? toServerFields : toClientFields;
    }

    public boolean usedIn(Direction direction) {
        return fields(direction) >= 0;
    }

    /** 이 방향으로 오가는 메시지 종류 전부. 시작 검사(WiringCheck)에서 쓴다. */
    public static Set<MessageType> allUsedIn(Direction direction) {
        Set<MessageType> result = EnumSet.noneOf(MessageType.class);
        for (MessageType type : values()) {
            if (type.usedIn(direction)) result.add(type);
        }
        return result;
    }

    /** 마지막 필드에 '|'를 그대로 둘 수 있는 채팅 메시지인가. */
    public boolean keepsBarInLastField() {
        return this == CHAT || this == TEAM_CHAT;
    }

    /** 판 진행으로 넘기는 게임 커맨드. */
    public static Set<MessageType> gameCommands() {
        return EnumSet.of(MAFIA_ATTACK, POLICE_CHECK, DOCTOR_HEAL, VOTE, VERDICT, TIME_BALLOT);
    }
}
