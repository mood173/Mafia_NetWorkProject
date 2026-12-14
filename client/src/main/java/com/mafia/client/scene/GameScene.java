package com.mafia.client.scene;
import com.mafia.client.net.Connection;
import com.mafia.client.stream.*;
import com.mafia.client.game.*;
import com.mafia.client.character.AbilityView;
import com.mafia.client.ui.ChatView;
import com.mafia.client.ui.Theme;
import javax.swing.text.*;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.*;
import javax.swing.*;
import java.awt.*;
import java.util.*;
/**
 * 게임 화면. 위는 단계 표시줄, 왼쪽은 참가자 생존 목록, 가운데는 게임 기록과 채팅, 아래는 능력·투표 버튼.
 * 화면은 판단하지 않는다. 서버가 보낸 메시지를 그대로 보여 주고, 거절 응답을 받으면 그 요청의 버튼만 다시 연다.
 */
public final class GameScene implements Scene {
    private final ClientState state;private final JPanel panel=new JPanel(new BorderLayout(10,10));
    private final DefaultListModel<String> alive=new DefaultListModel<>();
    private final PhaseBanner banner;private final VotePanel votes;
    private final AbilityView abilities;private final ChatView chat;
    private final JTextPane notice=new JTextPane();
    // 시연 모드(--demo)에서 방장에게만 보이는 "다음 단계로" 버튼. 촬영·테스트용이며 서버도 --demo일 때만 받는다.
    private final boolean demo;private final JButton skip=new JButton("다음 단계로 (시연)");
    public GameScene(ClientState state,Connection connection,PhaseBanner banner,VotePanel votes,AbilityView abilities,ChatView chat){
        this(state,connection,banner,votes,abilities,chat,false);
    }
    public GameScene(ClientState state,Connection connection,PhaseBanner banner,VotePanel votes,AbilityView abilities,ChatView chat,boolean demo){
        this.state=state;this.demo=demo;this.banner=banner;this.votes=votes;this.abilities=abilities;this.chat=chat;
        // 위: 단계 표시줄, 오른쪽 끝에 시연용 "다음 단계로" 버튼 (아래 줄은 버튼이 많아 넘치면 잘린다).
        Theme.pad(panel,10);
        JPanel top=new JPanel(new BorderLayout(10,0));top.add(banner);top.add(skip,BorderLayout.EAST);panel.add(top,BorderLayout.NORTH);
        // 왼쪽: 참가자 목록. 생존자는 파란 얼굴, 사망자는 회색에 취소선.
        JList<String> people=new JList<>(alive);people.setCellRenderer(new PlayerCell());people.setFixedCellHeight(44);
        JScrollPane peopleScroll=new JScrollPane(people);peopleScroll.setPreferredSize(new Dimension(190,0));
        panel.add(titled("참가자",peopleScroll),BorderLayout.WEST);
        // 가운데는 게임 기록(서버 안내)과 채팅을 반반으로 나눈다. 게임 기록을 먼저 넣는다. 기록은 종류별로 색을 달리한다.
        JPanel center=new JPanel(new GridLayout(1,2,10,0));notice.setEditable(false);
        center.add(titled("게임 기록",new JScrollPane(notice)));center.add(titled("채팅",chat.view()));panel.add(center);
        JPanel bottom=new JPanel();bottom.add(abilities.view());bottom.add(votes);JButton leave=new JButton("게임 나가기");bottom.add(leave);
        skip.setVisible(false);skip.addActionListener(e->connection.send(Message.of(MessageType.SKIP_PHASE)));
        leave.addActionListener(e->connection.send(Message.of(MessageType.LEAVE_ROOM)));panel.add(bottom,BorderLayout.SOUTH);
    }
    /** 제목을 단 칸. 안쪽 부품은 가운데를 가득 채운다. */
    private static JPanel titled(String title,JComponent body){
        JPanel box=new JPanel(new BorderLayout(0,4));box.add(Theme.heading(title),BorderLayout.NORTH);box.add(body);return box;
    }
    /** 게임 기록에 한 줄을 색을 넣어 붙이고, 맨 아래로 내린다. */
    private void log(Color color,String line){
        StyledDocument doc=notice.getStyledDocument();SimpleAttributeSet a=new SimpleAttributeSet();StyleConstants.setForeground(a,color);
        try{doc.insertString(doc.getLength(),line+"\n",a);}catch(BadLocationException ignored){}
        notice.setCaretPosition(doc.getLength());
    }
    /** 참가자 한 줄: "이름 [생존]"/"이름 [사망]"을 얼굴 그림과 색으로 바꿔 보인다. */
    private static final class PlayerCell extends DefaultListCellRenderer {
        public Component getListCellRendererComponent(JList<?> list,Object value,int index,boolean selected,boolean focus){
            super.getListCellRendererComponent(list,value,index,selected,focus);
            String text=String.valueOf(value);boolean dead=text.endsWith("[사망]");String name=text.replace(" [생존]","").replace(" [사망]","");
            setIcon(Theme.icon(dead?"avatar_dead":"avatar_alive",32));setIconTextGap(10);setBorder(BorderFactory.createEmptyBorder(4,8,4,8));
            setText(dead?"<html><s>"+name+"</s> <font color='#ff6b6b' size='-1'>사망</font></html>":name);
            setForeground(dead?Theme.SUB:Theme.TEXT);setFont(Theme.font(Font.BOLD,14));
            if(!selected)setBackground(index%2==0?Theme.FIELD:Theme.PANEL);
            return this;
        }
    }
    public JComponent view(){return panel;}
    public void onEnter(){notice.setText("");chat.reset();banner.start();render();}
    public void onExit(){banner.stop();}
    private void render(){
        banner.render();
        alive.clear();
        Set<String> aliveSet=new HashSet<>(state.alive());
        if(!state.participants().isEmpty()){
            for(String name:state.participants()) alive.addElement(name+(aliveSet.contains(name)?" [생존]":" [사망]"));
        } else {
            for(String name:state.alive()) alive.addElement(name+" [생존]");
        }
        votes.render();abilities.render();chat.render(state);
        Phase now=state.phase();
        skip.setVisible(demo&&state.myName().equals(state.host())&&now!=Phase.WAITING&&now!=Phase.GAME_END);
    }
    public void onMessage(Message m){
        render();chat.accept(m);
        switch(m.type()){
            case RESUME -> {
                boolean submitted = Boolean.parseBoolean(m.field(0));
                abilities.restore(state.phase() == Phase.NIGHT && submitted);
                votes.restore((state.phase() == Phase.VOTE || state.phase()==Phase.VERDICT) && submitted);
                log(Theme.POLICE,"재접속 완료 · 현재 단계와 제출 상태를 복구했습니다.");
            }
            case ERROR -> {
                Rejection rejection=Rejection.from(m);
                log(Theme.ERROR,rejection.reason());
                // 거절된 요청의 버튼만 다시 연다. 채팅처럼 다른 요청이 거절된 것이면 건드리지 않고,
                // 이미 받아들여진 행동을 또 보낸 거절(ALREADY_DONE)이면 잠금을 그대로 둔다.
                if(rejection.code()!=RejectCode.ALREADY_DONE){
                    if(rejection.isAbout(MessageType.MAFIA_ATTACK,MessageType.DOCTOR_HEAL,MessageType.POLICE_CHECK)) abilities.unlockOnError();
                    else if(rejection.isAbout(MessageType.VOTE,MessageType.VERDICT)) votes.unlockOnError();
                }
            }
            case TIME_BALLOT -> log(Theme.TEXT,"토론 "+m.field(0)+"15초 요청 · "+m.field(1)+"표");
            case SYSTEM_CHAT -> log(Theme.TEXT,Words.notice(m.field(0)));
            case EVENT -> log(Theme.EVENT,"[사건] "+m.field(1));
            case VOTE_CAST -> log(Theme.VOTE,"공개 투표: "+m.field(0)+" → "+(m.field(1).isEmpty()?"기권":m.field(1)));
            case POLICE_RESULT -> log(Theme.POLICE,"조사 결과: "+m.field(0)+"님은 마피아"+(Boolean.parseBoolean(m.field(1))?"입니다":"가 아닙니다"));
            case NIGHT_RESULT -> log(m.field(0).isEmpty()?Theme.TEXT:Theme.DEATH,"밤 결과: "+(m.field(0).isEmpty()?"아무도 죽지 않았습니다":m.field(0)+" 사망"));
            case PLAYER_DIED -> log(Theme.DEATH,m.field(0)+" 사망 ("+Words.cause(m.field(1))+")");
            case VOTE_RESULT -> {
                String eliminated=m.field(0).isEmpty()?"처형 없음":m.field(0)+" 처형";
                String tally=m.field(1).isEmpty()?"":" ("+m.field(1)+")";
                log(Theme.VOTE,"투표 결과: "+eliminated+tally);
            }
            default -> { }
        }
        notice.setCaretPosition(notice.getDocument().getLength());
    }
}
