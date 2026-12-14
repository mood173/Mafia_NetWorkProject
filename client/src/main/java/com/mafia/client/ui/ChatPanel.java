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
    private final JLabel scope=new JLabel("전체");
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
                if (name != null && !name.equals("???")) {
                    var doc=log.getStyledDocument();
                    var paragraph=doc.getParagraphElement(at);
                    try {
                        int start=paragraph.getStartOffset();
                        String line=doc.getText(start,Math.min(doc.getLength(),paragraph.getEndOffset())-start);
                        String body=line.substring(Math.min(line.length(),name.toString().length()+2)).strip();
                        input.setText(reply(name.toString(),body,input.getText()));
                    } catch (BadLocationException ignored) { return; }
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
        row.add(scope,BorderLayout.WEST);scope.setForeground(Theme.GOLD);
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
            if (text.isBlank() || text.matches("^@[^ ]+ 「[^」]*」 *$")) return;
            if (text.length() > com.mafia.common.model.RoomRules.MAX_CHAT_LENGTH) {
                append("채팅은 500자까지 입력할 수 있습니다.\n",Color.RED,null,false);
                return;
            }
            connection.send(Message.of(MessageType.CHAT, text));
            input.setText("");
        };
        send.addActionListener(submit);input.addActionListener(submit); // 입력창에서 Enter를 눌러도 전송
    }
    static String reply(String name,String body,String draft) {
        String original=body.replaceFirst("^@[^ ]+ 「[^」]*」 *","").replace('」','』').replace('「','『');
        if (original.codePointCount(0,original.length())>52)
            original=original.substring(0,original.offsetByCodePoints(0,52))+"…";
        return "@"+name+" 「"+original+"」 "+draft.replaceFirst("^@[^ ]+ 「[^」]*」 *","");
    }

    private void complete(String text,int from,int to) {
        input.select(from,to);
        input.replaceSelection(text);
    }

    /** 나를 부른 줄의 바탕. 흰 글자(Theme.TEXT)가 읽히는 어두운 금색. */
    static final Color MENTION_BG=new Color(0x4A3F1E);
    /** 이름 색: 이름마다 색상은 다르게, 어두운 바탕에서 읽히도록 밝게. */
    static Color nameColor(String name){return Color.getHSBColor(Math.floorMod(name.hashCode(),360)/360f,.55f,.95f);}

    private void append(String text, Color color, String sender, boolean highlight) {
        var style = new SimpleAttributeSet();
        StyleConstants.setForeground(style,color);
        if (sender!=null) style.addAttribute("sender",sender);
        if (highlight) StyleConstants.setBackground(style,MENTION_BG); // 나를 부른 줄: 어두운 금색 바탕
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
        if (m.type()==MessageType.TEAM_CHAT) {
            boolean mafia="MAFIA".equals(m.field(0)); // 이름표 색과 같게: 마피아 = 붉은색, 사망자 = 회색
            append("["+(mafia?"마피아":"사망자")+"] "+m.field(1)+": "+m.field(2)+"\n",mafia?Theme.DEATH:Theme.SUB,null,false);
            return;
        }
        if (m.type()!=MessageType.CHAT) return;
        String name=m.field(0), body=m.field(1);
        String me=roster==null?"":roster.myName();
        boolean mention=!me.isEmpty() && Pattern.compile("@"+Pattern.quote(me)+"(?=$|[^\\p{L}\\p{N}_-])").matcher(body).find();
        append(name+": ",nameColor(name),name,false);
        var quote=Pattern.compile("^@[^ ]+ 「[^」]*」 *").matcher(body);
        if (quote.find()) {
            append(quote.group(),Theme.SUB,name,mention);
            body=body.substring(quote.end());
        }
        append(body+"\n",Theme.TEXT,name,mention);
        if (talking) typing.setText(" ");
    }

    public void reset(){log.setText("");input.setText("");typing.setText(" ");clearTyping.stop();}
    public void render(ClientState state){
        roster=state;
        Phase p=state.phase();
        boolean inGame=state.participants().contains(state.myName())&&p!=Phase.WAITING&&p!=Phase.GAME_END;
        boolean everyone=state.amAlive() && (p==Phase.DAY_TALK || p==Phase.VOTE
                || p==Phase.DEFENSE && state.myName().equals(state.nominee()));
        String room;
        if(inGame&&!state.amAlive()) room=state.rules().ghosts()?"사망자끼리":null; // 규칙에서 끄면 채팅 불가
        else if(state.amAlive()&&p==Phase.NIGHT&&"MAFIA".equals(state.myRole())) room="마피아끼리";
        else if(everyone) room="전체";
        else room=null;
        boolean active=room!=null;
        talking=everyone && p==Phase.DAY_TALK;
        if(!talking) clearTyping.stop();
        if(!talking) typing.setText(switch(p) {
            case DEFENSE -> everyone ? "지금 최후변론을 입력하세요" : state.nominee()+" 님의 최후변론을 듣는 중입니다";
            case VERDICT -> state.myName().equals(state.nominee()) ? "후보는 투표할 수 없습니다"
                    : state.amAlive() ? state.nominee()+" 처형 여부를 아래에서 선택하세요" : "찬반 투표 진행 중";
            default -> " ";
        });
        input.setEnabled(active);send.setEnabled(active);
        scope.setText(active?room:"채팅 불가");
        scope.setForeground(room==null?Theme.SUB:room.equals("마피아끼리")?Theme.DEATH:room.equals("사망자끼리")?Theme.SUB:Theme.GOLD);
    }
}
