package com.avalon.game.game;

import com.avalon.game.common.BusinessException;

public record RoomRules(String voteMode, int maxRejections, String leaderMode) {
    public static final RoomRules DEFAULT = new RoomRules("OPEN", 5, "SEQUENTIAL");

    public RoomRules {
        if (!("OPEN".equals(voteMode) || "DARK".equals(voteMode))
                || (maxRejections != 3 && maxRejections != 5)
                || !("SEQUENTIAL".equals(leaderMode) || "RANDOM".equals(leaderMode)))
            throw new BusinessException("PARAM_ERROR", "房间规则选项无效");
    }

    public static RoomRules stored(String voteMode, int limit, String leaderMode) {
        String mode = switch (voteMode) {
            case null -> DEFAULT.voteMode();
            case "PUBLIC" -> "OPEN";
            case "SECRET" -> "DARK";
            default -> voteMode;
        };
        return new RoomRules(mode,
                limit, leaderMode == null ? DEFAULT.leaderMode : leaderMode);
    }

    public boolean openVotes() { return "OPEN".equals(voteMode); }
}
