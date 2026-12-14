package com.mafia.client.scene;
import com.mafia.client.net.Connection;
import com.mafia.client.stream.*;
import com.mafia.client.game.Words;
import com.mafia.common.protocol.*;
import javax.swing.*;
import java.awt.*;
import com.mafia.client.ui.Theme;
/**
 * 결과 화면: 이긴 편과 전원의 직업을 보인다.
 * "대기방으로 돌아가기"는 누른 사람만 대기실로 옮긴다. 다른 사람이 다시 준비해도 내 결과 화면은 닫히지 않는다.
 */
public final class ResultScene implements Scene {
    private final JPanel panel=new JPanel(new BorderLayout());private final JLabel result=new JLabel();
    private final JTextArea roles=new JTextArea();private final ClientState state;
    public ResultScene(ClientState state,Connection connection){this(state,connection,null);}
    public ResultScene(ClientState state,Connection connection,Runnable onReturnToRoom){
        this.state=state;roles.setEditable(false);roles.setLineWrap(true);roles.setWrapStyleWord(true);roles.setFont(Theme.font(Font.PLAIN,16));Theme.pad(roles,10);Theme.pad(panel,16);
        result.setFont(Theme.font(Font.BOLD,30));result.setHorizontalAlignment(SwingConstants.CENTER);result.setHorizontalTextPosition(SwingConstants.CENTER);result.setVerticalTextPosition(SwingConstants.BOTTOM);result.setBorder(BorderFactory.createEmptyBorder(8,0,16,0));
        panel.add(result,BorderLayout.NORTH);panel.add(new JScrollPane(roles));
        JPanel buttons=new JPanel();
        if(onReturnToRoom!=null){
            JButton again=new JButton("대기방으로 돌아가기");
            again.addActionListener(e->{onReturnToRoom.run();connection.send(Message.of(MessageType.READY,"false"));});
            buttons.add(again);
        }
        JButton back=new JButton("방에서 나가 로비로");back.addActionListener(e->connection.send(Message.of(MessageType.LEAVE_ROOM)));buttons.add(back);
        panel.add(buttons,BorderLayout.SOUTH);
    }
    public JComponent view(){return panel;}public void onEnter(){render();}
    private void render(){
        result.setText(state.winner().isEmpty()?"":Words.team(state.winner())+" 승리");
        boolean mafia="MAFIA".equals(state.winner());
        result.setIcon(state.winner().isEmpty()?null:Theme.icon(mafia?"win_mafia":"win_citizen",160));
        result.setForeground(mafia?Theme.DEATH:Theme.POLICE);
        StringBuilder lines=new StringBuilder();
        if(!state.reveal().isEmpty())for(String entry:state.reveal().split(",")){
            String[] pair=entry.split(":",2);lines.append(pair[0]).append(" : ").append(pair.length==2?Words.role(pair[1]):"").append("\n");
        }
        if(!state.history().isEmpty()) {
            lines.append("\n── 게임 타임라인 ──\n");
            state.history().forEach(line -> lines.append(line).append('\n'));
        }
        roles.setText(lines.toString());
        roles.setCaretPosition(0);
    }
    public void onMessage(Message message){render();}
}
