package com.mafia.client.bot;

import com.mafia.client.net.SocketConnection;
import com.mafia.client.stream.ClientState;

import javax.swing.*;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;

/**
 * 대기방의 "테스트 봇 추가" 버튼용: 빈자리 수만큼 테스트 봇을 실제 TCP로 접속시킨다.
 * 봇은 누른 클라이언트 프로세스 안에서 돌며, 그 클라이언트가 종료되면 함께 끊긴다.
 */
public final class RoomBotFiller implements Runnable, AutoCloseable {
    public static final int ROOM_CAPACITY = com.mafia.common.model.RoomRules.CAPACITY;

    private final SocketConnection connection;
    private final ClientState state;
    private final List<BotClient> owned = new ArrayList<>();
    private int generation;
    private boolean busy;
    private java.util.function.Consumer<String> feedback = message -> {};

    public RoomBotFiller(SocketConnection connection, ClientState state) {
        this.connection = connection;
        this.state = state;
    }

    /**
     * 빈자리만큼 봇을 만든다. 이름은 방에서 아직 쓰지 않는 방번호-n 중 작은 번호부터.
     * code가 비어 있으면 공개방 번호로, 있으면 비공개방 코드로 입장한다.
     */
    public static List<BotClient> fill(String host, int port, int roomId, String code, Collection<String> members)
            throws IOException {
        Set<String> taken = Set.copyOf(members);
        BotSpeakScheduler speakScheduler = new BotSpeakScheduler();
        List<BotClient> bots = new ArrayList<>();
        try {
            for (int number = 1; taken.size() + bots.size() < ROOM_CAPACITY; number++) {
                if (taken.contains(roomId + "-" + number)) continue;
                BotClient bot = new BotClient(roomId, number, code, speakScheduler);
                bots.add(bot);
                bot.connect(host, port);
            }
        } catch (IOException | RuntimeException e) {
            bots.forEach(BotClient::close);
            throw e;
        }
        return bots;
    }

    public void onFinished(java.util.function.Consumer<String> listener) {
        feedback = listener;
    }

    public String mode() {
        return GeminiClient.hasApiKey() ? "Gemini 설정됨 · 실패 시 로컬 추리" : "로컬 추리 · API 키 없음";
    }

    // UI 상태와 소유 목록은 EDT에서만 변경한다. 접속 중 퇴장한 경우 늦게 도착한 봇도 닫는다.
    @Override public void run() {
        if (busy) return;
        InetSocketAddress server = connection.remoteAddress();
        if (server == null || state.roomId().isEmpty()) {
            feedback.accept("서버 연결을 확인하세요.");
            return;
        }
        busy = true;
        int token = generation;
        int roomId = Integer.parseInt(state.roomId());
        String code = state.roomCode();
        List<String> members = List.copyOf(state.ready().keySet());
        Thread worker = new Thread(() -> {
            List<BotClient> created = List.of();
            boolean success = false;
            try {
                created = fill(server.getHostString(), server.getPort(), roomId, code, members);
                for (BotClient bot : created) {
                    if (!bot.awaitAdmission(5000)) throw new IOException("입장 실패");
                }
                success = true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException e) {
                System.err.println("봇 추가 실패: " + e.getMessage());
            } finally {
                List<BotClient> batch = created;
                boolean admitted = success;
                SwingUtilities.invokeLater(() -> {
                    if (token != generation || !admitted) batch.forEach(BotClient::close);
                    if (token != generation) return;
                    busy = false;
                    if (admitted) owned.addAll(batch);
                    feedback.accept(admitted ? "" : "봇 입장 실패 · 인원과 닉네임을 확인하세요.");
                });
            }
        }, "test-bot-filler");
        worker.setDaemon(true);
        worker.start();
    }

    @Override public void close() {
        generation++;
        busy = false;
        owned.forEach(BotClient::close);
        owned.clear();
    }
}
