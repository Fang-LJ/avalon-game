package com.avalon.game.room;

import com.avalon.game.common.BusinessException;
import com.avalon.game.game.AvalonRepository;
import com.avalon.game.game.RoomRules;
import com.avalon.game.game.GameTypes.Phase;
import com.avalon.game.game.AvalonRepository.GamePlayerRow;
import com.avalon.game.game.AvalonRepository.GameRow;
import com.avalon.game.realtime.RoomEventPublisher;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import org.springframework.dao.DuplicateKeyException;

import java.security.SecureRandom;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Service
public class RoomService {
    private final AvalonRepository repository;
    private final RoomEventPublisher events;
    private final SecureRandom random = new SecureRandom();

    public RoomService(AvalonRepository repository, RoomEventPublisher events) {
        this.repository = repository; this.events = events;
    }

    @Transactional
    public RoomView create(long userId, int maxPlayers, String nickname) {
        return create(userId, maxPlayers, nickname, RoomRules.DEFAULT);
    }

    @Transactional
    public RoomView create(long userId, int maxPlayers, String nickname, RoomRules rules) {
        com.avalon.game.game.GameRuleConfig.forPlayers(maxPlayers);
        repository.lockUser(userId);
        ensureNoActiveRoom(userId);
        String name = normalizedNickname(null, repository.nickname(userId));
        for (int attempt = 0; attempt < 20; attempt++) {
            String code = String.format("%06d", random.nextInt(1_000_000));
            if (repository.activeRoomCodeExists(code)) continue;
            long gameId = repository.insertWaitingGame(code, userId, maxPlayers, rules);
            repository.insertGamePlayer(gameId, userId, name, 1);
            return get(userId, gameId);
        }
        throw new BusinessException("房间号生成失败，请重试");
    }

    @Transactional
    public RoomView updateRules(long userId, long roomId, RoomRules rules) {
        // GameService.start takes the same row lock before reading the room rules.
        GameRow game = requireRoom(roomId, true);
        requireHost(userId, game);
        if (!"WAITING".equals(game.status()))
            throw new BusinessException("INVALID_PHASE", "仅等待大厅可以修改配置");
        if (!game.rules().equals(rules)) {
            repository.updateRoomRules(roomId, rules);
            events.publish(roomId, "ROOM_RULES_UPDATED");
        }
        return get(userId, roomId);
    }

    @Transactional
    public RoomView join(long userId, String code, String nickname) {
        if (code == null || !code.matches("\\d{6}")) throw new BusinessException("PARAM_ERROR", "请输入 6 位房间号");
        repository.lockUser(userId);
        GameRow game = repository.waitingGameByCode(code, true)
                .orElseThrow(() -> new BusinessException("NOT_FOUND", "房间不存在"));
        var existing = repository.player(game.id(), userId);
        if (existing.isPresent()) {
            repository.setPlayerOnline(existing.get().id(), true);
            return get(userId, game.id());
        }
        ensureNoActiveRoom(userId);
        List<GamePlayerRow> players = repository.players(game.id());
        if (players.size() >= game.playerCount()) throw new BusinessException("房间已满");
        int seatNo = firstEmptySeat(players, game.playerCount());
        try {
            repository.insertGamePlayer(game.id(), userId, normalizedNickname(null, repository.nickname(userId)), seatNo);
        } catch (DuplicateKeyException exception) {
            throw seatTaken();
        }
        events.publish(game.id(), "PLAYER_JOINED");
        return get(userId, game.id());
    }

    @Transactional
    public RoomView seat(long userId, long roomId, Integer seatNo) {
        GameRow game = requireRoom(roomId, true);
        requireWaiting(game);
        if (seatNo == null || seatNo < 1 || seatNo > game.playerCount())
            throw new BusinessException("PARAM_ERROR", "座位号不正确");
        GamePlayerRow player = requirePlayer(roomId, userId);
        if (seatNo.equals(player.seatNo())) return get(userId, roomId);
        boolean occupied = repository.players(roomId).stream()
                .anyMatch(p -> p.id() != player.id() && seatNo.equals(p.seatNo()));
        if (occupied) throw seatTaken();
        try {
            repository.updateSeat(player.id(), seatNo);
        } catch (DuplicateKeyException exception) {
            throw seatTaken();
        }
        events.publish(roomId, player.seatNo() == null ? "PLAYER_SEATED" : "PLAYER_MOVED");
        return get(userId, roomId);
    }

    @Transactional
    public RoomView stand(long userId, long roomId) {
        GameRow game = requireRoom(roomId, true);
        requireWaiting(game);
        GamePlayerRow player = requirePlayer(roomId, userId);
        if (player.seatNo() != null) {
            repository.updateSeat(player.id(), null);
            events.publish(roomId, "PLAYER_STOOD");
        }
        return get(userId, roomId);
    }

    @Transactional
    public RoomView addBot(long userId, long roomId) {
        GameRow game = requireRoom(roomId, true);
        requireHost(userId, game);
        requireWaiting(game);
        List<GamePlayerRow> players = repository.players(roomId);
        if (players.size() >= game.playerCount()) throw new BusinessException("房间已满");
        Set<String> names = players.stream().map(GamePlayerRow::nickname).collect(Collectors.toSet());
        int number = IntStream.rangeClosed(1, game.playerCount()).filter(n -> !names.contains("机器人" + n)).findFirst().orElse(1);
        String nickname = "机器人" + number;
        long botId = repository.insertUser("BOT", java.util.UUID.randomUUID().toString(), nickname);
        try {
            repository.insertGamePlayer(roomId, botId, nickname, firstEmptySeat(players, game.playerCount()));
        } catch (DuplicateKeyException exception) {
            throw seatTaken();
        }
        events.publish(roomId, "BOT_ADDED");
        return get(userId, roomId);
    }

    @Transactional
    public RoomView removeBot(long userId, long roomId, long playerId) {
        GameRow game = requireRoom(roomId, true);
        requireHost(userId, game);
        requireWaiting(game);
        GamePlayerRow bot = repository.gamePlayer(roomId, playerId)
                .filter(p -> repository.botUserIds(roomId).contains(p.userId()))
                .orElseThrow(() -> new BusinessException("PARAM_ERROR", "只能移除本房间的机器人"));
        repository.deleteGamePlayer(bot.id());
        repository.deleteUnreferencedBotUser(bot.userId());
        events.publish(roomId, "BOT_REMOVED");
        return get(userId, roomId);
    }

    public void requireHost(long userId, GameRow game) {
        requirePlayer(game.id(), userId);
        if (game.ownerUserId() != userId) throw new BusinessException("FORBIDDEN", "只有房主可以操作");
    }

    @Transactional
    public void leave(long userId, long roomId) {
        GameRow game = requireRoom(roomId, true);
        if ("CLOSED".equals(game.status())) return;
        GamePlayerRow player = requirePlayer(roomId, userId);
        switch (game.status()) {
            case "PLAYING" -> {
                if (game.phase() != Phase.ROLE_CONFIRM)
                    throw new BusinessException("INVALID_PHASE", "正式对局进行中，不能退出房间");
                cancelOpening(game, userId);
                return;
            }
            case "FINISHED" -> repository.leaveGamePlayer(player.id());
            case "WAITING" -> repository.deleteGamePlayer(player.id());
            default -> throw new BusinessException("INVALID_PHASE", "当前房间不能退出");
        }
        transferOrClose(game, player.userId());
        events.publish(roomId, "PLAYER_LEFT");
    }

    private void cancelOpening(GameRow game, long leavingUserId) {
        List<GamePlayerRow> remaining = repository.players(game.id()).stream()
                .filter(p -> p.userId() != leavingUserId).toList();
        Set<Long> bots = repository.botUserIds(game.id());
        List<GamePlayerRow> humans = remaining.stream().filter(p -> !bots.contains(p.userId())).toList();
        Long replacementId = null;
        if (!humans.isEmpty()) {
            long owner = game.ownerUserId() == leavingUserId ? nextOwner(humans).userId() : game.ownerUserId();
            replacementId = repository.insertWaitingGame(game.code(), owner, game.playerCount(), game.rules());
            for (GamePlayerRow member : remaining)
                repository.insertGamePlayer(replacementId, member.userId(), member.nickname(), member.seatNo());
        }
        closeActiveRoom(game.id());
        if (replacementId != null) events.publishOpeningCancelled(game.id(), replacementId);
        events.publish(game.id(), "ROOM_CLOSED");
    }

    /** Caller holds the room row lock. Normal settlements use the existing archival flow. */
    public void closeActiveRoom(long roomId) {
        repository.closeGame(roomId);
        repository.archiveGamePlayers(roomId);
        repository.deleteBotTestGame(roomId);
    }

    private void transferOrClose(GameRow game, long leavingUserId) {
        List<GamePlayerRow> remaining = repository.players(game.id());
        Set<Long> bots = repository.botUserIds(game.id());
        List<GamePlayerRow> humans = remaining.stream().filter(p -> !bots.contains(p.userId())).toList();
        if (humans.isEmpty()) {
            closeActiveRoom(game.id());
            events.publish(game.id(), "ROOM_CLOSED");
        }
        else if (game.ownerUserId() == leavingUserId) {
            repository.updateGameOwner(game.id(), nextOwner(humans).userId());
        }
    }

    @Transactional(readOnly = true)
    public RoomView current(long userId) {
        GameRow game = repository.activeGameForUser(userId).orElse(null);
        return game == null ? null : get(userId, game.id());
    }

    @Transactional(readOnly = true)
    public InvitePreview preview(long userId, String code) {
        if (code == null || !code.matches("\\d{6}")) throw new BusinessException("PARAM_ERROR", "请输入 6 位房间号");
        GameRow game = repository.waitingGameByCode(code, false)
                .or(() -> repository.latestGameByCode(code))
                .orElseThrow(() -> new BusinessException("NOT_FOUND", "房间不存在"));
        List<GamePlayerRow> players = repository.players(game.id());
        boolean member = players.stream().anyMatch(p -> p.userId() == userId);
        Set<Integer> occupied = players.stream().map(GamePlayerRow::seatNo).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        return new InvitePreview(code, game.status(), game.playerCount(), players.size(), occupied.size(), member,
                member ? game.id() : null, IntStream.rangeClosed(1, game.playerCount())
                .mapToObj(n -> new InviteSeat(n, occupied.contains(n))).toList());
    }

    public record InviteSeat(int seatNo, boolean occupied) {}
    public record InvitePreview(String roomCode, String status, int maxPlayers, int currentPlayers, int seatedPlayers,
                                boolean member, Long roomId, List<InviteSeat> seats) {}

    @Transactional(readOnly = true)
    public RoomView get(long userId, long roomId) {
        GameRow game = requireRoom(roomId, false);
        if ("FINISHED".equals(game.status()) || "CLOSED".equals(game.status())) {
            GameRow latest = repository.latestGameForRoomCodeAndUser(game.code(), userId).orElse(game);
            if (latest.id() > game.id()) game = latest;
        }
        if ("CLOSED".equals(game.status())) throw new BusinessException("NOT_FOUND", "房间已关闭");
        GameRow selectedGame = game;
        GamePlayerRow me = requirePlayer(selectedGame.id(), userId);
        List<PlayerView> players = repository.roomPlayers(selectedGame.id()).stream()
                .map(p -> new PlayerView(p.gamePlayerId(), p.userId() == userId, p.nickname(), p.avatarUrl(), p.seatNo(),
                        p.seatNo() != null,
                        p.userId() == selectedGame.ownerUserId(), p.online(), p.isBot())).toList();
        int seatedPlayers = (int) players.stream().filter(PlayerView::seated).count();
        boolean allSeatsCovered = seatedPlayers == selectedGame.playerCount()
                && players.stream().map(PlayerView::seatNo).collect(Collectors.toSet())
                .containsAll(IntStream.rangeClosed(1, selectedGame.playerCount()).boxed().toList());
        Long currentGameId = "WAITING".equals(selectedGame.status()) ? null : selectedGame.id();
        return new RoomView(selectedGame.id(), selectedGame.code(), selectedGame.playerCount(), selectedGame.status(), currentGameId,
                selectedGame.ownerUserId() == userId, me.id(), me.seatNo(), players.size(), seatedPlayers, players,
                players.size() == selectedGame.playerCount() && allSeatsCovered
                        && selectedGame.ownerUserId() == userId && "WAITING".equals(selectedGame.status()),
                selectedGame.rules().voteMode(), selectedGame.rules().maxRejections(), selectedGame.rules().leaderMode());
    }

    public GameRow requireRoom(long id, boolean lock) {
        return repository.game(id, lock).orElseThrow(() -> new BusinessException("NOT_FOUND", "房间不存在"));
    }
    public GamePlayerRow requirePlayer(long gameId, long userId) {
        return repository.player(gameId, userId).orElseThrow(() -> new BusinessException("FORBIDDEN", "你不在此房间"));
    }
    private void ensureNoActiveRoom(long userId) {
        if (repository.activeGameForUser(userId).isPresent()) throw new BusinessException("ACTIVE_ROOM_EXISTS", "你已有进行中的房间");
    }
    private void requireWaiting(GameRow game) {
        if (!"WAITING".equals(game.status())) throw new BusinessException("INVALID_PHASE", "游戏开始后不能调整座位");
    }
    private int firstEmptySeat(List<GamePlayerRow> players, int maxPlayers) {
        Set<Integer> occupied = players.stream().map(GamePlayerRow::seatNo).filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        return IntStream.rangeClosed(1, maxPlayers).filter(seat -> !occupied.contains(seat)).findFirst()
                .orElseThrow(() -> new BusinessException("房间没有空座位"));
    }
    private GamePlayerRow nextOwner(List<GamePlayerRow> players) {
        return players.get(random.nextInt(players.size()));
    }
    private BusinessException seatTaken() {
        return new BusinessException("SEAT_TAKEN", "该座位刚刚被其他玩家占用，请重新选择");
    }
    private String normalizedNickname(String requested, String fallback) {
        String value = StringUtils.hasText(requested) ? requested.trim() : StringUtils.hasText(fallback) ? fallback.trim() : "玩家";
        return value.length() > 32 ? value.substring(0, 32) : value;
    }

    public record CreateRequest(int maxPlayers, String nickname, String voteMode,
                                JsonNode maxRejections, String leaderMode) {
        RoomRules rules() {
            return new RoomRules(voteMode == null ? RoomRules.DEFAULT.voteMode() : voteMode,
                    maxRejections == null || maxRejections.isNull()
                            ? RoomRules.DEFAULT.maxRejections() : rejectionLimit(maxRejections),
                    leaderMode == null ? RoomRules.DEFAULT.leaderMode() : leaderMode);
        }
    }
    public record RulesRequest(String voteMode, JsonNode maxRejections, String leaderMode) {
        RoomRules rules() {
            return new RoomRules(voteMode, rejectionLimit(maxRejections), leaderMode);
        }
    }
    private static int rejectionLimit(JsonNode value) {
        if (value == null || !value.isIntegralNumber() || !value.canConvertToInt())
            throw new BusinessException("PARAM_ERROR", "强制轮次数必须为 3 或 5");
        return value.intValue();
    }
    public record JoinRequest(String roomCode, String nickname) {}
    public record SeatRequest(Integer seatNo) {}
    public record PlayerView(long playerId, boolean me, String nickname, String avatarUrl,
                             Integer seatNo, boolean seated, boolean host, boolean online, boolean isBot) {}
    public record RoomView(long roomId, String roomCode, int maxPlayers, String status, Long currentGameId, boolean host,
                           long myPlayerId, Integer mySeatNo, int currentPlayers, int seatedPlayers,
                           List<PlayerView> players, boolean canStart, String voteMode, int maxRejections, String leaderMode) {
        public boolean isTestGame() { return players.stream().anyMatch(PlayerView::isBot); }
    }
}
