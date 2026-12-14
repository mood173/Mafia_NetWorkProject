package com.mafia.client.ui;
import com.mafia.client.net.Connection;
import com.mafia.client.stream.ClientState;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.*;
import javax.swing.*;
import java.awt.*;
/**
 * 채팅 패널. 받을 사람은 서버가 정하고, 이 패널은 지금 내 채팅이 어느 대화방으로 가는지만 보여 준다.
 * 대기방·낮 토론·투표는 전체, 밤의 살아 있는 마피아는 마피아끼리, 죽은 사람은 사망자끼리.
 */
public final class ChatPanel extends JPanel implements com.mafia.client.ui.ChatView {
    public JComponent view(){return this;}
    private final JTextArea log=new JTextArea(9,40);
    private final JTextField input=new JTextField(24);
    private boolean talking;
    private long lastTyping;
    private final JButton send=new JButton("채팅 보내기");
    private final JLabel scope=new JLabel("전체");
    public ChatPanel(Connection connection){
        setLayout(new BorderLayout());log.setEditable(false);log.setLineWrap(true);log.setWrapStyleWord(true); // 긴 채팅은 줄을 바꿔 보여 준다
        add(new JScrollPane(log));JPanel row=new JPanel(new BorderLayout(5,0));row.setBorder(BorderFactory.createEmptyBorder(6,0,0,0));row.add(scope,BorderLayout.WEST);row.add(input);row.add(send, BorderLayout.EAST);scope.setForeground(Theme.GOLD);add(row,BorderLayout.SOUTH);
        input.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { notifyTyping(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { notifyTyping(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { notifyTyping(); }
            private void notifyTyping() {
                if (!talking || !input.isFocusOwner() || input.getText().isBlank()) return;
                long now = System.nanoTime();
                if (lastTyping != 0 && now - lastTyping < 700_000_000L) return;
                lastTyping = now;
                connection.send(Message.of(MessageType.TYPING));
            }
        });
        java.awt.event.ActionListener submit = e -> {
            String text = input.getText();
            if (text.isBlank()) return;
            if (text.length() > com.mafia.common.model.RoomRules.MAX_CHAT_LENGTH) {
                log.append("채팅은 500자까지 입력할 수 있습니다.\n");
                return;
            }
            connection.send(Message.of(MessageType.CHAT, text));
            input.setText("");
        };
        send.addActionListener(submit);input.addActionListener(submit); // 입력창에서 Enter를 눌러도 전송
    }
    public void accept(Message m){
        if(m.type()==MessageType.CHAT)log.append(m.field(0)+": "+m.field(1)+"\n");
        if(m.type()==MessageType.TEAM_CHAT)log.append("["+("MAFIA".equals(m.field(0))?"마피아":"사망자")+"] "+m.field(1)+": "+m.field(2)+"\n");
    }
    public void reset(){log.setText("");input.setText("");}
    public void render(ClientState state){
        Phase p=state.phase();boolean inGame=state.participants().contains(state.myName())&&p!=Phase.WAITING&&p!=Phase.GAME_END;
        boolean everyone=state.amAlive()&&(p==Phase.DAY_TALK||p==Phase.VOTE);
        String room;
        if(inGame&&!state.amAlive())room="사망자끼리";
        else if(state.amAlive()&&p==Phase.NIGHT&&"MAFIA".equals(state.myRole()))room="마피아끼리";
        else if(everyone)room="전체";
        else room=null;
        boolean active=room!=null;
        talking=everyone&&p==Phase.DAY_TALK; // "입력 중" 알림은 전체 토론에서만 (봇 토론용)
        input.setEnabled(active);send.setEnabled(active);
        scope.setText(active?room:"채팅 불가");
        scope.setForeground(room==null?Theme.SUB:room.equals("마피아끼리")?Theme.DEATH:room.equals("사망자끼리")?Theme.SUB:Theme.GOLD);
    }
}
