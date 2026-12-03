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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.util.StringUtils;
import org.springframework.dao.DuplicateKeyException;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

@Service
public class RoomService {
    public static final int MAX_ROOM_MEMBERS = 20;
    private final AvalonRepository repository;
    private final RoomEventPublisher events;
    private final SecureRandom random = new SecureRandom();

    private final boolean testFeatures;
    private final Long developerBotUserId;
    private final byte[] developerBotKeyHash;
    static final String DEVELOPER_BOT_HEADER = "X-Avalon-Developer-Bot-Key";

    public RoomService(AvalonRepository repository, RoomEventPublisher events) {
        this(repository, events, true, null, null);
    }

    @Autowired
    public RoomService(AvalonRepository repository, RoomEventPublisher events, Environment environment) {
        this(repository, events, environment.matchesProfiles("local & !prod"),
                environment.getProperty("AVALON_DEVELOPER_BOTS_USER_ID", Long.class),
                botKeyHash(environment.getProperty("AVALON_DEVELOPER_BOTS_KEY_SHA256")));
    }

    private RoomService(AvalonRepository repository, RoomEventPublisher events, boolean testFeatures,
                        Long developerBotUserId, byte[] developerBotKeyHash) {
        this.repository = repository;
        this.events = events;
        this.testFeatures = testFeatures;
        this.developerBotUserId = developerBotUserId;
        this.developerBotKeyHash = developerBotKeyHash;
    }

    private static byte[] botKeyHash(String value) {
        return value != null && value.matches("[a-f0-9]{64}") ? HexFormat.of().parseHex(value) : null;
    }

    private boolean mayUseDeveloperBots(long userId, String key) {
        if (developerBotUserId == null || developerBotUserId != userId || developerBotKeyHash == null
                || key == null || !key.matches("[a-f0-9]{64}")) return false;
        try {
            byte[] presented = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.US_ASCII));
            return MessageDigest.isEqual(developerBotKeyHash, presented);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public RoomView forDeveloperBotClient(RoomView room, long userId, String key) {
        return !room.testFeatures() && room.host() && "WAITING".equals(room.status()) && mayUseDeveloperBots(userId, key)
                ? room.withTestFeatures() : room;
    }

    private void requireTestFeatures(long userId, String key) {
        if (!testFeatures && !mayUseDeveloperBots(userId, key))
            throw new BusinessException("FORBIDDEN", "正式环境不开放此操作");
    }

    @Transactional
    public RoomView create(long userId, int maxPlayers, String nickname) {
        return create(userId, maxPlayers, nickname, RoomRules.DEFAULT);
    }

    @Transactional
    public RoomView create(long userId, int maxPlayers, String nickname, RoomRules rules) {
        return create(userId, maxPlayers, nickname, rules, false);
    }

    @Transactional
    public RoomView create(long userId, int maxPlayers, String nickname, RoomRules rules, boolean manualOpening) {
        com.avalon.game.game.GameRuleConfig.forPlayers(maxPlayers);
        repository.lockUser(userId);
        ensureNoActiveRoom(userId);
        String name = normalizedNickname(null, repository.nickname(userId));
        for (int attempt = 0; attempt < 20; attempt++) {
            String code = String.format("%06d", random.nextInt(1_000_000));
            if (repository.activeRoomCodeExists(code)) continue;
            long gameId = manualOpening ? repository.insertWaitingGame(code, userId, maxPlayers, rules, null, true)
                    : repository.insertWaitingGame(code, userId, maxPlayers, rules);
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

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RoomView join(long userId, String code, String nickname) {
        return join(userId, code, null, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RoomView join(long userId, String code, Long roomRootId, boolean fromInvite) {
        if (code == null || !code.matches("\\d{6}")) throw new BusinessException("PARAM_ERROR", "请输入 6 位房间号");
        if (roomRootId != null && roomRootId <= 0) throw expiredInvite();
        repository.lockUser(userId);
        if (fromInvite && roomRootId == null) {
            // Old links contain only a reusable number. Only resume a known membership.
            GameRow current = repository.activeGameForUser(userId).orElseThrow(this::expiredInvite);
            if (!current.code().equals(code))
                throw new BusinessException("ACTIVE_ROOM_EXISTS", "你已有进行中的房间");
            return get(userId, current.id());
        }
        GameRow game = repository.joinableRoom(code, roomRootId)
                .orElseThrow(() -> fromInvite ? expiredInvite() : new BusinessException("NOT_FOUND", "房间不存在"));
        if ("CLOSED".equals(game.status()))
            throw fromInvite ? expiredInvite() : new BusinessException("NOT_FOUND", "房间已关闭");
        if (repository.player(game.id(), userId).isPresent()) return get(userId, game.id());
        ensureNoActiveRoom(userId);
        if ("FINISHED".equals(game.status()) && eligibleOwners(game).isEmpty())
            throw fromInvite ? expiredInvite() : new BusinessException("NOT_FOUND", "房间已关闭");
        requireCapacity(repository.players(game.id()));
        String name = normalizedNickname(null, repository.nickname(userId));
        if (!repository.restoreMembership(game.id(), userId, name, "FINISHED".equals(game.status())))
            repository.insertGamePlayer(game.id(), userId, name, null);
        events.publish(game.id(), "PLAYER_JOINED");
        return get(userId, game.id());
    }

    private void requireCapacity(List<GamePlayerRow> members) {
        if (members.size() >= MAX_ROOM_MEMBERS)
            throw new BusinessException("ROOM_FULL", "当前房间人数已达到20人上限，暂时无法加入。");
    }

    private BusinessException expiredInvite() {
        return new BusinessException("INVITE_EXPIRED", "请向好友获取新的邀请");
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
        if (game.ownerUserId() != userId && repository.player(roomId, game.ownerUserId())
                .filter(owner -> owner.seatNo() == null).isPresent() && !repository.botUserIds(roomId).contains(userId))
            repository.updateGameOwner(roomId, userId);
        events.publish(roomId, player.seatNo() == null ? "PLAYER_SEATED" : "PLAYER_MOVED");
        return get(userId, roomId);
    }

    @Transactional
    public RoomView stand(long userId, long roomId) {
        GameRow game = requireRoom(roomId, true);
        requireWaiting(game);
        GamePlayerRow player = requirePlayer(roomId, userId);
        if (player.seatNo() != null) {
            if (game.ownerUserId() == userId) {
                List<GamePlayerRow> candidates = otherHumans(game.id(), userId, true);
                if (candidates.isEmpty()) throw new BusinessException("HOST_MUST_STAY", "房主不能起立");
                repository.updateGameOwner(roomId, nextOwner(candidates).userId());
            }
            repository.updateSeat(player.id(), null);
            events.publish(roomId, "PLAYER_STOOD");
        }
        return get(userId, roomId);
    }

    @Transactional
    public RoomView addBot(long userId, long roomId) {
        return addBot(userId, roomId, null);
    }

    @Transactional
    public RoomView addBot(long userId, long roomId, String developerKey) {
        requireTestFeatures(userId, developerKey);
        GameRow game = requireRoom(roomId, true);
        requireHost(userId, game);
        requireWaiting(game);
        List<GamePlayerRow> players = repository.players(roomId);
        requireCapacity(players);
        int seat = firstEmptySeat(players, game.playerCount());
        Set<String> names = players.stream().map(GamePlayerRow::nickname).collect(Collectors.toSet());
        int number = IntStream.rangeClosed(1, game.playerCount()).filter(n -> !names.contains("机器人" + n)).findFirst().orElse(1);
        String nickname = "机器人" + number;
        long botId = repository.insertUser("BOT", java.util.UUID.randomUUID().toString(), nickname);
        try {
            repository.insertGamePlayer(roomId, botId, nickname, seat);
        } catch (DuplicateKeyException exception) {
            throw seatTaken();
        }
        events.publish(roomId, "BOT_ADDED");
        return get(userId, roomId);
    }

    @Transactional
    public RoomView removeBot(long userId, long roomId, long playerId) {
        return removeBot(userId, roomId, playerId, null);
    }

    @Transactional
    public RoomView removeBot(long userId, long roomId, long playerId, String developerKey) {
        requireTestFeatures(userId, developerKey);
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

    @Transactional
    public RoomView removeMember(long userId, long roomId, long playerId) {
        GameRow game = requireRoom(roomId, true);
        requireHost(userId, game);
        requireWaiting(game);
        GamePlayerRow target = repository.gamePlayer(roomId, playerId)
                .filter(player -> player.userId() != userId && player.seatNo() != null &&
                        !repository.botUserIds(roomId).contains(player.userId()))
                .orElseThrow(() -> new BusinessException("PARAM_ERROR", "只能移除本房间的其他成员"));
        repository.deleteGamePlayer(target.id());
        events.publishMemberRemoved(roomId, target.userId());
        return get(userId, roomId);
    }

    public void requireHost(long userId, GameRow game) {
        requirePlayer(game.id(), userId);
        if (game.ownerUserId() != userId) throw new BusinessException("FORBIDDEN", "只有房主可以操作");
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void leave(long userId, long requestedRoomId) {
        GameRow game = requireRoom(requestedRoomId, true);
        if (game.phase() == Phase.FINISHED && repository.player(game.id(), userId).isEmpty()) {
            requireFormerMember(game.id(), userId);
            long successorId = currentSuccessor(game.id(), userId).map(GameRow::id)
                    .orElseThrow(RoomService::staleSettlement);
            game = repository.game(successorId, true).orElseThrow(RoomService::staleSettlement);
            // A deal or room closing can win the successor row lock after the first read.
            if (!"WAITING".equals(game.status()) || !repository.firstSuccessorId(repository.roomRootId(requestedRoomId),
                    requestedRoomId).filter(id -> id == successorId).isPresent()) throw staleSettlement();
        }
        long roomId = game.id();
        if ("CLOSED".equals(game.status())) return;
        GamePlayerRow player = requirePlayer(roomId, userId);
        if (game.ownerUserId() == userId && ("WAITING".equals(game.status()) || game.phase() == Phase.ROLE_CONFIRM)
                && otherHumans(roomId, userId, false).isEmpty())
            throw new BusinessException("HOST_MUST_STAY", "房主可以关闭房间");
        switch (game.status()) {
            case "PLAYING" -> {
                if (player.seatNo() == null && player.role() == null) {
                    repository.leaveGamePlayer(player.id());
                    events.publishMemberLeft(roomId, userId);
                    return;
                }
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
        events.publishMemberLeft(roomId, userId);
    }

    private void requireFormerMember(long gameId, long userId) {
        if (repository.formerMember(gameId, userId).isEmpty())
            throw new BusinessException("FORBIDDEN", "你不在此房间");
    }

    private static BusinessException staleSettlement() {
        return new BusinessException("ROOM_CHANGED", "房间状态已更新，请在当前房间操作");
    }

    private void cancelOpening(GameRow game, long leavingUserId) {
        List<GamePlayerRow> remaining = repository.players(game.id()).stream()
                .filter(p -> p.userId() != leavingUserId).toList();
        Set<Long> bots = repository.botUserIds(game.id());
        List<GamePlayerRow> humans = remaining.stream().filter(p -> !bots.contains(p.userId())).toList();
        Long replacementId = null;
        if (!humans.isEmpty()) {
            long owner = game.ownerUserId() == leavingUserId ? nextOwner(humans).userId() : game.ownerUserId();
            long root = repository.roomRootId(game.id());
            replacementId = game.manualOpening()
                    ? repository.insertWaitingGame(game.code(), owner, game.playerCount(), game.rules(), root, true)
                    : repository.insertWaitingGame(game.code(), owner, game.playerCount(), game.rules(), root);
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
        List<GamePlayerRow> candidates = eligibleOwners(game);
        if (candidates.isEmpty()) {
            closeActiveRoom(game.id());
            events.publish(game.id(), "ROOM_CLOSED");
        } else if (game.ownerUserId() == leavingUserId ||
                candidates.stream().noneMatch(player -> player.userId() == game.ownerUserId())) {
            repository.updateGameOwner(game.id(), nextOwner(candidates).userId());
        }
    }

    private List<GamePlayerRow> otherHumans(long roomId, long userId, boolean seated) {
        Set<Long> bots = repository.botUserIds(roomId);
        return repository.players(roomId).stream()
                .filter(p -> p.userId() != userId && !bots.contains(p.userId()) && (!seated || p.seatNo() != null))
                .toList();
    }

    public java.util.Optional<GameRow> currentSuccessor(long roomId, long userId) {
        return repository.latestGameForRootAndUser(repository.roomRootId(roomId), userId).filter(game -> game.id() > roomId);
    }

    public java.util.Optional<GamePlayerRow> settlementMembership(long roomId, long userId) {
        return currentSuccessor(roomId, userId).flatMap(next -> repository.formerMember(roomId, userId));
    }

    private List<GamePlayerRow> eligibleOwners(GameRow game) {
        Set<Long> bots = repository.botUserIds(game.id());
        boolean settled = "FINISHED".equals(game.status());
        return repository.players(game.id()).stream()
                .filter(player -> !bots.contains(player.userId()))
                .filter(player -> !settled || player.seatNo() != null && player.role() != null)
                .toList();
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
        if ("FINISHED".equals(game.status()) || "CLOSED".equals(game.status()))
            game = currentSuccessor(game.id(), userId).orElse(game);
        if ("CLOSED".equals(game.status())) throw new BusinessException("NOT_FOUND", "房间已关闭");
        return view(userId, game, requirePlayer(game.id(), userId));
    }

    @Transactional(readOnly = true)
    public RoomView viewedRoom(long userId, long roomId) {
        GameRow game = requireRoom(roomId, false);
        if (game.phase() != Phase.FINISHED) return get(userId, roomId);
        GamePlayerRow viewer = repository.player(roomId, userId).or(() -> settlementMembership(roomId, userId))
                .orElseThrow(() -> new BusinessException("FORBIDDEN", "你不在此房间"));
        return view(userId, game, viewer);
    }

    private RoomView view(long userId, GameRow selectedGame, GamePlayerRow me) {
        List<PlayerView> players = repository.roomPlayers(selectedGame.id()).stream()
                .map(p -> new PlayerView(p.gamePlayerId(), p.userId() == userId, p.nickname(), p.avatarUrl(), p.seatNo(),
                        p.seatNo() != null,
                        p.userId() == selectedGame.ownerUserId(), p.online(), p.isBot())).toList();
        int members = players.size();
        int seatedPlayers = (int) players.stream().filter(PlayerView::seated).count();
        boolean allSeatsCovered = seatedPlayers == selectedGame.playerCount()
                && players.stream().map(PlayerView::seatNo).collect(Collectors.toSet())
                .containsAll(IntStream.rangeClosed(1, selectedGame.playerCount()).boxed().toList());
        Long currentGameId = "WAITING".equals(selectedGame.status()) ? null : selectedGame.id();
        boolean waiting = currentGameId == null;
        boolean host = selectedGame.ownerUserId() == userId;
        MemberMode memberMode = me.seatNo() != null ? MemberMode.PLAYER : waiting ? MemberMode.UNSEATED : MemberMode.SPECTATOR;
        boolean canLeaveLobby = !host || players.stream().anyMatch(p -> !p.me() && !p.isBot());
        if (!waiting) players = players.stream().filter(PlayerView::seated).toList();
        boolean canStart = allSeatsCovered && host && me.seatNo() != null && waiting
                && players.stream().anyMatch(p -> p.seated() && !p.isBot());
        return new RoomView(selectedGame.id(), selectedGame.code(), selectedGame.playerCount(), selectedGame.status(), currentGameId,
                host, me.id(), me.seatNo(), members, seatedPlayers, players, canStart,
                selectedGame.rules().voteMode(), selectedGame.rules().maxRejections(), selectedGame.rules().leaderMode(),
                repository.roomRootId(selectedGame.id()), MAX_ROOM_MEMBERS, memberMode, waiting ? 0 : selectedGame.playerCount(),
                testFeatures, canLeaveLobby);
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
    public GamePlayerRow nextOwner(List<GamePlayerRow> humans) {
        List<GamePlayerRow> seated = humans.stream().filter(p -> p.seatNo() != null).toList();
        List<GamePlayerRow> candidates = seated.isEmpty() ? humans : seated;
        return candidates.get(random.nextInt(candidates.size()));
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
    public record JoinRequest(String roomCode, String nickname, Long roomRootId, boolean fromInvite) {}
    public enum MemberMode { PLAYER, UNSEATED, SPECTATOR }
    public record SeatRequest(Integer seatNo) {}
    public record PlayerView(long playerId, boolean me, String nickname, String avatarUrl,
                             Integer seatNo, boolean seated, boolean host, boolean online, boolean isBot) {}
    public record RoomView(long roomId, String roomCode, int maxPlayers, String status, Long currentGameId, boolean host,
                           long myPlayerId, Integer mySeatNo, int currentPlayers, int seatedPlayers,
                           List<PlayerView> players, boolean canStart, String voteMode, int maxRejections, String leaderMode,
                           long roomRootId, int maxRoomMembers, MemberMode memberMode, int participantCount,
                           boolean testFeatures, boolean canLeaveLobby) {
        public boolean isTestGame() { return players.stream().anyMatch(PlayerView::isBot); }
        private RoomView withTestFeatures() {
            return new RoomView(roomId, roomCode, maxPlayers, status, currentGameId, host, myPlayerId, mySeatNo,
                    currentPlayers, seatedPlayers, players, canStart, voteMode, maxRejections, leaderMode,
                    roomRootId, maxRoomMembers, memberMode, participantCount, true, canLeaveLobby);
        }

        public RoomView forLegacyClient() {
            boolean watching = memberMode == MemberMode.SPECTATOR;
            return new RoomView(roomId, roomCode, maxPlayers, watching ? "WAITING" : status,
                    watching ? null : currentGameId, host, myPlayerId, mySeatNo, seatedPlayers, seatedPlayers, players,
                    canStart, voteMode, maxRejections, leaderMode, roomRootId, maxRoomMembers, memberMode, participantCount, testFeatures, canLeaveLobby);
        }
    }
}
