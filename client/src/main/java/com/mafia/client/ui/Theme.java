package com.mafia.client.ui;
import com.mafia.common.model.Phase;
import javax.swing.*;
import javax.swing.border.*;
import javax.swing.plaf.ColorUIResource;
import javax.swing.plaf.FontUIResource;
import java.awt.*;
import java.net.URL;
import java.util.*;

/**
 * 화면 모양(색, 글꼴, 그림)을 한곳에 모은다. 화면 코드는 여기서 색과 그림을 꺼내 쓰기만 한다.
 * 그림은 client/src/main/resources/images 아래 PNG이고, 못 찾으면 그림 없이 글자만 보인다(실행은 멈추지 않는다).
 */
public final class Theme {
    private Theme(){}
    public static final Color BG=new Color(0x1E2028), PANEL=new Color(0x272A35), FIELD=new Color(0x323644),
            LINE=new Color(0x41465A), TEXT=new Color(0xE8E6E1), SUB=new Color(0x9EA3B5),
            ACCENT=new Color(0xC8424E), GOLD=new Color(0xF2C14E);
    /** 게임 기록 줄 색: 사건·사망·투표·조사·거절을 구분한다. */
    public static final Color EVENT=new Color(0xB48CFF), DEATH=new Color(0xFF6B6B), VOTE=new Color(0xFFD166),
            POLICE=new Color(0x6EC6FF), ERROR=new Color(0xFF9F43);
    private static final Map<String,ImageIcon> CACHE=new HashMap<>();

    /** 프로그램 시작 때 한 번 부른다. 모든 Swing 부품의 기본 색과 글꼴을 어두운 테마로 바꾼다. */
    public static void apply(){
        try{UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());}catch(Exception ignored){}
        Font base=font(Font.PLAIN,14);
        for(Object key:Collections.list(UIManager.getDefaults().keys()))
            if(key instanceof String k&&k.endsWith(".font"))UIManager.put(k,new FontUIResource(base));
        put(BG,"Panel.background","OptionPane.background","Viewport.background","ScrollPane.background","RadioButton.background","Label.background");
        put(TEXT,"Label.foreground","RadioButton.foreground","TextArea.foreground","TextPane.foreground","TextField.foreground","List.foreground","ComboBox.foreground","Button.foreground","OptionPane.messageForeground","TitledBorder.titleColor");
        put(FIELD,"TextArea.background","TextPane.background","TextField.background","List.background","ComboBox.background");
        put(PANEL,"Button.background");
        put(ACCENT,"List.selectionBackground","ComboBox.selectionBackground","TextArea.selectionBackground","TextField.selectionBackground","TextPane.selectionBackground");
        put(Color.WHITE,"List.selectionForeground","ComboBox.selectionForeground");
        put(TEXT,"TextField.caretForeground","TextArea.caretForeground","TextPane.caretForeground");
        put(SUB,"Button.disabledText","Label.disabledForeground","RadioButton.disabledText","ComboBox.disabledForeground","TextField.inactiveForeground");
        put(LINE,"Button.select","Button.focus","RadioButton.focus");
        UIManager.put("Button.border",new CompoundBorder(new LineBorder(LINE,1,true),new EmptyBorder(6,14,6,14)));
        UIManager.put("TextField.border",new CompoundBorder(new LineBorder(LINE,1,true),new EmptyBorder(4,6,4,6)));
        UIManager.put("ScrollPane.border",new LineBorder(LINE,1));
        UIManager.put("ComboBox.buttonBackground",new ColorUIResource(PANEL));
        // 기본(Metal) 버튼은 흰 그라데이션을 덧칠해 글자가 안 보인다. 그라데이션을 어두운 단색으로 바꾼다.
        java.util.List<Object> flat=java.util.List.of(0.3f,0f,new ColorUIResource(PANEL),new ColorUIResource(PANEL),new ColorUIResource(PANEL));
        UIManager.put("Button.gradient",flat);UIManager.put("ToggleButton.gradient",flat);
        put(PANEL,"ComboBox.buttonShadow","ComboBox.buttonHighlight","ComboBox.buttonDarkShadow");
        put(TEXT,"ComboBox.buttonDarkShadow");
        put(FIELD,"ComboBox.disabledBackground","TextField.inactiveBackground","TextField.disabledBackground");
    }
    private static void put(Color c,String... keys){for(String k:keys)UIManager.put(k,new ColorUIResource(c));}

    /** 한글이 깨지지 않는 글꼴을 고른다. 윈도우는 맑은 고딕, 없으면 자바 기본 글꼴. */
    public static Font font(int style,int size){
        String[] names={"Malgun Gothic","맑은 고딕","Apple SD Gothic Neo","Noto Sans CJK KR","NanumGothic"};
        Set<String> have=new HashSet<>(Arrays.asList(GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames()));
        for(String n:names)if(have.contains(n))return new Font(n,style,size);
        return new Font(Font.DIALOG,style,size);
    }

    /** images/이름.png를 size 크기로. 못 찾으면 null(호출하는 쪽은 그림 없이 둔다). */
    public static ImageIcon icon(String name,int size){
        return CACHE.computeIfAbsent(name+"@"+size,k->{
            URL url=Theme.class.getResource("/images/"+name+".png");
            if(url==null)return null;
            Image img=new ImageIcon(url).getImage();
            return new ImageIcon(size<=0?img:img.getScaledInstance(size,size*img.getHeight(null)/Math.max(1,img.getWidth(null)),Image.SCALE_SMOOTH));
        });
    }

    /** 단계마다 표시줄 배경색. 낮은 따뜻하게, 밤은 어둡게, 투표는 붉게, 최후변론은 보라, 찬반은 주황 갈색. */
    public static Color phaseColor(Phase p){
        return switch(p){
            case NIGHT->new Color(0x1B2340); case DAY_RESULT->new Color(0x8A4B2A); case DAY_TALK->new Color(0x9A6B1E);
            case VOTE->new Color(0x7A1F2B); case DEFENSE->new Color(0x4B2E6B); case VERDICT->new Color(0x7A3E12);
            case GAME_END->new Color(0x3A3F55); default->new Color(0x2E3242);
        };
    }
    public static String phaseIcon(Phase p){
        return switch(p){
            case NIGHT->"phase_night"; case DAY_RESULT->"phase_result"; case DAY_TALK->"phase_day";
            case VOTE->"phase_vote"; case DEFENSE->"phase_talk"; case VERDICT->"phase_vote";
            case GAME_END->"phase_end"; default->"phase_waiting";
        };
    }

    /** 제목 글씨를 단 칸. */
    public static JLabel heading(String text){JLabel l=new JLabel(text);l.setFont(font(Font.BOLD,15));l.setForeground(GOLD);return l;}
    /** 바깥 여백. */
    public static <T extends JComponent> T pad(T c,int px){c.setBorder(new EmptyBorder(px,px,px,px));return c;}
    /** 강조 버튼(빨간 바탕). */
    public static JButton primary(JButton b){b.setBackground(ACCENT);b.setForeground(Color.WHITE);b.setFont(font(Font.BOLD,14));b.setContentAreaFilled(false);b.setOpaque(true);return b;}
}
