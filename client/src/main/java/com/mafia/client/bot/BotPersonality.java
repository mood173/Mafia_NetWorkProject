package com.mafia.client.bot;

/** 직업과 별도로 판마다 선택한다. 발언 적극성, 의심 강도, 감정 민감도. */
enum BotPersonality {
    BOLD("공격형", "짧은 반말로 근거를 바로 따져", 17, 15, 2),
    ANALYST("분석형", "전날의 표와 발언을 비교해 차분하게", 6, 9, 1),
    QUIET("소극형", "꼭 필요한 얘기만 조심스럽게", -9, -5, 1),
    EXPRESSIVE("감정형", "억울하면 짧게 반문하고 평소엔 편하게", 10, 5, 3),
    MEDIATOR("중재형", "서로의 근거를 물으며 대화를 정리해", 7, -6, 1),
    PLAYFUL("장난형", "가벼운 반말, 가끔 ㅋㅋ를 써", 11, 0, 2),
    FOLLOWER("동조형", "설득력 있는 의견에 맞장구쳐", 5, 2, 1),
    SKEPTIC("불신형", "자칭 직업을 곧장 믿지 말고 되물어", 9, 18, 2),
    ROOKIE("초보형", "확신이 없으면 짧게 물어봐", 2, 4, 2),
    RESERVED("전략형", "정보를 아끼고 핵심만 짚어", -3, 6, 1);

    final String label, style;
    final int talk, skepticism, sensitivity;
    BotPersonality(String label, String style, int talk, int skepticism, int sensitivity) {
        this.label = label;
        this.style = style;
        this.talk = talk;
        this.skepticism = skepticism;
        this.sensitivity = sensitivity;
    }
}
