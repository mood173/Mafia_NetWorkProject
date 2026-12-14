package com.mafia.client.ui;

import com.mafia.common.model.Phase;
import org.junit.jupiter.api.Test;

import java.awt.Color;

import static org.junit.jupiter.api.Assertions.*;

/** 재판 단계(최후변론 · 찬반)도 제 색과 그림을 갖고, 채팅 글자는 어두운 바탕에서 읽힌다. */
final class ThemeTest {

    @Test
    void trialPhasesHaveTheirOwnColorAndIcon() {
        Color plain = Theme.phaseColor(Phase.WAITING);
        for (Phase p : new Phase[]{Phase.DEFENSE, Phase.VERDICT}) {
            assertNotEquals(plain, Theme.phaseColor(p), p + " 색");
            assertNotEquals(Theme.phaseColor(Phase.VOTE), Theme.phaseColor(p), p + "는 투표와 구별");
            assertNotEquals("phase_waiting", Theme.phaseIcon(p), p + " 그림");
            assertNotNull(ThemeTest.class.getResource("/images/" + Theme.phaseIcon(p) + ".png"), p + " 그림 파일");
        }
        assertNotEquals(Theme.phaseColor(Phase.DEFENSE), Theme.phaseColor(Phase.VERDICT));
    }

    @Test
    void chatTextIsReadableOnDarkBackgrounds() {
        assertTrue(contrast(Theme.TEXT, Theme.FIELD) >= 4.5, "본문 대 입력 바탕");
        assertTrue(contrast(Theme.TEXT, ChatPanel.MENTION_BG) >= 4.5, "나를 부른 줄");
        for (String name : new String[]{"1-1", "1-2", "철수", "영희", "Bot", "mood"})
            assertTrue(contrast(ChatPanel.nameColor(name), Theme.FIELD) >= 3.0, name + " 이름 색");
    }

    private static double contrast(Color a, Color b) {
        double x = luminance(a), y = luminance(b);
        return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05);
    }

    private static double luminance(Color c) {
        double[] v = {c.getRed(), c.getGreen(), c.getBlue()};
        for (int i = 0; i < 3; i++) {
            double s = v[i] / 255;
            v[i] = s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
        }
        return 0.2126 * v[0] + 0.7152 * v[1] + 0.0722 * v[2];
    }
}
