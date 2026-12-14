package com.mafia.client.scene;

import com.mafia.client.net.Connection;
import com.mafia.common.model.MatchRules;
import com.mafia.common.protocol.*;
import javax.swing.*;
import java.awt.*;

final class RuleDialog {
    static void open(Component parent, MatchRules current, Connection connection) {
        JPanel grid = new JPanel(new GridLayout(0,2,10,6));
        String[] labels = {"첫날 낮 시작", "최후변론 후 찬반 투표 (해제 시 즉시 처형)", "재투표 허용 (마지막 5초 잠금)", "사망자 전용 채팅", "연속 동일인 보호 금지"};
        JCheckBox[] flags = new JCheckBox[labels.length];
        for (int i=0;i<flags.length;i++) grid.add(flags[i]=new JCheckBox(labels[i]));
        grid.add(new JLabel("0초 = 서버 기본 시간"));
        String[] titles = {"토론 (30~180초)", "밤 (10~60초)", "투표 (10~40초)", "변론 (10~30초)", "찬반 (5~20초)"};
        int[] start = {30,10,10,10,5}, end = {180,60,40,30,20};
        var times = new java.util.ArrayList<JComboBox<Integer>>();
        for (int i=0;i<titles.length;i++) {
            grid.add(new JLabel(titles[i]));
            times.add(new JComboBox<>());
            grid.add(times.get(i));
            if (i<3) times.get(i).addItem(0);
            for (int j=start[i];j<=end[i];j++) times.get(i).addItem(j);
        }
        JComboBox<String> level = new JComboBox<>(new String[]{"쉬움","보통","어려움"});
        grid.add(new JLabel("봇 난이도"));
        grid.add(level);
        java.util.function.Consumer<MatchRules> preset = r -> {
            String[] values = r.encode().split(",");
            for(int i=0;i<flags.length;i++) flags[i].setSelected(values[0].charAt(i)=='1');
            for(int i=0;i<times.size();i++) times.get(i).setSelectedItem(Integer.valueOf(values[i+1]));
            level.setSelectedIndex(r.difficulty());
        };
        preset.accept(current);
        JButton classic=new JButton("기본 규칙 (변론 포함)"), social=new JButton("심리전 추천 규칙");
        classic.addActionListener(e -> preset.accept(MatchRules.DEFAULT));
        social.addActionListener(e -> preset.accept(MatchRules.SOCIAL));
        grid.add(classic);
        grid.add(social);
        if(JOptionPane.showConfirmDialog(parent,grid,"게임 규칙",JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE)==JOptionPane.OK_OPTION) {
            var selected = new MatchRules(flags[0].isSelected(),flags[1].isSelected(),flags[2].isSelected(),
                    flags[3].isSelected(),flags[4].isSelected(),(int)times.get(0).getSelectedItem(),
                    (int)times.get(1).getSelectedItem(),(int)times.get(2).getSelectedItem(),(int)times.get(3).getSelectedItem(),
                    (int)times.get(4).getSelectedItem(), level.getSelectedIndex());
            connection.send(Message.of(MessageType.RULES,selected.encode()));
        }
    }
}
