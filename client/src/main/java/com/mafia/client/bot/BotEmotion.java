package com.mafia.client.bot;

enum BotEmotion {
    NORMAL, NERVOUS, ANGRY, CONFIDENT, CONFUSED, CAUTIOUS, DESPERATE;

    static BotEmotion evaluate(int pressure, boolean evidence, boolean conflict, boolean hiding) {
        if (pressure >= 6) return DESPERATE;
        if (pressure >= 4) return ANGRY;
        if (pressure > 0) return NERVOUS;
        if (evidence) return CONFIDENT;
        if (conflict) return CONFUSED;
        return hiding ? CAUTIOUS : NORMAL;
    }
}
