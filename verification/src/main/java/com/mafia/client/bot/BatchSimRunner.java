package com.mafia.client.bot;

import com.mafia.common.model.*;
import com.mafia.common.protocol.*;
import com.mafia.server.character.night.DefaultCharacterService;
import com.mafia.server.character.role.RoleCatalog;
import com.mafia.server.engine.GameConfig;
import com.mafia.server.game.*;
import java.util.*;

/** 기본 실행은 오프라인이다. --live일 때만 가상 참가자 한 판에 제한된 호출을 사용한다. */
public final class BatchSimRunner implements RoomChannel, PhaseTimer {
    private final Map<String,BotMemory> minds = new LinkedHashMap<>();
    private final Map<String,BotDecisionEngine> brains = new LinkedHashMap<>();
    private final GameSession game;
    private Runnable timeout;
    private long now;
    private String nominee="", winner="";
    private int talks, trials, days, invalid, repeats;
    private final SaidLines said = new SaidLines();
    private final Random random;

    private int attempts, responses, accepted, defenseAccepted, verdictAccepted;
    private long latency;
    private LlmBotStrategy live;
    private static final int LIMIT=6;

    private void enableLive() {
        var api=new GeminiClient();
        if (!api.isConfigured()) throw new IllegalStateException("GEMINI_API_KEY 설정 필요");
        live=new LlmBotStrategy(new LlmTextGenerator() {
            public boolean isConfigured(){return attempts<LIMIT && (attempts==0 || responses>0);}
            public Optional<String> generate(String prompt,long timeout) {
                if (!isConfigured()) return Optional.empty();
                attempts++;
                long start=System.nanoTime();
                var response=api.generate(prompt,timeout);
                latency+=(System.nanoTime()-start)/1_000_000;
                if (response.isPresent()) responses++;
                return response;
            }
        },new RandomBotStrategy(random));
    }

    private BatchSimRunner(int seed) {
        random = new Random(seed);
        for (String player : List.of("봄하늘","하늘","1-1","1-2","1-3","1-4")) {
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
            case NIGHT_RESULT -> {memory.event("밤 사망 "+m.field(0));brain.night(m.field(0));}
            case VOTE_RESULT -> {memory.event("투표 결과 "+m.fields());brain.voteResult(m.field(0),m.field(1));}
            case SYSTEM_CHAT -> memory.event("서버 안내 "+m.field(0));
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
            String line=best.line();
            if (live!=null && attempts<1) {
                var b=brains.get(speaker);
                var s=memory.snapshot();
                var choice=live.choose(s,best,b.allowedReport(s),3000);
                if (choice.source().equals("MODEL_SILENT")) continue;
                if (b.consistent(s,choice) && choice.source().equals("MODEL")) {
                    best=choice.plan();
                    line=best.line();
                    b.rememberChoice(s,choice);
                    accepted++;
                }
            }
            if (!best.claim() && said.has(line,players())) repeats++;
            said.add(line,players());
            memory.recordMyChat(line);
            brains.get(speaker).delivered(memory.snapshot(),best,line);
            broadcast(game.chatMessage(speaker,line));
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
            else if(phase==Phase.DEFENSE) {
                var b=brains.get(nominee);
                var s=minds.get(nominee).snapshot();
                String draft=b.defend(s);
                var extra=live==null ? Optional.<String>empty() : live.defense(s,draft,b.context(s),3500);
                if (extra.isPresent()) { accepted++; defenseAccepted++; }
                broadcast(game.chatMessage(nominee,extra.orElse(draft)));
            }
            else for(String name:alive) {
                if(phase!=game.phase()) break;
                var s=minds.get(name).snapshot();
                var brain=brains.get(name);
                if(phase==Phase.VERDICT && !name.equals(nominee)) {
                    boolean vote=brain.convict(s,nominee);
                    if (live!=null && brain.forcedVerdict(s,nominee).isEmpty()) {
                        var result=live.verdict(s,nominee,brain.context(s),vote,3500);
                        if (result.isPresent()) { vote=result.get(); accepted++; verdictAccepted++; }
                    }
                    game.onPlayerMessage(name,Message.of(MessageType.VERDICT,vote?"YES":"NO"));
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
        if (args.length==1 && args[0].equals("--live")) {
            var sample=new BatchSimRunner(8100);
            sample.enableLive();
            sample.run();
            System.out.printf("attempts=%d responses=%d accepted=%d fallbackOrUnchanged=%d defense=%d verdict=%d totalMs=%d winner=%s invalid=%d%n",
                    sample.attempts,sample.responses,sample.accepted,sample.attempts-sample.accepted,
                    sample.defenseAccepted,sample.verdictAccepted,sample.latency,sample.winner,sample.invalid);
            if (sample.accepted==0 || sample.invalid!=0 || sample.winner.isEmpty())
                throw new AssertionError("실제 모델의 유효 응답 또는 정상 종료 확인 실패");
            return;
        }
        int games=args.length==0?500:Integer.parseInt(args[0]);
        if(games<=0) throw new IllegalArgumentException("games must be positive");
        int mafia=0,citizen=0,days=0,talks=0,invalid=0,trials=0,repeats=0;
        for(int i=0;i<games;i++) {
            var sim=new BatchSimRunner(8100+i);
            sim.run();
            if(sim.winner.equals("MAFIA")) mafia++;
            if(sim.winner.equals("CITIZEN")) citizen++;
            days+=sim.days; talks+=sim.talks; invalid+=sim.invalid; trials+=sim.trials; repeats+=sim.repeats;
        }
        System.out.printf(Locale.ROOT,"games=%d mafia=%d citizen=%d unfinished=%d invalid=%d days=%.2f chats=%.2f trials=%d repeats=%.1f%%%n",
                games,mafia,citizen,games-mafia-citizen,invalid,days/(double)games,talks/(double)games,trials,100.0*repeats/Math.max(1,talks));
        if(mafia+citizen!=games || invalid!=0) throw new AssertionError("Simulation failed");
    }
}
