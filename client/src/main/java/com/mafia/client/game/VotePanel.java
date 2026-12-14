package com.mafia.client.game;
import com.mafia.client.net.Connection;
import com.mafia.client.stream.ClientState;
import com.mafia.common.model.Phase;
import com.mafia.common.protocol.*;
import javax.swing.*;
public final class VotePanel extends JPanel {
    private final JComboBox<String> target=new JComboBox<>();private final JButton vote=new JButton("투표"),abstain=new JButton("기권");
    private final ClientState state;
    private final Timer lockTimer = new Timer(0, e -> render());
    private final JButton yes=new JButton("처형 찬성"), no=new JButton("처형 반대");
    private final JButton extend=new JButton("+15초"), shorten=new JButton("-15초");
    private boolean timeSent;
    private Phase lastPhase;
    private boolean voted; // 이번 투표 단계에 이미 투표·기권했는지. 단계가 바뀌면 초기화한다.
    public VotePanel(ClientState state,Connection connection){
        this.state=state;add(target);add(vote);add(abstain);
        add(yes); add(no); add(extend); add(shorten);
        for (JButton button : new JButton[]{yes,no}) button.addActionListener(e -> {
            connection.send(Message.of(MessageType.VERDICT,button==yes?"YES":"NO"));
            voted=true;
            render();
        });
        for (JButton button : new JButton[]{extend,shorten}) button.addActionListener(e -> {
            connection.send(Message.of(MessageType.TIME_BALLOT,button==extend?"+":"-"));
            timeSent=true;
            render();
        });
        vote.addActionListener(e->{if(target.getSelectedItem()!=null){connection.send(Message.of(MessageType.VOTE,target.getSelectedItem().toString()));lockAfterVote();}});
        abstain.addActionListener(e->{connection.send(Message.of(MessageType.VOTE,""));lockAfterVote();});
    }
    private void lockAfterVote(){voted=true;render();}
    public void restore(boolean submitted) { voted = submitted; render(); }
    public void unlockOnError(){voted=false;render();}
    public void render(){
        if(state.phase()!=lastPhase){lastPhase=state.phase();voted=false;timeSent=false;}
        Object selected=target.getSelectedItem();target.removeAllItems();
        for(String p:state.alive())if(!p.equals(state.myName()))target.addItem(p);
        if(selected!=null)target.setSelectedItem(selected);
        boolean verdict = state.phase()==Phase.VERDICT;
        boolean judge = verdict && state.amAlive() && !state.nominee().isBlank()
                && !state.myName().equals(state.nominee()) && !voted;
        yes.setVisible(verdict);no.setVisible(verdict);yes.setEnabled(judge);no.setEnabled(judge);
        boolean talk = state.phase()==Phase.DAY_TALK && state.amAlive();
        extend.setVisible(talk);shorten.setVisible(talk);
        boolean canRequest=talk && !timeSent && !state.clockClosed();
        extend.setEnabled(canRequest);shorten.setEnabled(canRequest);
        boolean visible = state.phase()==Phase.VOTE;
        vote.setVisible(visible);target.setVisible(visible);abstain.setVisible(visible);
        boolean change = state.rules().revote() && state.remainingSeconds()>5;
        lockTimer.stop();
        if (visible && voted && change) {
            lockTimer.setRepeats(false);
            lockTimer.setInitialDelay((state.remainingSeconds()-5)*1000);
            lockTimer.start();
        }
        vote.setText(voted && change?"투표 변경":"투표");
        boolean active=(!voted || change)&&state.amAlive()&&state.phase()==Phase.VOTE;target.setEnabled(active);vote.setEnabled(active);abstain.setEnabled(active);
    }
}
