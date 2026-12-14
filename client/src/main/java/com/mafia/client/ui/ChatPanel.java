package com.mafia.client.ui;
import com.mafia.client.net.Connection;
import com.mafia.client.stream.ClientState;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.*;
import javax.swing.*;
import java.awt.*;
import javax.swing.text.*;
import java.awt.event.*;
import java.util.regex.*;

/** 닉네임을 클릭하면 해당 발언자에게 답장한다. */
public final class ChatPanel extends JPanel implements com.mafia.client.ui.ChatView {
    public JComponent view(){return this;}
    private final JTextPane log = new JTextPane();
    private final JLabel typing = new JLabel(" ");
    private final Timer clearTyping = new Timer(1700,e -> typing.setText(" "));
    private ClientState roster;
    public void roster(ClientState state){roster=state;}
    private final JTextField input=new JTextField(24);
    private boolean talking;
    private long lastTyping;
    private final JButton send=new JButton("채팅 보내기");
    public ChatPanel(Connection connection){
        setLayout(new BorderLayout());
        log.setEditable(false);
        log.setMargin(new Insets(7,8,7,8));
        log.setToolTipText("발언을 클릭해 답장 · @이름 입력 후 Tab으로 자동완성");
        log.addMouseListener(new MouseAdapter() {
            public void mouseClicked(MouseEvent e) {
                int at = log.viewToModel2D(e.getPoint());
                if (at < 0 || !input.isEnabled()) return;
                Object name = log.getStyledDocument().getCharacterElement(at).getAttributes().getAttribute("sender");
                if (name != null && !name.equals("???") && !name.toString().startsWith("[관전]")) {
                    input.setText("@"+name+" "+input.getText());
                    input.requestFocusInWindow();
                }
            }
        });
        input.setToolTipText("@이름 + Tab 자동완성");
        input.setFocusTraversalKeysEnabled(false);
        input.getInputMap().put(KeyStroke.getKeyStroke("TAB"), "complete");
        input.getActionMap().put("complete",new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                String prefix = input.getText().substring(0,input.getCaretPosition());
                int at = prefix.lastIndexOf('@');
                if (at < 0 || roster == null) { input.transferFocus(); return; }
                var names = roster.participants().isEmpty() ? roster.ready().keySet() : roster.participants();
                var options = names.stream().filter(n -> n.startsWith(prefix.substring(at+1))).toList();
                if (options.size()==1) complete(options.get(0)+" ",at+1,prefix.length());
                else if (!options.isEmpty()) {
                    JPopupMenu popup = new JPopupMenu();
                    for(String name:options) popup.add(name).addActionListener(ev -> {
                        complete(name+" ",at+1,prefix.length());
                        input.requestFocusInWindow();
                    });
                    popup.show(input,0,0);
                }
            }
        });
        clearTyping.setRepeats(false);
        add(new JScrollPane(log));
        JPanel row=new JPanel(new BorderLayout(5,0));
        row.add(typing,BorderLayout.NORTH);
        row.add(input);
        row.add(send, BorderLayout.EAST);
        add(row,BorderLayout.SOUTH);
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
                append("채팅은 500자까지 입력할 수 있습니다.\n",Color.RED,null,false);
                return;
            }
            connection.send(Message.of(MessageType.CHAT, text));
            input.setText("");
        };
        send.addActionListener(submit);input.addActionListener(submit); // 입력창에서 Enter를 눌러도 전송
    }
    private void complete(String text,int from,int to) {
        input.select(from,to);
        input.replaceSelection(text);
    }

    private void append(String text, Color color, String sender, boolean highlight) {
        var style = new SimpleAttributeSet();
        StyleConstants.setForeground(style,color);
        if (sender!=null) style.addAttribute("sender",sender);
        if (highlight) StyleConstants.setBackground(style,new Color(255,238,161));
        var doc = log.getStyledDocument();
        try {
            doc.insertString(doc.getLength(), text, style);
            if (doc.getLength()>60000) doc.remove(0,5000);
            log.setCaretPosition(doc.getLength());
        } catch (BadLocationException impossible) { throw new IllegalStateException(impossible); }
    }

    public void accept(Message m) {
        if (m.type()==MessageType.TYPING && talking && !m.field(0).equals(roster.myName())) {
            typing.setText(m.field(0)+" 입력 중…");
            clearTyping.restart();
        }
        if (m.type()!=MessageType.CHAT) return;
        String name=m.field(0), body=m.field(1);
        String me=roster==null?"":roster.myName();
        boolean mention=!me.isEmpty() && Pattern.compile("@"+Pattern.quote(me)+"(?=$|[^\\p{L}\\p{N}_-])").matcher(body).find();
        Color ink=Color.getHSBColor(Math.floorMod(name.hashCode(),360)/360f,.78f,.56f);
        append(name+": ",ink,name,false);
        append(body+"\n",Color.DARK_GRAY,name,mention);
        typing.setText(" ");
    }

    public void reset(){log.setText("");input.setText("");typing.setText(" ");clearTyping.stop();}
    public void render(ClientState state){
        roster=state;
        boolean ghost=!state.amAlive() && state.rules().ghosts() && state.participants().contains(state.myName());
        boolean active=state.amAlive() && (state.phase()==Phase.DAY_TALK || state.phase()==Phase.VOTE
                || state.phase()==Phase.DEFENSE && state.myName().equals(state.nominee()));
        talking=active && state.phase()==Phase.DAY_TALK;
        if(!talking) typing.setText(ghost?"관전자에게만 전송됩니다":" ");
        input.setEnabled(active || ghost);
        send.setEnabled(active || ghost);
    }
}
