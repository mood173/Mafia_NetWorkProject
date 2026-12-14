package com.mafia.common.model;

/** 방장이 고른 규칙. 0초는 서버의 일반/시연 시간을 따른다. */
public record MatchRules(boolean dayFirst, boolean trial, boolean revote, boolean ghosts,
                         boolean limitHeal, int talk, int night, int vote, int defense,
                         int verdict, int difficulty) {
    public static final MatchRules DEFAULT = new MatchRules(false,true,false,false,false,0,0,0,15,10,1);
    public static final MatchRules CLASSIC = new MatchRules(false,false,false,false,false,0,0,0,15,10,1);
    public static final MatchRules SOCIAL = new MatchRules(true,true,true,false,false,90,25,20,15,10,1);

    public MatchRules {
        if ((talk != 0 && (talk < 30 || talk > 180)) || (night != 0 && (night < 10 || night > 60))
                || (vote != 0 && (vote < 10 || vote > 40)) || defense < 10 || defense > 30
                || verdict < 5 || verdict > 20 || difficulty < 0 || difficulty > 2)
            throw new IllegalArgumentException("시간 또는 난이도 범위 오류");
    }

    public String encode() {
        return (dayFirst?"1":"0")+(trial?"1":"0")+(revote?"1":"0")+(ghosts?"1":"0")+(limitHeal?"1":"0")
                +","+talk+","+night+","+vote+","+defense+","+verdict+","+difficulty;
    }

    public static MatchRules parse(String wire) {
        if (!wire.matches("[01]{5}(,[0-9]{1,3}){6}")) throw new IllegalArgumentException("게임 규칙 형식 오류");
        String[] p = wire.split(",");
        return new MatchRules(wire.charAt(0)=='1', wire.charAt(1)=='1', wire.charAt(2)=='1',
                wire.charAt(3)=='1', wire.charAt(4)=='1', Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                Integer.parseInt(p[3]), Integer.parseInt(p[4]), Integer.parseInt(p[5]), Integer.parseInt(p[6]));
    }
}
