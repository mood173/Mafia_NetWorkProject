package com.mafia.server.net;
import java.util.concurrent.ConcurrentHashMap;
public final class SessionRegistry {
    private final ConcurrentHashMap<String,Session> sessions=new ConcurrentHashMap<>();
    public boolean register(String name,Session session) { return sessions.putIfAbsent(name,session)==null; }
    boolean replace(String name, Session old, Session current) {
        return sessions.replace(name, old, current);
    }
    public void remove(String name,Session session) { if(name!=null) sessions.remove(name,session); }
}
