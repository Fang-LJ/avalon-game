package com.avalon.game.game;

import com.avalon.game.common.BusinessException;
import com.avalon.game.game.AvalonRepository.*;
import com.avalon.game.game.GameTypes.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/** Read models intentionally separate public live data from participant-only ended-game secrets. */
@Service
@Transactional(readOnly = true)
public class GameHistoryService {
    private final AvalonRepository repository;
    public GameHistoryService(AvalonRepository repository) { this.repository = repository; }

    public Timeline timeline(long userId, long gameId) {
        List<GamePlayerRow> players = participants(userId, gameId);
        GameRow game = repository.game(gameId, false).orElseThrow();
        return new Timeline(gameId, game.rules().voteMode(), proposals(game, players), repository.missions(gameId).stream()
                .filter(m -> "SUCCESS".equals(m.status()) || "FAILED".equals(m.status())).toList());
    }

    public Replay replay(long userId, long gameId) {
        GameRow game = repository.game(gameId, false)
                .orElseThrow(() -> new BusinessException("NOT_FOUND", "对局不存在"));
        List<GamePlayerRow> players = participants(userId, gameId);
        if (game.phase() != Phase.FINISHED || !("FINISHED".equals(game.status()) || "CLOSED".equals(game.status())))
            throw new BusinessException("FORBIDDEN", "对局结束后才能查看复盘");
        if (repository.isBotGame(gameId)) throw new BusinessException("FORBIDDEN", "机器人测试局不保留复盘");
        // Never move these secret queries above the membership and finished checks.
        List<ReplayMission> missions = repository.missions(gameId).stream()
                .map(m -> new ReplayMission(m, repository.missionActions(m.id()))).toList();
        return new Replay(gameId, game.rules().voteMode(), game.code(), game.playerCount(), game.winner(), game.finishReason(),
                game.startedAt(), game.finishedAt(), game.assassinationTargetGamePlayerId(),
                players.stream().map(p -> new Identity(p.id(), p.seatNo(), p.nickname(), p.role(),
                        p.role() == null ? "" : p.role().label(), p.alignment())).toList(),
                proposals(game, players), missions, repository.ladyActions(gameId));
    }

    private List<GamePlayerRow> participants(long userId, long gameId) {
        // Includes archived / left participants; live membership is deliberately not used here.
        List<GamePlayerRow> players = repository.gamePlayers(gameId);
        if (players.stream().noneMatch(p -> p.userId() == userId))
            throw new BusinessException("FORBIDDEN", "只有本局参与者可以查看记录");
        return players;
    }

    private List<PublicProposal> proposals(GameRow game, List<GamePlayerRow> players) {
        Map<Long, GamePlayerRow> participants = players.stream().collect(Collectors.toMap(GamePlayerRow::id, p -> p));
        return repository.proposals(game.id()).stream().map(p -> {
            GamePlayerRow leader = participants.get(p.leaderGamePlayerId());
            List<Integer> seats = p.teamPlayerIds().stream().map(participants::get).filter(Objects::nonNull)
                    .map(GamePlayerRow::seatNo).filter(Objects::nonNull).toList();
            boolean resolved = "APPROVED".equals(p.status()) || "REJECTED".equals(p.status());
            return new PublicProposal(p.id(), p.missionNo(), p.proposalNo(), leader.id(), leader.seatNo(),
                    leader.nickname(), p.teamPlayerIds(), seats, p.status(), resolved ? p.approveCount() : null,
                    resolved ? p.rejectCount() : null, resolved && game.rules().openVotes() ? repository.votes(p.id()) : List.of());
        }).toList();
    }

    public record PublicProposal(long proposalId, int missionNo, int proposalNo, long leaderPlayerId,
                                 int leaderSeatNo, String leaderNickname, List<Long> teamPlayerIds, List<Integer> teamSeatNos,
                                 String status, Integer approveCount, Integer rejectCount, List<VoteView> votes) {}
    public record Timeline(long gameId, String voteMode, List<PublicProposal> proposals, List<MissionRow> missions) {}
    public record Identity(long playerId, int seatNo, String nickname, Role roleCode, String roleName, Alignment alignment) {}
    public record ReplayMission(MissionRow mission, List<MissionActionRow> actions) {}
    public record Replay(long gameId, String voteMode, String roomCode, int playerCount, Winner winner, String finishReason,
                         LocalDateTime startedAt, LocalDateTime finishedAt, Long assassinationTargetPlayerId,
                         List<Identity> players, List<PublicProposal> proposals, List<ReplayMission> missions,
                         List<LadyActionRow> ladyActions) {}
}
