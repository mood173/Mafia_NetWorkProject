package com.mafia.client.bot;

import com.mafia.common.model.*;
import com.mafia.common.protocol.*;
import com.mafia.server.character.night.DefaultCharacterService;
import com.mafia.server.character.role.RoleCatalog;
import com.mafia.server.engine.GameConfig;
import com.mafia.server.game.*;
import java.util.*;

/** No network or API. Uses production game phases, role actions and six isolated bot memories. */
public final class BatchSimRunner implements RoomChannel, PhaseTimer {
    private final Map<String,BotMemory> minds = new LinkedHashMap<>();
    private final Map<String,BotDecisionEngine> brains = new LinkedHashMap<>();
    private final GameSession game;
    private Runnable timeout;
    private long now;
    private String nominee="", winner="";
    private int talks, trials, days, invalid;
    private final Random random;

    private BatchSimRunner(int seed) {
        random = new Random(seed);
        for (String player : List.of("고경탁","경탁","1-1","1-2","1-3","1-4")) {
            minds.put(player,new BotMemory(player,random));
            BotPersonality[] styles=BotPersonality.values();
            var brain=new BotDecisionEngine(random,styles[random.nextInt(styles.length)]);
            brain.configure(MatchRules.SOCIAL);
            brains.put(player,brain);
        }
        game = new GameSessionFactory(GameConfig.defaults(),RoleCatalog.standard(),
                DefaultCharacterService::new,this,random).create(this);
        game.configure(MatchRules.SOCIAL);
    }

    public List<String> players(){return List.copyOf(minds.keySet());}
    public long nowNanos(){return now;}
    public Ticket schedule(int seconds,Runnable action) {
        long deadline=now+seconds*1_000_000_000L;
        timeout=()->{now=deadline;action.run();};
        return ()->timeout=null;
    }
    public void broadcast(Message m) {
        switch(m.type()) {
            case TRIAL -> nominee=m.field(0);
            case GAME_END -> winner=m.field(0);
            case PHASE_CHANGE -> {
                if(m.field(0).equals("DEFENSE")) trials++;
                if(m.field(0).equals("DAY_TALK")) days++;
            }
            default -> { }
        }
        for (String name:players()) send(name,m);
    }
    public void send(String name,Message m) {
        var memory=minds.get(name);
        var brain=brains.get(name);
        switch(m.type()) {
            case ROLE -> memory.setRole(m.field(0));
            case PLAYER_DIED -> memory.onDeath(m.field(0));
            case GAME_STATE -> {
                memory.onGameState(Phase.valueOf(m.field(0)), List.of(m.field(1).split(",")),Integer.parseInt(m.field(2)));
                if (m.field(0).equals("DAY_RESULT")) brain.beginDay(memory.snapshot().day());
            }
            case POLICE_RESULT -> brain.investigate(memory.snapshot().day()+1,m.field(0),Boolean.parseBoolean(m.field(1)));
            case NIGHT_RESULT -> brain.night(m.field(0));
            case VOTE_RESULT -> brain.voteResult(m.field(0),m.field(1));
            case ERROR -> invalid++;
            case CHAT -> {
                memory.onChat(m.field(0),m.field(1));
                var s=memory.snapshot();
                if(s.phase()==Phase.DEFENSE && !name.equals(nominee)) brain.hearDefense(s,m.field(0),m.field(1));
                else if(s.phase()==Phase.DAY_TALK && s.isAlive()) brain.hear(s,m.field(0),m.field(1));
            }
            default -> { }
        }
    }

    private void debate(List<String> alive) {
        for(int i=0;i<6;i++) {
            Collections.shuffle(alive,random);
            String speaker="";
            BotDecisionEngine.Plan best=null;
            for(String name:alive) {
                var plan=brains.get(name).plan(minds.get(name).snapshot(),i==0?"OPEN":i==5?"FINAL":"FOLLOW");
                if(plan.score()>0 && (best==null || plan.score()>best.score())) {
                    best=plan;
                    speaker=name;
                }
            }
            if(best==null) break;
            var memory=minds.get(speaker);
            memory.recordMyChat(best.line());
            brains.get(speaker).delivered(memory.snapshot(),best,best.line());
            broadcast(game.chatMessage(speaker,best.line()));
            talks++;
        }
    }

    private void run() {
        game.start();
        for(int step=0;step<150 && winner.isEmpty();step++) {
            Phase phase=game.phase();
            var alive=new ArrayList<>(players());
            alive.retainAll(game.alive());
            if(phase==Phase.DAY_TALK) debate(alive);
            else if(phase==Phase.DEFENSE)
                broadcast(game.chatMessage(nominee,brains.get(nominee).defend(minds.get(nominee).snapshot())));
            else for(String name:alive) {
                if(phase!=game.phase()) break;
                var s=minds.get(name).snapshot();
                var brain=brains.get(name);
                if(phase==Phase.VERDICT && !name.equals(nominee)) {
                    game.onPlayerMessage(name,Message.of(MessageType.VERDICT,brain.convict(s,nominee)?"YES":"NO"));
                } else if(phase==Phase.VOTE || phase==Phase.NIGHT) {
                    var options=brain.targets(s);
                    if(options.isEmpty()) continue;
                    String target=brain.fallbackTarget(s,options);
                    var type=BotHarness.actionType(s.role(),phase).orElseThrow();
                    if(type==MessageType.VOTE) brain.voted(target);
                    if(type==MessageType.MAFIA_ATTACK) brain.attacked(target);
                    if(type==MessageType.DOCTOR_HEAL) brain.protect(s.day()+1,target);
                    game.onPlayerMessage(name,Message.of(type,target));
                }
            }
            if(game.phase()==phase) {
                if(timeout==null) throw new AssertionError("No deadline for "+phase);
                timeout.run();
            }
        }
    }

    public static void main(String[] args) {
        int games=args.length==0?500:Integer.parseInt(args[0]);
        if(games<=0) throw new IllegalArgumentException("games must be positive");
        int mafia=0,citizen=0,days=0,talks=0,invalid=0,trials=0;
        for(int i=0;i<games;i++) {
            var sim=new BatchSimRunner(8100+i);
            sim.run();
            if(sim.winner.equals("MAFIA")) mafia++;
            if(sim.winner.equals("CITIZEN")) citizen++;
            days+=sim.days; talks+=sim.talks; invalid+=sim.invalid; trials+=sim.trials;
        }
        System.out.printf(Locale.ROOT,"games=%d mafia=%d citizen=%d unfinished=%d invalid=%d days=%.2f chats=%.2f trials=%d%n",
                games,mafia,citizen,games-mafia-citizen,invalid,days/(double)games,talks/(double)games,trials);
        if(mafia+citizen!=games || invalid!=0) throw new AssertionError("Simulation failed");
    }
}
