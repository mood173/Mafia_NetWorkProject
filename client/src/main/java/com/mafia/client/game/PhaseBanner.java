package com.mafia.client.game;
import com.mafia.client.stream.ClientState;
import com.mafia.client.ui.Theme;
import javax.swing.*;
import java.awt.*;
/**
 * 게임 화면 맨 위 한 줄: 내 이름, 직업, 단계, 남은 시간, 생존 여부, 오늘의 사건. 0.2초마다 다시 그려 남은 시간을 줄인다.
 * 단계마다 배경색과 그림(해·달·투표함 등)을 바꾼다. 남은 10초부터는 시간이 붉게 보인다.
 */
public final class PhaseBanner extends JLabel {
    private final ClientState state;
    private final Timer timer;
    public PhaseBanner(ClientState state){
        this.state=state;timer=new Timer(200,e->render());
        setOpaque(true);setForeground(Theme.TEXT);setFont(Theme.font(Font.BOLD,17));setIconTextGap(12);
        setBorder(BorderFactory.createEmptyBorder(8,14,8,14));
    }
    public void render(){
        var phase=state.phase();int left=state.remainingSeconds();
        setBackground(Theme.phaseColor(phase));setIcon(Theme.icon(Theme.phaseIcon(phase),40));
        String time=left<=10&&left>0?"<font color='#ff6b6b'>"+left+"초</font>":left+"초";
        String event=state.todayEvent().isEmpty()?"":"&nbsp;&nbsp;<font color='#b48cff'>사건: "+state.todayEventName()+"</font>";
        String nominee=state.nominee().isBlank()?"":" · "+state.nominee();
        setText("<html><font size='+1'>"+Words.phase(phase.name())+nominee+"</font>&nbsp;&nbsp;남은 시간 "+time+event
                +"<br><font color='#c9ccd6' size='-1'>"+state.myName()+" · "+Words.role(state.myRole())+" · "+(state.amAlive()?"생존":"관전")+"</font></html>");
    }
    public void start(){render();timer.start();}public void stop(){timer.stop();}
}
