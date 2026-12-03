package com.avalon.game.game;

import com.avalon.game.common.BusinessException;
import com.avalon.game.game.AvalonRepository.*;
import com.avalon.game.game.GameTypes.*;
import com.avalon.game.realtime.RoomEventPublisher;
import com.avalon.game.room.RoomService;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Isolation;

import java.security.SecureRandom;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class GameService {
    private final AvalonRepository repository;
    private final RoomService roomService;
    private final RoleVisibilityService visibilityService;
    private final RoomEventPublisher events;
    private final SecureRandom random = new SecureRandom();
    private final AssassinationDrafts assassinationDrafts = new AssassinationDrafts();

    public GameService(AvalonRepository repository, RoomService roomService,
                       RoleVisibilityService visibilityService, RoomEventPublisher events) {
        this.repository = repository;
        this.roomService = roomService;
        this.visibilityService = visibilityService;
        this.events = events;
    }

    @Transactional
    public GameState start(long userId, long gameId) {
        return start(userId, gameId, false);
    }

    @Transactional
    public GameState start(long userId, long gameId, boolean confirmHostTransfer) {
        GameRow game = roomService.requireRoom(gameId, true);
        roomService.requireHost(userId, game);
        if (game.manualOpening()) throw new BusinessException("INVALID_PHASE", "请使用新版开局流程");
        if (!"WAITING".equals(game.status())) throw new BusinessException("游戏已经开始");
        List<GamePlayerRow> players = seatedMembers(gameId);
        requireCompleteSeating(players, game.playerCount());
        if (players.stream().noneMatch(p -> p.userId() == userId)) {
            if (!confirmHostTransfer)
                throw new BusinessException("HOST_TRANSFER_REQUIRED", "房主需确认移交权限后开局");
            Set<Long> bots = repository.botUserIds(gameId);
            List<GamePlayerRow> humans = players.stream().filter(p -> !bots.contains(p.userId())).toList();
            if (humans.isEmpty()) throw new BusinessException("SEATS_INCOMPLETE", "至少需要一名真人入座");
            repository.updateGameOwner(gameId, roomService.nextOwner(humans).userId());
        }
        initializeGame(game, players);
        events.publish(gameId, "GAME_STARTED");
        return state(userId, gameId);
    }

    @Transactional
    public GameState dealRoles(long userId, long gameId) {
        GameRow game = roomService.requireRoom(gameId, true);
        roomService.requireHost(userId, game);
        if (game.manualOpening() && game.phase() == Phase.ROLE_CONFIRM && "PLAYING".equals(game.status()))
            return state(userId, gameId);
        if (!"WAITING".equals(game.status()))
            throw new BusinessException("INVALID_PHASE", "当前不能发放身份");
        List<GamePlayerRow> players = seatedMembers(gameId);
        requireCompleteSeating(players, game.playerCount());
        if (players.stream().noneMatch(p -> p.userId() == userId))
            throw new BusinessException("FORBIDDEN", "房主需要先入座");
        repository.markManualOpening(gameId);
        initializeGame(game, players);
        events.publish(gameId, "ROLE_DEALT");
        return state(userId, gameId);
    }

    @Transactional
    public GameState startConfirmedGame(long userId, long gameId) {
        Context c = context(userId, gameId, true);
        roomService.requireHost(userId, c.game);
        if (!c.game.manualOpening())
            throw new BusinessException("INVALID_PHASE", "此房间使用旧版开局流程");
        if (c.game.phase() == Phase.TEAM_BUILDING) return state(userId, gameId);
        GameActionPolicy.requirePhase(c.game.phase(), Phase.ROLE_CONFIRM);
        List<GamePlayerRow> players = repository.gamePlayers(gameId);
        requireCompleteSeating(players, c.game.playerCount());
        if (players.stream().anyMatch(player -> !player.confirmed()))
            throw new BusinessException("ROLES_UNCONFIRMED", "请等待全员确认身份");
        repository.beginFirstRound(gameId);
        events.publish(gameId, "GAME_STARTED");
        return state(userId, gameId);
    }

    private void initializeGame(GameRow game, List<GamePlayerRow> players) {
        GameRuleConfig config = GameRuleConfig.forPlayers(players.size());
        List<Long> leaderOrder = List.of();
        GamePlayerRow first;
        if ("RANDOM".equals(game.rules().leaderMode())) {
            List<GamePlayerRow> rotation = new ArrayList<>(players);
            Collections.shuffle(rotation, random);
            leaderOrder = rotation.stream().map(GamePlayerRow::id).toList();
            first = rotation.getFirst();
        } else {
            first = players.get(random.nextInt(players.size()));
        }
        int leaderSeat = requireSeat(first);
        long leaderId = first.id();
        Long ladyHolderId = null;
        if (config.ladyOfLake()) {
            int holderSeat = GameRulesEngine.initialLadyHolderSeat(leaderSeat, players.size());
            ladyHolderId = players.stream().filter(p -> Objects.equals(p.seatNo(), holderSeat)).findFirst().orElseThrow().id();
        }
        List<Role> roles = GameRulesEngine.shuffledRoles(config, random);
        for (int i = 0; i < players.size(); i++) repository.assignRole(game.id(), players.get(i).id(), roles.get(i));
        repository.startGame(game.id(), leaderId, ladyHolderId, leaderOrder);
    }

    @Transactional(readOnly = true)
    public MyRoleView myRole(long userId, long gameId) {
        Context context = context(userId, gameId, false);
        GamePlayerRow mine = context.player;
        List<RoleVisibilityService.RolePlayer> all = repository.gamePlayers(gameId).stream()
                .map(gp -> new RoleVisibilityService.RolePlayer(gp.id(), requireSeat(gp), gp.nickname(), gp.role())).toList();
        String instruction = switch (mine.role()) {
            case MERLIN -> "保护好自己的身份，帮助正义阵营找出邪恶玩家。";
            case PERCIVAL -> "你看到的是梅林与莫甘娜，但无法分辨他们。";
            case LOYAL_SERVANT -> "找出邪恶阵营，并让三个任务成功。";
            case MORGANA -> "伪装成梅林，误导派西维尔。";
            case ASSASSIN -> "找出并刺杀梅林；可提前发动刺杀，但所有邪恶身份将公开，且无法回到任务阶段。";
            case MINION -> "与邪恶同伴合作，让三个任务失败。";
            case MORDRED -> "梅林看不到你；与邪恶同伴合作让三个任务失败。";
            case OBERON -> "你属于邪恶阵营，但你与其他邪恶玩家互不可见。";
        };
        return new MyRoleView(mine.role().name(), mine.role().label(), mine.alignment().name(),
                mine.alignment() == Alignment.GOOD ? "正义阵营" : "邪恶阵营", mine.confirmed(), instruction,
                visibilityService.visiblePlayers(mine.id(), mine.role(), all));
    }

    @Transactional
    public GameState confirmRole(long userId, long gameId) {
        Context c = context(userId, gameId, true);
        if (c.player.confirmed() && c.game.manualOpening()) return state(userId, gameId);
        GameActionPolicy.requirePhase(c.game.phase(), Phase.ROLE_CONFIRM);
        repository.confirmRole(gameId, c.player.id());
        if (!c.game.manualOpening() && repository.confirmedCount(gameId) == c.game.playerCount())
            repository.setPhase(gameId, Phase.TEAM_BUILDING);
        events.publish(gameId, "ROLE_CONFIRMED");
        return state(userId, gameId);
    }

    @Transactional
    public TeamDraft updateTeamDraft(long userId, long gameId, TeamDraftRequest request) {
        Context c = teamBuildingContext(userId, gameId);
        TeamDraft draft = currentTeamDraft(c.game);
        requireDraftVersion(c.game, draft, request.missionNo(), request.proposalNo(),
                request.leaderPlayerId(), request.expectedRevision());
        requireDraftMembers(gameId, request.playerIds(), GameRuleConfig.forPlayers(c.game.playerCount()).teamSize(c.game.missionNo()));
        TeamDraft next = new TeamDraft(gameId, draft.missionNo(), draft.proposalNo(), draft.leaderPlayerId(),
                request.playerIds(), draft.nominatedPlayerIds(), draft.nominated(), draft.revision() + 1);
        repository.saveTeamDraft(gameId, next);
        events.publishTeamDraft(gameId, next);
        return next;
    }

    @Transactional
    public TeamDraft nominateTeam(long userId, long gameId, TeamDraftRequest request) {
        Context c = teamBuildingContext(userId, gameId);
        TeamDraft draft = currentTeamDraft(c.game);
        if (draft.nominated()) throw new BusinessException("ALREADY_NOMINATED", "本次提案已经提名，仍可调整人选后确认发车");
        requireDraftVersion(c.game, draft, request.missionNo(), request.proposalNo(),
                request.leaderPlayerId(), request.expectedRevision());
        GameActionPolicy.requireTeamSize(request.playerIds(), GameRuleConfig.forPlayers(c.game.playerCount()).teamSize(c.game.missionNo()));
        if (!draft.selectedPlayerIds().equals(request.playerIds()))
            throw new BusinessException("STALE_DRAFT", "人选尚未同步，请刷新后重试");
        TeamDraft next = new TeamDraft(gameId, draft.missionNo(), draft.proposalNo(), draft.leaderPlayerId(),
                draft.selectedPlayerIds(), draft.selectedPlayerIds(), true, draft.revision() + 1);
        repository.saveTeamDraft(gameId, next);
        events.publishTeamDraft(gameId, next);
        return next;
    }

    @Transactional
    public GameState submitTeam(long userId, long gameId, List<Long> playerIds) {
        return submitTeam(userId, gameId, new TeamRequest(playerIds));
    }

    @Transactional
    public GameState submitTeam(long userId, long gameId, TeamRequest request) {
        Context c = teamBuildingContext(userId, gameId);
        List<Long> playerIds = request.playerIds();
        // Missing context denotes a released legacy client or bot. Preserve direct /team semantics.
        if (request.hasDraftContext()) {
            if (request.missionNo() == null || request.proposalNo() == null || request.leaderPlayerId() == null || request.expectedDraftRevision() == null)
                throw new BusinessException("PARAM_ERROR", "选人上下文不完整");
            TeamDraft draft = currentTeamDraft(c.game);
            requireDraftVersion(c.game, draft, request.missionNo(), request.proposalNo(),
                    request.leaderPlayerId(), request.expectedDraftRevision());
            if (!draft.selectedPlayerIds().equals(playerIds))
                throw new BusinessException("STALE_DRAFT", "最终人选与同步草稿不一致，请刷新后重试");
        }
        GameRuleConfig config = GameRuleConfig.forPlayers(c.game.playerCount());
        GameActionPolicy.requireTeamSize(playerIds, config.teamSize(c.game.missionNo()));
        requireDraftMembers(gameId, playerIds, config.teamSize(c.game.missionNo()));
        long proposalId = repository.insertProposal(gameId, c.game.missionNo(), c.game.proposalNo(), c.player.id(),
                playerIds.stream().sorted().toList());
        if (c.game.rejections() >= c.game.rules().maxRejections() - 1) {
            repository.forceApproveProposal(proposalId, c.game.playerCount());
            beginMission(c.game, proposalId, config);
        } else {
            repository.setPhase(gameId, Phase.TEAM_VOTING);
            events.publish(gameId, "TEAM_SUBMITTED");
        }
        return state(userId, gameId);
    }

    private Context teamBuildingContext(long userId, long gameId) {
        Context c = context(userId, gameId, true); // Same DB lock across drafts, bots, votes and final dispatch.
        GameActionPolicy.requirePhase(c.game.phase(), Phase.TEAM_BUILDING);
        if (!"PLAYING".equals(c.game.status())) throw new BusinessException("INVALID_PHASE", "当前对局不能选人");
        GameActionPolicy.requireLeader(c.player.id(), c.game.leaderGamePlayerId());
        return c;
    }
    private TeamDraft currentTeamDraft(GameRow game) {
        TeamDraft draft = repository.teamDraft(game.id());
        return draft != null && draft.matches(game) ? draft : TeamDraft.empty(game);
    }
    private void requireDraftVersion(GameRow game, TeamDraft draft, int missionNo, int proposalNo, long leaderPlayerId, long revision) {
        if (missionNo != game.missionNo() || proposalNo != game.proposalNo() ||
                !Long.valueOf(leaderPlayerId).equals(game.leaderGamePlayerId()) || revision != draft.revision())
            throw new BusinessException("STALE_DRAFT", "选人状态已更新，请刷新后重试");
    }
    private void requireDraftMembers(long gameId, List<Long> ids, int maximum) {
        if (ids == null || ids.size() > maximum || ids.stream().anyMatch(id -> id == null || id <= 0) ||
                new HashSet<>(ids).size() != ids.size()) throw new BusinessException("PARAM_ERROR", "选人包含重复成员或超过人数上限");
        for (Long id : ids) repository.gamePlayer(gameId, id).filter(p -> p.seatNo() != null && p.role() != null)
                .orElseThrow(() -> new BusinessException("PARAM_ERROR", "队伍中包含无效玩家"));
    }

    @Transactional
    public GameState vote(long userId, long gameId, VoteChoice choice) {
        if (choice == null) throw new BusinessException("PARAM_ERROR", "请选择赞成或反对");
        Context c = context(userId, gameId, true);
        GameActionPolicy.requirePhase(c.game.phase(), Phase.TEAM_VOTING);
        ProposalRow proposal = currentProposal(c.game);
        try { repository.insertVote(proposal.id(), c.player.id(), choice); }
        catch (DuplicateKeyException e) { throw new BusinessException("DUPLICATE_ACTION", "你已经投过票了"); }
        int playerCount = c.game.playerCount();
        if (repository.voteCount(proposal.id()) == playerCount) {
            int approvals = repository.approveCount(proposal.id());
            boolean approved = GameRulesEngine.teamApproved(approvals, playerCount);
            repository.resolveProposal(proposal.id(), approved, approvals, playerCount - approvals);
            if (approved) {
                beginMission(c.game, proposal.id(), GameRuleConfig.forPlayers(playerCount));
            } else {
                int rejections = c.game.rejections() + 1;
                // Only an already-open final ballot from a pre-upgrade game can reach this branch.
                if (rejections >= c.game.rules().maxRejections()) {
                    repository.finish(gameId, Winner.EVIL, rejections == 3 ? "THREE_REJECTED_TEAMS" : "FIVE_REJECTED_TEAMS", null);
                    events.publish(gameId, "GAME_FINISHED");
                } else {
                    repository.updateAfterRejectedTeam(gameId, c.game.proposalNo() + 1, rejections, nextLeader(c.game));
                    events.publish(gameId, "TEAM_REJECTED");
                }
            }
            events.publish(gameId, "VOTE_COMPLETED");
        } else {
            events.publish(gameId, "VOTE_PROGRESS_UPDATED");
        }
        return state(userId, gameId);
    }

    private void beginMission(GameRow game, long proposalId, GameRuleConfig config) {
        int missionNo = game.missionNo();
        repository.insertMission(game.id(), missionNo, proposalId, config.teamSize(missionNo), config.failThreshold(missionNo));
        repository.setPhase(game.id(), Phase.MISSION_EXECUTING);
        events.publish(game.id(), "TEAM_APPROVED");
        events.publish(game.id(), "MISSION_STARTED");
    }

    @Transactional
    public GameState mission(long userId, long gameId, MissionChoice choice) {
        if (choice == null) throw new BusinessException("PARAM_ERROR", "请选择任务结果");
        Context c = context(userId, gameId, true);
        GameActionPolicy.requirePhase(c.game.phase(), Phase.MISSION_EXECUTING);
        MissionRow mission = currentMission(c.game);
        ProposalRow proposal = repository.proposal(mission.approvedProposalId())
                .orElseThrow(() -> new BusinessException("任务提案不存在"));
        List<Long> team = proposal.teamPlayerIds();
        GameActionPolicy.requireMissionMember(c.player.id(), team);
        GameActionPolicy.requireMissionChoice(c.player.role(), choice);
        try { repository.insertMissionAction(mission.id(), c.player.id(), choice); }
        catch (DuplicateKeyException e) { throw new BusinessException("DUPLICATE_ACTION", "你已经提交过任务了"); }
        if (repository.actionCount(mission.id()) == team.size()) {
            int fails = repository.failCount(mission.id());
            int successes = team.size() - fails;
            boolean failed = fails >= mission.failThreshold();
            repository.completeMission(mission.id(), successes, fails, failed);
            int goodScore = c.game.goodScore() + (failed ? 0 : 1);
            int evilScore = c.game.evilScore() + (failed ? 1 : 0);
            GameRulesEngine.MissionTransition transition = GameRulesEngine.transitionAfterMission(
                    GameRuleConfig.forPlayers(c.game.playerCount()), c.game.missionNo(), goodScore, evilScore);
            if (transition.phase() == Phase.FINISHED) {
                repository.applyMissionScore(gameId, goodScore, evilScore, Phase.FINISHED);
                repository.finish(gameId, Winner.EVIL, "THREE_FAILED_MISSIONS", null);
                events.publish(gameId, "GAME_FINISHED");
            } else if (transition.phase() == Phase.LADY_OF_LAKE) {
                repository.applyMissionScore(gameId, goodScore, evilScore, Phase.LADY_OF_LAKE);
                events.publish(gameId, "LADY_OF_LAKE_STARTED");
            } else if (transition.phase() == Phase.ASSASSINATION) {
                repository.applyMissionScore(gameId, goodScore, evilScore, Phase.ASSASSINATION);
                events.publish(gameId, "ASSASSINATION_STARTED");
            } else {
                repository.advanceAfterMission(gameId, goodScore, evilScore, c.game.missionNo() + 1, nextLeader(c.game));
                events.publish(gameId, "ROUND_CHANGED");
            }
            events.publish(gameId, "MISSION_COMPLETED");
        } else {
            events.publish(gameId, "MISSION_PROGRESS_UPDATED");
        }
        return state(userId, gameId);
    }

    @Transactional
    public LadyInspectionResult inspectWithLady(long userId, long gameId, long targetPlayerId) {
        Context c = context(userId, gameId, true);
        GameActionPolicy.requirePhase(c.game.phase(), Phase.LADY_OF_LAKE);
        if (c.game.goodScore() >= 3 || c.game.evilScore() >= 3)
            throw new BusinessException("INVALID_PHASE", "任务阶段已结束");
        GameActionPolicy.requireLadyHolder(c.player.id(), c.game.ladyHolderGamePlayerId());
        int used = repository.ladyActionCount(gameId);
        if (used >= 3) throw new BusinessException("INVALID_PHASE", "湖中仙女本局已经使用三次");
        List<GamePlayerRow> gamePlayers = repository.gamePlayers(gameId);
        Set<Long> playerIds = gamePlayers.stream().map(GamePlayerRow::id).collect(Collectors.toSet());
        Set<Long> holderHistory = repository.ladyHolderHistory(gameId);
        GameActionPolicy.requireLadyTarget(c.player.id(), targetPlayerId, playerIds, holderHistory);
        GamePlayerRow target = gamePlayers.stream().filter(p -> p.id() == targetPlayerId).findFirst()
                .orElseThrow(() -> new BusinessException("PARAM_ERROR", "目标玩家不在当前游戏"));
        repository.insertLadyAction(gameId, used + 1, c.player.id(), targetPlayerId, target.alignment());
        repository.updateLadyHolder(gameId, targetPlayerId);
        repository.advanceRound(gameId, c.game.missionNo() + 1, nextLeader(c.game));
        events.publish(gameId, "ROUND_CHANGED");
        events.publish(gameId, "LADY_OF_LAKE_COMPLETED");
        return new LadyInspectionResult(target.id(), requireSeat(target), target.nickname(), target.alignment().name());
    }

    @Transactional
    public GameState startAssassination(long userId, long gameId) {
        // Same game-row lock as votes, missions and Lady: revalidate after acquiring it.
        Context c = context(userId, gameId, true);
        if (!"PLAYING".equals(c.game.status())) throw new BusinessException("INVALID_PHASE", "当前对局不能发动提前刺杀");
        if (c.player.role() != Role.ASSASSIN) throw new BusinessException("FORBIDDEN", "只有刺客可以发动提前刺杀");
        if (!EnumSet.of(Phase.TEAM_BUILDING, Phase.TEAM_VOTING, Phase.MISSION_EXECUTING, Phase.LADY_OF_LAKE).contains(c.game.phase()))
            throw new BusinessException("INVALID_PHASE", "当前阶段不能发动提前刺杀");
        // Do not resolve or discard an unfinished proposal, mission or private Lady result.
        repository.setPhase(gameId, Phase.ASSASSINATION);
        events.publish(gameId, "ASSASSINATION_STARTED");
        return state(userId, gameId);
    }

    @Transactional
    public GameState selectAssassinationTarget(long userId, long gameId, long targetPlayerId) {
        Context c = context(userId, gameId, true);
        GamePlayerRow target = requireAssassinationTarget(c, gameId, targetPlayerId);
        AssassinationDrafts.Draft draft = assassinationDrafts.prepare(target.id());
        GameState result = state(userId, gameId, draft);
        // The game-row lock serializes selections. Publish the memory change before the WS invalidation,
        // only after commit; a failed/rolled-back transaction must not expose an uncommitted target.
        assassinationDrafts.commit(gameId, draft);
        events.publish(gameId, "ASSASSINATION_TARGET_CHANGED");
        return result;
    }

    private GamePlayerRow requireAssassinationTarget(Context c, long gameId, long targetPlayerId) {
        GameActionPolicy.requirePhase(c.game.phase(), Phase.ASSASSINATION);
        if (!"PLAYING".equals(c.game.status())) throw new BusinessException("INVALID_PHASE", "当前对局不能选择刺杀目标");
        if (c.player.role() != Role.ASSASSIN) throw new BusinessException("FORBIDDEN", "只有刺客可以选择刺杀目标");
        if (targetPlayerId == c.player.id()) throw new BusinessException("PARAM_ERROR", "不能刺杀自己");
        GamePlayerRow target = repository.gamePlayer(gameId, targetPlayerId)
                .orElseThrow(() -> new BusinessException("PARAM_ERROR", "目标玩家不在当前房间"));
        if (target.alignment() != Alignment.GOOD) throw new BusinessException("PARAM_ERROR", "只能选择正义阵营玩家作为刺杀目标");
        return target;
    }

    @Scheduled(fixedDelay = 60000)
    public void cleanupAssassinationDrafts() { assassinationDrafts.cleanup(); }

    @Transactional
    public GameState assassinate(long userId, long gameId, long targetPlayerId) {
        Context c = context(userId, gameId, true);
        GamePlayerRow target = requireAssassinationTarget(c, gameId, targetPlayerId);
        Winner winner = GameRulesEngine.assassinationWinner(target.role());
        boolean early = c.game.goodScore() < 3;
        String reason = target.role() == Role.MERLIN
                ? (early ? "EARLY_MERLIN_ASSASSINATED" : "MERLIN_ASSASSINATED")
                : (early ? "EARLY_ASSASSINATION_MISSED" : "ASSASSINATION_MISSED");
        repository.finish(gameId, winner, reason, target.id());
        assassinationDrafts.clear(gameId);
        events.publish(gameId, "GAME_FINISHED");
        return state(userId, gameId);
    }

    @Transactional
    public GameState surrenderMerlin(long userId, long gameId) {
        Context c = context(userId, gameId, true);
        GameActionPolicy.requireMerlinSurrender(c.player.role(), c.game.status(), c.game.phase());
        repository.finish(gameId, Winner.EVIL, "MERLIN_SURRENDERED", null);
        assassinationDrafts.clear(gameId);
        events.publish(gameId, "GAME_FINISHED");
        return state(userId, gameId);
    }

    @Transactional
    public RoomService.RoomView restart(long userId, long gameId) {
        Context c = context(userId, gameId, true);
        GameActionPolicy.requirePhase(c.game.phase(), Phase.FINISHED);
        if (c.game.ownerUserId() != userId) throw new BusinessException("FORBIDDEN", "只有房主可以再来一局");
        if (c.game.manualOpening()) return returnToLobby(userId, gameId);
        List<GamePlayerRow> oldPlayers = repository.players(gameId);
        long newGameId = repository.insertWaitingGame(c.game.code(), c.game.ownerUserId(), c.game.playerCount(), c.game.rules(),
                repository.roomRootId(gameId));
        for (GamePlayerRow old : oldPlayers) repository.insertGamePlayer(newGameId, old.userId(), old.nickname(), old.seatNo());
        repository.archiveGamePlayers(gameId);
        repository.deleteBotTestGame(gameId);
        assassinationDrafts.clear(gameId);
        events.publishReplacement(gameId, newGameId, "REMATCH_CREATED");
        return roomService.get(userId, newGameId);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public RoomService.RoomView returnToLobby(long userId, long gameId) {
        GameRow previous = roomService.requireRoom(gameId, true);
        if (previous.phase() != Phase.FINISHED)
            throw new BusinessException("INVALID_PHASE", "对局尚未结束");
        var existing = roomService.currentSuccessor(gameId, userId);
        if (existing.isPresent()) return roomService.get(userId, existing.get().id());
        if (!"FINISHED".equals(previous.status()))
            throw new BusinessException("NOT_FOUND", "房间已关闭");
        roomService.requirePlayer(gameId, userId);
        List<GamePlayerRow> members = repository.players(gameId);
        long next = repository.insertWaitingGame(previous.code(), previous.ownerUserId(), previous.playerCount(),
                previous.rules(), repository.roomRootId(gameId), true);
        for (GamePlayerRow member : members)
            repository.insertGamePlayer(next, member.userId(), member.nickname(), member.seatNo());
        repository.archiveGamePlayers(gameId);
        events.publishReplacement(gameId, next, "REMATCH_CREATED");
        return roomService.get(userId, next);
    }

    @Transactional
    public EndResult end(long userId, long gameId) {
        GameRow game = roomService.requireRoom(gameId, true);
        roomService.requireHost(userId, game);
        if ("FINISHED".equals(game.status())) return new EndResult(false);
        if (!"WAITING".equals(game.status()) && !"PLAYING".equals(game.status()))
            throw new BusinessException("INVALID_PHASE", "当前房间不能结束");
        if ("PLAYING".equals(game.status())) context(userId, gameId, true);
        assassinationDrafts.clear(gameId);
        roomService.closeActiveRoom(gameId);
        events.publish(gameId, "ROOM_CLOSED");
        return new EndResult(true);
    }

    @Transactional(readOnly = true)
    public GameState state(long userId, long gameId) {
        return state(userId, gameId, assassinationDrafts.get(gameId));
    }

    private GameState state(long userId, long gameId, AssassinationDrafts.Draft draft) {
        GameRow viewed = repository.game(gameId, false).orElseThrow(() -> new BusinessException("NOT_FOUND", "对局不存在"));
        if ("CLOSED".equals(viewed.status()) && viewed.phase() != Phase.FINISHED)
            throw new BusinessException("NOT_FOUND", "对局已关闭");
        GamePlayerRow viewer = viewed.phase() == Phase.FINISHED
                ? roomService.settlementMembership(gameId, userId).orElseGet(() -> roomService.requirePlayer(gameId, userId))
                : roomService.requirePlayer(gameId, userId);
        Context c = new Context(viewed, viewer);
        if (c.game.phase() == null) throw new BusinessException("INVALID_PHASE", "对局尚未开局");
        boolean participant = c.player.role() != null && c.player.seatNo() != null;
        List<GamePlayerRow> players = seatedMembers(gameId);
        GameRuleConfig config = GameRuleConfig.forPlayers(c.game.playerCount());
        GamePlayerRow leader = repository.gamePlayerById(c.game.leaderGamePlayerId()).orElseThrow();
        ProposalRow proposal = repository.currentProposal(gameId, c.game.missionNo(), c.game.proposalNo()).orElse(null);
        MissionRow mission = repository.currentMission(gameId, c.game.missionNo()).orElse(null);
        MissionRow latestMission = repository.latestCompletedMission(gameId).orElse(null);
        List<Long> team = proposal == null ? List.of() : proposal.teamPlayerIds();
        int voteCount = proposal == null ? 0 : repository.voteCount(proposal.id());
        List<VoteView> votes = c.game.rules().openVotes() && proposal != null && voteCount == c.game.playerCount() ? repository.votes(proposal.id()) : List.of();
        boolean hasVoted = participant && proposal != null && repository.hasVote(proposal.id(), c.player.id());
        boolean hasSubmittedMission = participant && mission != null && repository.hasAction(mission.id(), c.player.id());
        // Completion only: never select choices or encode submission order in live progress.
        List<Long> votedPlayerIds = c.game.phase() == Phase.TEAM_VOTING && proposal != null
                ? repository.votedPlayerIds(proposal.id()) : List.of();
        List<Long> missionSubmittedPlayerIds = c.game.phase() == Phase.MISSION_EXECUTING && mission != null
                ? repository.missionSubmittedPlayerIds(mission.id()) : List.of();
        ProposalRow latestResolved = repository.latestResolvedProposal(gameId).orElse(null);
        TeamVoteResult latestVoteResult = latestResolved == null ? null : new TeamVoteResult(latestResolved.missionNo(),
                latestResolved.proposalNo(), "APPROVED".equals(latestResolved.status()), latestResolved.approveCount(), latestResolved.rejectCount(), latestResolved.forced(),
                c.game.rules().openVotes() && !latestResolved.forced() ? repository.votes(latestResolved.id()) : List.of());
        List<PublicIdentity> identities = c.game.phase() == Phase.FINISHED ? repository.gamePlayerIdentities(gameId).stream()
                .map(gp -> new PublicIdentity(gp.id(), Objects.requireNonNull(gp.seatNo()), gp.nickname(), gp.avatarUrl(),
                        gp.role().name(), gp.role().label(), gp.alignment().name(), gp.isBot()))
                .sorted(Comparator.comparingInt(PublicIdentity::seatNo)).toList() : List.of();
        List<RevealedIdentity> revealedEvilIdentities = c.game.phase() == Phase.ASSASSINATION ? players.stream()
                .filter(p -> p.alignment() == Alignment.EVIL && p.role() != null && p.role().alignment() == Alignment.EVIL)
                .map(p -> new RevealedIdentity(p.id(), requireSeat(p), p.nickname(), p.role().name(), p.role().label()))
                .sorted(Comparator.comparingInt(RevealedIdentity::seatNo)).toList() : List.of();
        MissionResult result = latestMission == null ? null : new MissionResult(latestMission.missionNo(),
                latestMission.successCount(), latestMission.failCount(), latestMission.status());
        GamePlayerRow ladyHolder = c.game.ladyHolderGamePlayerId() == null ? null
                : repository.gamePlayerById(c.game.ladyHolderGamePlayerId()).orElse(null);
        int ladyUsedCount = config.ladyOfLake() ? repository.ladyActionCount(gameId) : 0;
        boolean isLadyHolder = participant && c.game.phase() == Phase.LADY_OF_LAKE && Objects.equals(c.game.ladyHolderGamePlayerId(), c.player.id());
        List<Long> ladyEligibleTargetIds = List.of();
        if (isLadyHolder) {
            Set<Long> previousHolders = repository.ladyHolderHistory(gameId);
            ladyEligibleTargetIds = repository.gamePlayers(gameId).stream().map(GamePlayerRow::id)
                    .filter(id -> id != c.player.id() && !previousHolders.contains(id)).toList();
        }
        AssassinationTarget target = c.game.phase() == Phase.ASSASSINATION && draft.playerId() != null
                ? players.stream().filter(p -> p.id() == draft.playerId() && p.alignment() == Alignment.GOOD)
                    .map(p -> new AssassinationTarget(p.id(), requireSeat(p), p.nickname())).findFirst().orElse(null)
                : null;
        List<Long> confirmed = c.game.phase() == Phase.ROLE_CONFIRM ? repository.confirmedPlayerIds(gameId) : List.of();
        int confirmedCount = c.game.phase() == Phase.ROLE_CONFIRM ? confirmed.size() : repository.confirmedCount(gameId);
        GamePlayerRow finalTarget = c.game.phase() == Phase.FINISHED && c.game.assassinationTargetGamePlayerId() != null
                ? repository.gamePlayerById(c.game.assassinationTargetGamePlayerId()).orElse(null) : null;
        return new GameState(gameId, gameId, c.game.phase().name(), c.game.missionNo(), c.game.proposalNo(), c.game.rejections(),
                c.game.goodScore(), c.game.evilScore(), leader.id(), requireSeat(leader), leader.nickname(),
                c.game.missionNo() <= 5 ? config.teamSize(c.game.missionNo()) : 0, c.game.rules().maxRejections(),
                c.game.rules().voteMode(), c.game.rules().leaderMode(),
                confirmedCount, confirmed, c.game.playerCount(), team, voteCount, votes, votedPlayerIds,
                missionSubmittedPlayerIds, hasVoted, hasSubmittedMission,
                participant && team.contains(c.player.id()), latestVoteResult, participant && c.player.alignment() == Alignment.EVIL,
                participant && c.player.role() == Role.ASSASSIN, result, config.ladyOfLake(), c.game.ladyHolderGamePlayerId(),
                ladyHolder == null ? null : requireSeat(ladyHolder), ladyHolder == null ? null : ladyHolder.nickname(),
                isLadyHolder, ladyUsedCount, ladyEligibleTargetIds,
                c.game.winner() == null ? null : c.game.winner().name(), identities, c.game.finishReason(), finalTarget == null ? null : finalTarget.nickname(),
                finalTarget == null ? null : finalTarget.seatNo(),
                revealedEvilIdentities, c.game.phase() == Phase.ASSASSINATION && c.game.goodScore() < 3,
                target, draft.revision(), c.game.phase() == Phase.TEAM_BUILDING ? currentTeamDraft(c.game) : null,
                c.game.manualOpening());
    }

    private Context context(long userId, long gameId, boolean lock) {
        Context context = memberContext(userId, gameId, lock);
        if (context.player.role() == null || context.player.seatNo() == null)
            throw new BusinessException("FORBIDDEN", "只有本局正式玩家可以操作");
        return context;
    }

    private Context memberContext(long userId, long gameId, boolean lock) {
        GameRow game = repository.game(gameId, lock).orElseThrow(() -> new BusinessException("NOT_FOUND", "对局不存在"));
        if ("CLOSED".equals(game.status())) throw new BusinessException("NOT_FOUND", "对局已关闭");
        return new Context(game, roomService.requirePlayer(game.id(), userId));
    }
    private ProposalRow currentProposal(GameRow game) {
        return repository.currentProposal(game.id(), game.missionNo(), game.proposalNo())
                .orElseThrow(() -> new BusinessException("任务提案不存在"));
    }
    private MissionRow currentMission(GameRow game) {
        return repository.currentMission(game.id(), game.missionNo()).orElseThrow(() -> new BusinessException("任务不存在"));
    }
    private long nextLeader(GameRow game) {
        if ("RANDOM".equals(game.rules().leaderMode())) {
            List<Long> order = game.leaderOrder();
            int index = order.indexOf(game.leaderGamePlayerId());
            if (index < 0) throw new IllegalStateException("随机队长顺序缺少当前队长");
            return order.get((index + 1) % order.size());
        }
        List<GamePlayerRow> players = seatedMembers(game.id());
        GamePlayerRow leader = repository.gamePlayerById(game.leaderGamePlayerId()).orElseThrow();
        int nextSeat = GameRulesEngine.nextSeat(requireSeat(leader), game.playerCount());
        return players.stream().filter(p -> Objects.equals(p.seatNo(), nextSeat)).findFirst()
                .orElseThrow(() -> new IllegalStateException("正式游戏座位不完整")).id();
    }

    private List<GamePlayerRow> seatedMembers(long gameId) {
        return repository.players(gameId).stream().filter(p -> p.seatNo() != null).toList();
    }

    private void requireCompleteSeating(List<GamePlayerRow> players, int maxPlayers) {
        Set<Integer> seats = players.stream().map(GamePlayerRow::seatNo).filter(Objects::nonNull).collect(Collectors.toSet());
        boolean complete = seats.size() == maxPlayers
                && seats.containsAll(java.util.stream.IntStream.rangeClosed(1, maxPlayers).boxed().toList());
        if (!complete) throw new BusinessException("SEATS_INCOMPLETE", "所有玩家入座后才能开始游戏");
    }

    private int requireSeat(GamePlayerRow player) {
        if (player.seatNo() == null) throw new IllegalStateException("正式游戏玩家缺少座位");
        return player.seatNo();
    }

    private record Context(GameRow game, GamePlayerRow player) {}
    public record EndResult(boolean closed) {}
    public record MyRoleView(String roleCode, String roleName, String alignmentCode, String alignmentName,
                             boolean confirmed, String instruction, List<RoleVisibilityService.VisiblePlayer> visiblePlayers) {}
    public record MissionResult(int missionNo, Integer successCount, Integer failCount, String status) {}
    public record TeamVoteResult(int missionNo, int proposalNo, boolean approved, int approveCount, int rejectCount, boolean forced, List<VoteView> votes) {}
    public record PublicIdentity(long playerId, int seatNo, String nickname, String avatarUrl,
                                 String roleCode, String roleName, String alignment, boolean isBot) {}
    public record RevealedIdentity(long playerId, int seatNo, String nickname, String roleCode, String roleName) {}
    public record LadyInspectionResult(long targetPlayerId, int targetSeatNo, String targetNickname, String alignment) {}
    public record AssassinationTarget(long playerId, int seatNo, String nickname) {}
    public record GameState(long gameId, long roomId, String phase, int missionNo, int proposalNo,
                            int consecutiveRejections, int goodScore, int evilScore, long leaderPlayerId,
                            int leaderSeatNo, String leaderNickname, int requiredTeamSize, int maxRejections, String voteMode, String leaderMode,
                            int confirmedCount, List<Long> confirmedPlayerIds, int playerCount, List<Long> selectedPlayerIds, int voteCount,
                            List<VoteView> votes, List<Long> votedPlayerIds, List<Long> missionSubmittedPlayerIds,
                            boolean hasVoted, boolean hasSubmittedMission, boolean onMission,
                            TeamVoteResult latestVoteResult, boolean evil, boolean assassin,
                            MissionResult latestMissionResult, boolean ladyEnabled, Long ladyHolderPlayerId,
                            Integer ladyHolderSeatNo, String ladyHolderNickname, boolean ladyHolder,
                            int ladyUsedCount, List<Long> ladyEligibleTargetIds, String winner, List<PublicIdentity> identities,
                            String finishReason, String finalTargetName, Integer finalTargetSeatNo, List<RevealedIdentity> revealedEvilIdentities, boolean assassinationEarly,
                            AssassinationTarget assassinationTarget, long assassinationTargetRevision, TeamDraft teamDraft, boolean manualOpening) {}
    public record TeamDraftRequest(List<Long> playerIds, int missionNo, int proposalNo, long leaderPlayerId, long expectedRevision) {}
    public record TeamRequest(List<Long> playerIds, Integer missionNo, Integer proposalNo, Long leaderPlayerId, Long expectedDraftRevision) {
        public TeamRequest(List<Long> playerIds) { this(playerIds, null, null, null, null); }
        public boolean hasDraftContext() { return missionNo != null || proposalNo != null || leaderPlayerId != null || expectedDraftRevision != null; }
    }
    public record VoteRequest(VoteChoice choice) {}
    public record MissionRequest(MissionChoice choice) {}
    public record LadyInspectionRequest(long targetPlayerId) {}
    public record AssassinateRequest(long targetPlayerId) {}
}
