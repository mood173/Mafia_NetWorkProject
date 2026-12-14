package com.mafia.client.scene;
import com.mafia.client.net.Connection;
import com.mafia.client.ui.ChatPanel;
import com.mafia.client.bot.RoomBotFiller;
import static com.mafia.common.model.RoomRules.CAPACITY;
import com.mafia.client.stream.*;
import com.mafia.client.game.Words;
import com.mafia.common.protocol.*;
import javax.swing.*;
import java.awt.*;
import com.mafia.client.ui.Theme;
/**
 * 대기실 화면: 참가자와 준비 상태, 준비 버튼, 사건 횟수(방장만), 사건 종류 안내.
 * 사건 횟수를 고르면 요청만 보내고, 표시는 서버가 ROOM_EVENTS로 알려 준 값을 따른다.
 */
public final class RoomScene implements Scene {
    private final ClientState state;
    private final ChatPanel chat;
    private final JButton configure=new JButton("게임 규칙");
    private boolean adding;
    private final JLabel mode = new JLabel();
    private final JPanel panel=new JPanel(new BorderLayout(10,10));
    private final JLabel title=new JLabel();
    private final JTextArea people=new JTextArea();
    private static final String GUIDE=CAPACITY+"명 모두 준비하면 서버가 게임을 시작합니다.",CALLING_BOTS="테스트 봇을 부르는 중…";
    private final JLabel status=new JLabel(GUIDE);
    private final JButton ready=new JButton("준비");
    private final JButton addBots=new JButton("테스트 봇 추가");
    private final JRadioButton[] events=new JRadioButton[4]; // 사건 횟수 0~3
    public RoomScene(ClientState state,Connection connection){this(state,connection,null);}
    /** addTestBots가 있으면 "로비로 나가기" 옆에 빈자리를 테스트 봇으로 채우는 버튼을 둔다. */
    public RoomScene(ClientState state,Connection connection,Runnable addTestBots){
        this.state=state;
        chat = new ChatPanel(connection);
        chat.setBorder(BorderFactory.createTitledBorder("대기방 채팅"));
        people.setEditable(false);people.setFont(Theme.font(Font.PLAIN,16));Theme.pad(people,8);Theme.primary(ready);title.setFont(Theme.font(Font.BOLD,18));title.setForeground(Theme.GOLD);status.setForeground(Theme.SUB);mode.setForeground(Theme.SUB);
        JButton leave=new JButton("로비로 나가기");JPanel buttons=new JPanel();buttons.add(ready);buttons.add(leave);
        if(addTestBots!=null){
            if (addTestBots instanceof RoomBotFiller filler) {
                mode.setText("내 봇 설정 · " + filler.mode());
                filler.onFinished(error -> {
                    adding = false;
                    status.setText(error.isEmpty() ? GUIDE : error);
                    render();
                });
            }
            addBots.addActionListener(e -> {
                adding = true;
                addBots.setEnabled(false);
                status.setText(CALLING_BOTS);
                addTestBots.run();
            });
            buttons.add(addBots);
        }
        // 사건 횟수는 방장만 바꾼다. 고르면 요청만 보내고, 서버가 ROOM_EVENTS로 알려 준 값을 표시한다.
        buttons.add(new JLabel("사건 횟수"));ButtonGroup group=new ButtonGroup();
        for(int i=0;i<events.length;i++){
            String count=Integer.toString(i);events[i]=new JRadioButton(count);group.add(events[i]);buttons.add(events[i]);
            events[i].addActionListener(e->connection.send(Message.of(MessageType.ROOM_EVENTS,count)));
        }
        configure.addActionListener(e -> RuleDialog.open(panel,state.rules(),connection));
        buttons.add(configure);
        JPanel footer = new JPanel(new BorderLayout());
        JPanel info = new JPanel();
        info.add(status);
        info.add(mode);
        footer.add(buttons, BorderLayout.NORTH);
        footer.add(info, BorderLayout.SOUTH);
        ready.addActionListener(e->connection.send(Message.of(MessageType.READY,Boolean.toString(!state.ready().getOrDefault(state.myName(),false)))));
        leave.addActionListener(e->connection.send(Message.of(MessageType.LEAVE_ROOM)));
        // 오른쪽: 어떤 사건이 뜰 수 있는지 안내. 종류와 순서는 서버가 무작위로 정한다.
        JTextArea guide=new JTextArea();guide.setEditable(false);guide.setLineWrap(true);guide.setWrapStyleWord(true);guide.setOpaque(false);
        guide.setText("아침마다 아래 사건 가운데 하나가 무작위로 뜹니다. 한 판에 몇 번 뜰지는 방장이 정합니다.\n\n"+String.join("\n\n",Words.EVENT_GUIDE));
        JPanel events=new JPanel(new BorderLayout(0,6));events.add(Theme.heading("사건 종류"),BorderLayout.NORTH);guide.setForeground(Theme.TEXT);events.add(guide);
        events.setPreferredSize(new Dimension(280,0));
        JPanel center = new JPanel(new BorderLayout(0, 8));
        people.setRows(CAPACITY + 1);
        JScrollPane roster = new JScrollPane(people);
        roster.setBorder(BorderFactory.createTitledBorder("참가자"));
        center.add(roster, BorderLayout.NORTH);
        center.add(chat);
        Theme.pad(panel,12);
        panel.add(title, BorderLayout.NORTH);
        panel.add(center);
        panel.add(events, BorderLayout.EAST);
        panel.add(footer, BorderLayout.SOUTH);
    }
    private void render(){
        title.setText("방 "+state.roomId()+" / "+state.roomName()+" / 방장 "+state.host()+(state.roomCode().isEmpty()?"":" / 코드 "+state.roomCode())+" / 사건 "+state.roomEvents()+"번");
        chat.roster(state);
        title.setText(title.getText()+" / "+(state.rules().dayFirst()?"낮 시작":"밤 시작")
                +(state.rules().trial()?" · 최후변론 → 처형 찬반":" · 즉시 집행"));
        boolean host=state.host().equals(state.myName());
        configure.setEnabled(host);
        for(int i=0;i<events.length;i++){events[i].setSelected(i==state.roomEvents());events[i].setEnabled(host);}
        people.setText("");state.ready().forEach((name,r)->people.append((r?"●  ":"○  ")+name+"   "+(r?"준비 완료":"대기")+"\n"));
        ready.setText(state.ready().getOrDefault(state.myName(),false)?"준비 취소":"준비");
        if (state.ready().size() >= CAPACITY && adding) {
            adding = false;
            status.setText(GUIDE);
        }
        addBots.setEnabled(!adding && state.ready().size() < CAPACITY);
    }

    public JComponent view() { return panel; }

    public void onEnter() {
        adding = false;
        status.setText(GUIDE);
        chat.reset();
        render();
    }

    public void onMessage(Message m) {
        if (m.type() == MessageType.CHAT) {
            chat.accept(m);
            return;
        }
        render();
        if (m.type() == MessageType.ERROR) status.setText(m.field(0));
    }
}
