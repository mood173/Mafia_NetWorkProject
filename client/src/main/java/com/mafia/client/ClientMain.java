package com.mafia.client;
import com.mafia.client.net.*;
import com.mafia.client.stream.*;
import com.mafia.client.scene.*;
import com.mafia.client.game.*;
import com.mafia.client.ui.*;
import com.mafia.common.protocol.MessageCodec;
import javax.swing.*;

/**
 * 클라이언트를 켜는 곳. 화면 다섯 개를 등록하고 서버 연결을 붙인다. --offline으로 켜면 서버 없이 화면만 시험한다.
 * --demo로 켜면 방장에게 "다음 단계로 (시연)" 버튼이 보인다(서버도 --demo여야 받아 준다).
 */
public final class ClientMain {
    public static void main(String[] args){SwingUtilities.invokeLater(()->assemble(args));}
    private static void assemble(String[] args){
        com.mafia.client.ui.Theme.apply(); // 어두운 테마를 화면을 만들기 전에 한 번 적용한다
        java.util.List<String> options=java.util.List.of(args);boolean demo=options.contains("--demo");
        SocketConnection socket=options.contains("--offline")?null:new SocketConnection(new MessageCodec(),SwingUtilities::invokeLater);
        Connection connection=socket==null?new OfflineConnection():new GameConnection(socket);
        JFrame frame=new JFrame("마피넷");var logo=com.mafia.client.ui.Theme.icon("phase_night",64);if(logo!=null)frame.setIconImage(logo.getImage());
        GameStream stream=new GameStream(frame);
        var scenes=stream.scenes();var state=stream.state();
        scenes.register(SceneId.MAIN,new MainScene(connection));
        scenes.register(SceneId.LOBBY,new LobbyScene(connection));
        // 테스트 봇 버튼은 실제 서버에 연결할 때만 둔다.
        var bots = socket == null ? null : new com.mafia.client.bot.RoomBotFiller(socket, state);
        if (bots != null) stream.onRoomExit(bots::close);
        scenes.register(SceneId.ROOM, new RoomScene(state, connection, bots));
        scenes.register(SceneId.GAME,new GameScene(state,connection,new PhaseBanner(state),new VotePanel(state,connection),new AbilityPanel(state,connection),new ChatPanel(connection),demo));
        scenes.register(SceneId.RESULT,new ResultScene(state,connection,stream::returnToRoom));
        WiringCheck.orFail(scenes);connection.setListener(stream);stream.start(SceneId.MAIN);
    }
}
