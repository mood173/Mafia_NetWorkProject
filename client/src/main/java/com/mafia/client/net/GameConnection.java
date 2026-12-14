package com.mafia.client.net;

import com.mafia.common.protocol.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/** Swing 사용자 전용. 진행 중인 판에서만 기존 소켓의 복귀 키로 재접속한다. */
public final class GameConnection implements Connection, MessageListener {
    private final SocketConnection socket;
    private final Timer retry = new Timer(450, e -> attempt());
    private final Timer timeout = new Timer(9000, e -> abandon());
    private MessageListener listener;
    private InetSocketAddress server;
    private String key;
    private boolean recovering;
    private int generation;

    public GameConnection(SocketConnection socket) {
        this.socket = socket;
        socket.setListener(this);
        retry.setRepeats(false);
        timeout.setRepeats(false);
    }

    @Override public void setListener(MessageListener value) { listener = value; }
    @Override public void connect(String host, int port) throws IOException { socket.connect(host, port); }

    @Override public void send(Message message) {
        if (recovering) {
            listener.onMessage(Rejection.of("재접속 중입니다. 복귀 후 다시 시도하세요.", message.type()).toMessage());
            return;
        }
        if (message.type() == MessageType.LEAVE_ROOM) key = null;
        socket.send(message);
    }

    @Override public void onMessage(Message m) {
        switch (m.type()) {
            case GAME_START -> {
                key = null;
                server = socket.remoteAddress();
                listener.onMessage(m);
                if (server != null) socket.send(Message.of(MessageType.RESUME_KEY));
                return;
            }
            case RESUME_KEY -> {
                key = m.field(0);
                listener.onMessage(Message.of(MessageType.RESUME_KEY, recovering ? "restoring" : ""));
                return;
            }
            case RESUME -> stopRetry();
            case GAME_END, ROOM_LEFT, LOGIN_OK -> key = null;
            case ERROR -> {
                if (recovering && Rejection.from(m).isAbout(MessageType.RESUME)) {
                    socket.close(); // 연결 종료 콜백에서 다시 시도한다.
                    return;
                }
            }
            default -> { }
        }
        listener.onMessage(m);
    }

    @Override public void onDisconnected() {
        if (key == null || server == null) {
            stopRetry();
            listener.onDisconnected();
            return;
        }
        if (!recovering) {
            recovering = true;
            listener.onMessage(Message.of(MessageType.SYSTEM_CHAT, "연결이 끊겨 재접속 중입니다. 게임 시간은 계속 흐릅니다."));
            timeout.restart();
        }
        retry.restart();
    }

    private void attempt() {
        if (!recovering) return;
        int id = ++generation;
        InetSocketAddress target = server;
        Thread thread = new Thread(() -> {
            try {
                socket.connect(target.getAddress().getHostAddress(), target.getPort());
                SwingUtilities.invokeLater(() -> {
                    if (id != generation || !recovering) return;
                    try { socket.send(Message.of(MessageType.RESUME, key)); }
                    catch (IllegalStateException e) { retry.restart(); }
                });
            } catch (IOException | IllegalStateException e) {
                SwingUtilities.invokeLater(() -> {
                    if (id == generation && recovering) retry.restart();
                });
            }
        }, "mafia-resume");
        thread.setDaemon(true);
        thread.start();
    }

    private void stopRetry() {
        recovering = false;
        generation++;
        retry.stop();
        timeout.stop();
    }

    private void abandon() {
        if (!recovering) return;
        boolean connected = socket.remoteAddress() != null;
        close();
        if (!connected) listener.onDisconnected();
    }

    @Override public void close() {
        key = null;
        stopRetry();
        socket.close();
    }
}
