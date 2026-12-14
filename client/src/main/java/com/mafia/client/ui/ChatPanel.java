package com.mafia.client.ui;
import com.mafia.client.net.Connection;
import com.mafia.client.stream.ClientState;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.*;
import javax.swing.*;
import java.awt.*;
/** 채팅 패널. 게임 중에는 살아 있는 사람만 토론·투표 단계에 보낼 수 있다. */
public final class ChatPanel extends JPanel implements com.mafia.client.ui.ChatView {
    public JComponent view(){return this;}
    private final JTextArea log=new JTextArea(9,40);
    private final JTextField input=new JTextField(24);
    private boolean talking;
    private long lastTyping;
    private final JButton send=new JButton("채팅 보내기");
    public ChatPanel(Connection connection){
        setLayout(new BorderLayout());log.setEditable(false);log.setLineWrap(true);log.setWrapStyleWord(true); // 긴 채팅은 줄을 바꿔 보여 준다
        add(new JScrollPane(log));JPanel row=new JPanel(new BorderLayout(5,0));row.add(input);row.add(send, BorderLayout.EAST);add(row,BorderLayout.SOUTH);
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
    public void accept(Message m){if(m.type()==MessageType.CHAT)log.append(m.field(0)+": "+m.field(1)+"\n");}
    public void reset(){log.setText("");input.setText("");}
    public void render(ClientState state){boolean active=state.amAlive()&&(state.phase()==Phase.DAY_TALK||state.phase()==Phase.VOTE);talking=active && state.phase()==Phase.DAY_TALK;input.setEnabled(active);send.setEnabled(active);}
}
