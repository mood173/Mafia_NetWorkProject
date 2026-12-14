package com.mafia.server.net;
import com.mafia.common.net.TcpChannel;
import com.mafia.common.protocol.*;
import com.mafia.server.engine.MessageRouter;
import java.net.Socket;
import java.util.function.Consumer;
public final class ClientHandler implements Session, AutoCloseable {
    private volatile String name;
    private SessionRegistry registry;
    private boolean reserved;
    private final TcpChannel channel;
    public ClientHandler(Socket socket,MessageCodec codec,MessageRouter router,Consumer<ClientHandler> departed) {
        channel=new TcpChannel(socket,codec,Direction.CLIENT_TO_SERVER,m->{
            if(name==null && m.type()!=MessageType.LOGIN && m.type()!=MessageType.RESUME) send(Rejection.of("닉네임 등록이 필요합니다",m.type(),RejectCode.NOT_ALLOWED_NOW).toMessage());
            else router.dispatch(this,m);
        },error->send(Rejection.of(error).toMessage()),()->departed.accept(this));
    }
    public void start() { channel.start(); }
    public String name() { return name; }
    public synchronized boolean login(String nickname,SessionRegistry registry) {
        // Cleanup takes this same monitor after the channel has closed.
        // A LOGIN racing with EOF must either precede cleanup or be rejected.
        if(!channel.isOpen() || name!=null || !registry.register(nickname,this)) return false;
        this.registry = registry;
        name=nickname; return true;
    }

    public synchronized void reserve() { reserved = true; }

    public synchronized void release() {
        reserved = false;
        registry.remove(name, this);
    }

    synchronized void removeUnlessReserved(SessionRegistry sessions) {
        if (!reserved) sessions.remove(name, this);
    }

    public synchronized boolean takeOver(ClientHandler previous) {
        if (!channel.isOpen() || name != null || previous.channel.isOpen()) return false;
        if (!previous.registry.replace(previous.name, previous, this)) return false;
        registry = previous.registry;
        name = previous.name;
        return true;
    }
    public void send(Message message) {
        try { channel.send(message); } catch(IllegalStateException e) { close(); }
    }
    public void close() { channel.close(); }
}
