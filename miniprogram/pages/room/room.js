const api = require('../../services/avalon');
const auth = require('../../services/auth');
const socket = require('../../utils/socket');
const invite = require('../../utils/invite');
const ui = require('../../utils/presentation');
const { readNavigationMetrics } = require('../../utils/guest-navigation');
const { groups, readRoomRules, ruleLabels, ruleSummary } = require('../../utils/room-rules');
const round = require('../../utils/round-room');
const deduction = require('../../utils/role-guesses');
const notes = require('../../utils/game-notes');
const teamDraft = require('../../utils/team-draft');
const { roleCard, settledRoleCard, CARDS } = require('../../utils/cards');
const { normalizeResult, storageKey } = require('../../utils/mission-result');
const PHASES = {
  ROLE_CONFIRM: '身份揭晓',
  TEAM_BUILDING: '队长选人',
  TEAM_VOTING: '组队投票',
  MISSION_EXECUTING: '秘密任务',
  LADY_OF_LAKE: '湖中仙女',
  ASSASSINATION: '刺杀梅林',
  FINISHED: '游戏结束',
};
const roomConfirmation = require('../../utils/room-confirmation');
const resultTransition = require('../../utils/round-result-transition');

Page({
  ...roomConfirmation,
  ...resultTransition,
  data: {
    roomConfirmation: null,
    roomId: null,
    room: null,
    game: null,
    role: null,
    rule: null,
    displayPlayers: [],
    selectedIds: [],
    teamDraftSupported: false,
    teamNominated: false,
    nominatedPlayerIds: [],
    teamSyncPending: false,
    teamSyncError: '',
    targetName: '',
    draftKey: '',
    assassinationTarget: null,
    assassinationText: '等待刺客刺杀',
    ladyTarget: null,
    ladyResult: null,
    ladyResultGameId: null,
    missionResultOpen: false,
    voteResult: null,
    queuedVoteResults: [],
    queuedMissionResults: [],
    roundScene: null,
    sceneResult: '',
    resultVisible: false,
    historyOpen: false,
    missionResult: null,
    missionResultKey: '',
    acknowledgedMissionResultKey: '',
    isLeader: false,
    canEarlyAssassination: false,
    canMerlinSurrender: false,
    phaseTitle: '',
    lobbyRows: [],
    lobbyRuleLabels: [],
    lobbySeated: 0,
    spectator: false,
    spectatorNavTop: 56,
    spectatorNavWidth: 268,
    ruleGroups: groups,
    ruleEditor: null,
    ruleSaving: false,
    ruleSaveError: '',
    rulesWarning: '',
    lobbyRoleText: '',
    busy: false,
    lobbyMutation: '',
    canManageBots: false,
    showAddBot: false,
    copiedRoomCode: '',
    error: '',
    timeline: { missions: [], proposals: [] },
    entries: [],
    ladyHistory: null,
    lobbyPhase: true,
    rolesDealt: false,
    canStartConfirmed: false,
    startSubmitting: false,
    canLeaveLobby: true,
    viewingIdentity: false,
    revisitIdentity: false,
    finished: null,
    finishedIdentities: [],
    finishedGroups: [],
    publicRoleCard: null,
    missionDetail: null,
    board: false,
    roleOverlay: false,
    moreMenuOpen: false,
    notesLease: 0,
    notesEndedGameId: null,
    notesProposal: null,
    identityRevealedGameId: null,
    roleCardFront: '',
    roleCardBack: CARDS.back.ROLE,
    personalGuesses: {},
    roleGuessSheet: null,
    canGuessRoles: false,
  },
  onLoad(options) {
    const rulesWarning = {
      missing: '服务器未返回房间配置',
      mismatch: '服务器保存的配置与选择不一致',
    }[options.rulesWarning] || '';
    this.setData({ roomId: Number(options.roomId), rulesWarning });
    this.onResize();
    if (typeof wx.showShareMenu === 'function') wx.showShareMenu({ menus: ['shareAppMessage'] });
  },
  onResize() {
    const { navTop, navWidth } = readNavigationMetrics();
    this.setData({ spectatorNavTop: navTop, spectatorNavWidth: navWidth });
  },
  onShareAppMessage() {
    const { room } = this.data;
    const code = room && invite.validRoomCode(room.roomCode);
    if (room && ['WAITING', 'PLAYING', 'FINISHED'].includes(room.status) && code && room.roomRootId)
      return { title: `邀请你加入圆桌秘境 · ${room.maxPlayers} 人局`, path: invite.joinPath(code, room.roomRootId), imageUrl: '/assets/ui-v3-round2/share-cover.png' };
    return { title: '圆桌秘境 · 阿瓦隆', path: '/pages/index/index', imageUrl: '/assets/ui-v3-round2/share-cover.png' };
  },
  onShow() {
    if (!auth.requireSession()) return;
    this.active = true;
    if (this.poller) return this.refreshFromEvent();
    const visibility = {};
    this.visibility = visibility;
    this.refreshAfterMutation().then(() => {
      if (this.active && this.visibility === visibility)
        this.stopSocket = socket.connect(event => this.handleRoomEvent(event));
    });
    this.poller = setInterval(() => this.refresh(), 5000);
  },
  onHide() {
    this.stop({ preserveSpectatorResult: true });
    this.dismissRoomConfirmation();
  },
  onUnload() {
    this.stop();
    this.dismissRoomConfirmation();
  },
  stop({ preserveSpectatorResult = false } = {}) {
    this.active = false;
    this.stateEpoch = (this.stateEpoch || 0) + 1;
    this.pauseRoundResult();
    this.closeNotes();
    if (!preserveSpectatorResult || !this.data.sceneResult) this.resetSpectatorResults();
    this.closeTeamSync();
    this.setData({ roleGuessSheet: null, moreMenuOpen: false, historyOpen: false, ruleEditor: null, ruleSaveError: '' });
    if (this.stopSocket) this.stopSocket();
    clearInterval(this.poller);
    this.poller = null;
  },
  handleRoomEvent(event) {
    if (!this.active) return;
    if (event.roomId === this.data.roomId && ['ROOM_CLOSED', 'MEMBER_REMOVED'].includes(event.type)) {
      this.exitClosedRoom(event.type === 'MEMBER_REMOVED' ? '你已被移出房间' : '房间已关闭');
      return;
    }
    if (event.roomId === this.data.roomId && event.type === 'GAME_FINISHED') {
      this.endNotes(event.roomId);
      this.dismissRoomConfirmation();
    }
    if (event.type === 'CONNECTED' && event.roomId === this.data.roomId && this.data.spectator) {
      if (this.spectatorSocketConnected && !this.data.sceneResult) this.resetSpectatorResults();
      this.spectatorSocketConnected = true;
    }
    if (event.type === 'TEAM_DRAFT_UPDATED' && event.roomId === this.data.roomId && this.applyTeamDraft(event.teamDraft)) return;
    if (this.data.room?.status === 'FINISHED') {
      if (event.roomId === this.data.roomId || ['ROLE_DEALT', 'GAME_STARTED', 'ROOM_CLOSED', 'CONNECTED'].includes(event.type))
        this.refreshFromEvent();
      return;
    }
    const replacesRoom = event.type === 'OPENING_CANCELLED' &&
      event.previousRoomId === this.data.roomId && event.roomId > this.data.roomId;
    if (replacesRoom) {
      this.discardNotes();
      this.stateEpoch = (this.stateEpoch || 0) + 1;
      this.resetRoundResult();
      this.dismissRoomConfirmation();
      this.setData({ roomId: event.roomId, moreMenuOpen: false, resultVisible: false });
    } else if (event.roomId !== this.data.roomId) return;
    this.refreshFromEvent();
  },
  refreshFromEvent() {
    if (!this.refreshing) return this.refresh();
    if (this.eventRefreshPending) return;
    this.eventRefreshPending = true;
    this.refreshing.finally(() => {
      this.eventRefreshPending = false;
      if (this.active) this.refresh();
    });
  },
  exitClosedRoom(message = '房间已关闭') {
    if (!this.active) return;
    this.discardNotes();
    this.dismissRoomConfirmation();
    this.stop();
    this.resetRoundResult();
    wx.showToast({ title: message, icon: 'none' });
    wx.reLaunch({ url: '/pages/index/index' });
  },
  onPullDownRefresh() {
    this.refresh().finally(() => wx.stopPullDownRefresh());
  },
  refresh() {
    if (this.refreshing) return this.refreshing;
    const epoch = this.stateEpoch || 0;
    this.refreshing = this.fetchState()
      .catch((error) => {
        if (!this.active || epoch !== (this.stateEpoch || 0)) return;
        this.setData({ error: '同步失败，点击重试' });
        if (error.code === 'FORBIDDEN' || error.code === 'NOT_FOUND') this.exitClosedRoom();
      })
      .finally(() => {
        this.refreshing = null;
      });
    return this.refreshing;
  },
  async refreshAfterMutation() {
    // Wait for the old single-flight request to settle, then fetch again after the POST completed.
    // A socket callback may already have started that fresh request; sharing it is safe.
    const pending = this.refreshing;
    if (pending) { try { await pending; } catch (_) { /* Still request authoritative post-mutation data. */ } }
    return this.refresh();
  },
  async fetchState() {
    const requestedRoomId = this.data.roomId;
    const epoch = this.stateEpoch || 0;
    const currentRead = () => this.active && requestedRoomId === this.data.roomId && epoch === (this.stateEpoch || 0);
    let room;
    if (this.data.room?.status === 'FINISHED') {
      const effective = await api.currentRoom();
      if (!currentRead()) return;
      if (!effective || effective.roomRootId !== this.data.room.roomRootId) {
        this.exitClosedRoom();
        return;
      }
      if (effective.roomId !== requestedRoomId && effective.status === 'PLAYING') room = effective;
    }
    try {
      room ||= await api.room(requestedRoomId, false);
    } catch (error) {
      if (!currentRead()) return;
      if (error.code !== 'NOT_FOUND' && error.code !== 'FORBIDDEN') throw error;
      // Look up membership if the old room closed or its members were moved to a replacement.
      room = await api.currentRoom();
      if (!currentRead()) return;
      if (!room || (this.data.room && room.roomRootId !== this.data.room.roomRootId)) {
        this.exitClosedRoom(error.code === 'FORBIDDEN' ? '你已离开房间' : '房间已关闭');
        return;
      }
    }
    if (!currentRead()) return;
    if (room.status === 'CLOSED') {
      this.exitClosedRoom();
      return;
    }
    notes.reconcileRoom(room);
    const changed =
      room.currentGameId !== (this.data.game && this.data.game.gameId);
    if (changed) {
      this.discardNotes();
      if (this.data.game && this.data.room) this.clearPrivateGuesses(this.data.game.gameId, this.data.room.myPlayerId);
      this.resetSpectatorResults();
      this.resetRoundResult();
      this.dismissRoomConfirmation();
      this.closeTeamSync();
      this.setData({
        moreMenuOpen: false,
        game: null,
        role: null,
        selectedIds: [],
        assassinationTarget: null,
        ladyTarget: null,
        ladyResult: null,
        ladyResultGameId: null,
        missionResultOpen: false,
        voteResult: null,
        queuedVoteResults: [],
        queuedMissionResults: [],
        roundScene: null,
        sceneResult: '',
        resultVisible: false,
        historyOpen: false,
        missionResult: null,
        missionResultKey: '',
        acknowledgedMissionResultKey: '',
        finished: null,
        finishedIdentities: [],
        finishedGroups: [],
        publicRoleCard: null,
        missionDetail: null,
        entries: [],
        ladyHistory: null,
        viewingIdentity: false,
        revisitIdentity: false,
        rolesDealt: false,
        startSubmitting: false,
        canStartConfirmed: false,
        timeline: { missions: [], proposals: [] },
        draftKey: '',
        roleOverlay: false,
        identityRevealedGameId: null,
        roleCardFront: '',
        personalGuesses: {},
        roleGuessSheet: null,
        canGuessRoles: false,
      });
    }
    const spectator = room.memberMode === 'SPECTATOR';
    const canManageBots = this.mayManageBots(room);
    this.setData({
      spectator,
      canLeaveLobby: room.canLeaveLobby ?? (!room.host || room.players.some(player => !player.me && !player.isBot)),
      canManageBots,
      showAddBot: canManageBots && room.seatedPlayers < room.maxPlayers && room.currentPlayers < room.maxRoomMembers,
      moreMenuOpen: !spectator && this.data.moreMenuOpen && room.roomId === this.data.roomId && room.status === this.data.room?.status,
      room,
      roomId: room.roomId,
      roomRulesText: ruleSummary(room),
      lobbyRuleLabels: ruleLabels(readRoomRules(room)),
      ...(room.status !== 'WAITING' || !room.host ? { ruleEditor: null } : {}),
      rule: ui.rules(room.maxPlayers),
      error: '',
    });
    if (!room.currentGameId) {
      this.setData({ phaseTitle: '等待大厅', lobbyPhase: true, rolesDealt: false, viewingIdentity: false, canStartConfirmed: false });
      this.decoratePlayers();
      return;
    }
    const gameId = room.currentGameId;
    const game = await api.game(gameId);
    const snapshotOpen = () => this.active && room.roomId === this.data.roomId && epoch === (this.stateEpoch || 0);
    if (!snapshotOpen() || this.olderGameState(this.data.game, game)) return;
    if (game.phase === 'FINISHED') this.endNotes(game.gameId);
    if (!spectator && ['ASSASSINATION', 'FINISHED'].includes(game.phase) && this.data.game?.phase !== game.phase) {
      this.closeRoomMore();
      this.clearPrivateGuesses(game.gameId, room.myPlayerId);
      this.decoratePlayers();
    }
    const rolesDealt = game.phase === 'ROLE_CONFIRM';
    const opensIdentity = rolesDealt && !spectator && (this.data.viewingIdentity || this.autoViewIdentity === gameId);
    const [rawTimeline, fetchedRole] = await Promise.all([
      api.timeline(gameId),
      spectator || game.phase === 'FINISHED' || (rolesDealt && !opensIdentity) ? null : api.myRole(gameId),
    ]);
    if (!snapshotOpen()) return;
    const viewingIdentity = rolesDealt && !spectator && (this.data.viewingIdentity || this.autoViewIdentity === gameId);
    const role = rolesDealt && !viewingIdentity ? null : fetchedRole;
    if (viewingIdentity && !opensIdentity) this.refreshFromEvent();
    if (this.autoViewIdentity === gameId) this.autoViewIdentity = null;
    const timeline = round.publicTimeline(rawTimeline, round.isDarkVote(room, game));
    const ladyHistory = round.ladyHistory(game, timeline, room.myPlayerId);
    if (ladyHistory?.unsynced) {
      const key = `${game.gameId}:${game.ladyUsedCount}:${game.ladyHolderSeatNo}`;
      if (this.ladySyncKey !== key) {
        this.ladySyncKey = key;
        this.refreshFromEvent();
      }
    } else this.ladySyncKey = null;
    this.setData({
      ...this.gameStateUpdate(game, timeline),
      timeline,
      ...this.spectatorResultUpdate(game, timeline),
      roleCardFront: role ? roleCard(role.roleCode, room.mySeatNo, room.maxPlayers) : '',
      role: role ? {
        ...role,
        initial: role.roleCode.charAt(0),
        visiblePlayers: role.visiblePlayers.map((p) => ({
          ...ui.privateVisiblePlayer(p, role.roleCode),
          initial: ui.initial(p.nickname),
        })),
      } : null,
      entries: ui.liveLogs(timeline, room.players),
      ladyHistory,
      rolesDealt,
      viewingIdentity,
      lobbyPhase: rolesDealt && !viewingIdentity,
      phaseTitle: rolesDealt && !viewingIdentity ? '等待大厅' : PHASES[game.phase],
      canStartConfirmed: rolesDealt && game.manualOpening && room.host && room.mySeatNo != null &&
        game.confirmedCount === game.playerCount,
    });
    this.decoratePlayers();
  },
  gameStateUpdate(game, timeline) {
    const finished = game.phase === 'FINISHED';
    const surrendered = finished && game.finishReason === 'MERLIN_SURRENDERED';
    if (finished) {
      this.endNotes(game.gameId);
      this.dismissRoomConfirmation();
    }
    game = round.mergeActionProgress(this.data.game, game);
    if ((!this.data.spectator && game.phase === 'ASSASSINATION') || game.phase === 'FINISHED')
      this.clearPrivateGuesses(game.gameId, this.data.room && this.data.room.myPlayerId);
    const team = this.adoptTeamDraft(game);
    const current = this.data.game;
    if (current && current.gameId === game.gameId && current.phase === 'ASSASSINATION' &&
        game.phase === 'ASSASSINATION' && current.assassinationTarget && game.assassinationTarget &&
        current.assassinationTargetRevision > game.assassinationTargetRevision)
      game = { ...game, assassinationTarget: current.assassinationTarget,
        assassinationTargetRevision: current.assassinationTargetRevision };
    const key = `${game.gameId}-${game.missionNo}-${game.proposalNo}-${game.phase}-${game.leaderPlayerId}`;
    const newPhase = key !== this.data.draftKey;
    const dark = round.isDarkVote(this.data.room, game);
    const result = round.voteResult(game.latestVoteResult, dark);
    const ownVotes = this.data.spectator ? {} : this.playerVoteUpdate(game, current, result);
    if (dark) game = { ...game, votes: [], latestVoteResult: result };
    const selecting = ['TEAM_BUILDING', 'ASSASSINATION', 'LADY_OF_LAKE'].includes(game.phase);
    const target = ui.assassinationTarget(game);
    return {
      moreMenuOpen: newPhase ? false : this.data.moreMenuOpen,
      ...(finished ? { finished: ui.settlement(game, timeline), ladyResult: null } : {}),
      ...ownVotes,
      game: team.teamDraftSupported ? { ...game, teamDraft: this.teamSync.draft } : game, draftKey: key,
      ...team,
      selectedIds: game.phase === 'ASSASSINATION' ? (target ? [target.playerId] : [])
        : game.phase === 'TEAM_BUILDING' && team.teamDraftSupported ? team.selectedIds
          : selecting ? (newPhase ? [] : this.data.selectedIds) : game.selectedPlayerIds || [],
      phaseTitle: PHASES[game.phase],
      isLeader: game.leaderPlayerId === this.data.room.myPlayerId,
      assassinationTarget: target ? target.playerId : null,
      assassinationText: ui.assassinationText(game),
      ladyTarget: newPhase ? null : this.data.ladyTarget,
      finishedIdentities: game.phase === 'FINISHED' ? ui.finishedIdentities(game.identities) : [],
      finishedGroups: game.phase === 'FINISHED' ? ui.finishedGroups(game.identities, game.winner) : [],
      missionDetail: ['ROLE_CONFIRM', 'FINISHED'].includes(game.phase) ? null : this.data.missionDetail,
      ...(newPhase && game.phase === 'ASSASSINATION'
        ? { roleOverlay: false, missionDetail: null } : {}),
      // Keep the existing result reveal authoritative and atomic with the advanced server phase.
      ...(surrendered ? { missionResult: null, missionResultOpen: false, missionResultKey: '', queuedMissionResults: [] }
        : this.data.spectator ? {} : this.missionResultUpdate(game)),
      ...(!this.data.spectator && ['ASSASSINATION', 'FINISHED', 'ROLE_CONFIRM'].includes(game.phase)
        ? { personalGuesses: {}, roleGuessSheet: null, canGuessRoles: false } : {}),
    };
  },
  closeTeamSync() {
    if (this.teamSync) this.teamSync.close();
    this.teamSync = null;
  },
  teamSyncUpdate(status) {
    return { teamDraftSupported: true, teamNominated: status.draft.nominated,
      nominatedPlayerIds: status.draft.nominatedPlayerIds, selectedIds: status.selectedIds,
      teamSyncPending: status.pending, teamSyncError: status.error ? '选人同步失败，点击重试' : '' };
  },
  adoptTeamDraft(game) {
    const draft = teamDraft.normalize(game.teamDraft, game);
    if (!draft) {
      this.closeTeamSync();
      return { teamDraftSupported: false, teamNominated: false, nominatedPlayerIds: [], teamSyncPending: false, teamSyncError: '' };
    }
    if (!this.teamSync || teamDraft.scope(this.teamSync.draft) !== teamDraft.scope(draft)) {
      this.closeTeamSync();
      const scope = teamDraft.scope(draft);
      this.teamSync = new teamDraft.DraftSync(draft, request => api.updateTeamDraft(draft.gameId, request), status => {
        const current = this.data.game;
        if (this.active === false || !current || current.phase !== 'TEAM_BUILDING' || teamDraft.scope(current) !== scope) return;
        this.setData({ ...this.teamSyncUpdate(status), game: { ...current, teamDraft: status.draft } });
        this.decoratePlayers();
      }, game.requiredTeamSize);
    } else this.teamSync.accept(draft, false);
    return this.teamSyncUpdate(this.teamSync.status());
  },
  applyTeamDraft(value) {
    const game = this.data.game, draft = game && teamDraft.normalize(value, game);
    if (!draft) return false;
    if (!this.teamSync) this.adoptTeamDraft({ ...game, teamDraft: draft });
    this.teamSync.accept(draft);
    return true;
  },
  async retryTeamDraft() {
    const sync = this.teamSync, game = this.data.game;
    if (!sync || !this.data.isLeader || this.data.busy || game.phase !== 'TEAM_BUILDING') return;
    try {
      const result = await api.game(game.gameId);
      if (this.active === false || sync !== this.teamSync) return;
      const draft = teamDraft.normalize(result.teamDraft, game);
      if (!draft) { await this.refreshAfterMutation(); return; }
      sync.retry(draft);
      await sync.flush();
    } catch (_) { /* Keep the explicit retry state until authority is restored. */ }
  },
  applyGameMutationResult(result, context) {
    const current = this.data.game;
    if (this.active === false || !current || this.data.roomId !== context.roomId ||
        current.gameId !== context.gameId || !result || result.gameId !== context.gameId || !PHASES[result.phase]) return false;
    // Invalidate every GET that began before this confirmed POST response, including late errors.
    this.stateEpoch = (this.stateEpoch || 0) + 1;
    // A bot may have advanced the game while the POST response travelled back.
    if (this.olderGameState(current, result)) return false;
    this.setData(this.gameStateUpdate(result));
    this.decoratePlayers();
    return true;
  },
  olderGameState(current, result) {
    if (!current || current.gameId !== result.gameId) return false;
    const phases = Object.keys(PHASES);
    return current.phase === 'FINISHED' && result.phase !== 'FINISHED' ||
      current.phase === 'ASSASSINATION' && !['ASSASSINATION', 'FINISHED'].includes(result.phase) ||
      result.phase !== 'FINISHED' && (result.missionNo < current.missionNo ||
        result.missionNo === current.missionNo && (result.proposalNo < current.proposalNo ||
          result.proposalNo === current.proposalNo && phases.indexOf(result.phase) < phases.indexOf(current.phase)));
  },
  async runGameMutation(task, { waitForCurrent = false } = {}) {
    if (this.data.busy || this.data.sceneResult || this.data.moreMenuOpen || !this.data.game) return;
    const context = { roomId: this.data.roomId, gameId: this.data.game.gameId };
    this.setData({ busy: true });
    try {
      if (waitForCurrent) await this.refreshing;
      if (this.active === false || this.data.sceneResult || this.data.game?.gameId !== context.gameId) return;
      const result = await task();
      if (this.active === false) return;
      this.applyGameMutationResult(result, context);
      await this.refreshAfterMutation();
    } catch (_) {
      /* No completion tick before server success. The request helper reports errors. */
    } finally {
      this.setData({ busy: false });
    }
  },
  resetSpectatorResults() {
    this.spectatorResultCursor = null;
    if (!this.data.spectator) return;
    this.resetRoundResult();
    this.setData({ voteResult: null, queuedVoteResults: [], missionResult: null, missionResultOpen: false,
      missionResultKey: '', queuedMissionResults: [], sceneResult: '', resultVisible: false });
  },
  playerVoteUpdate(game, current, result) {
    if (game.finishReason === 'MERLIN_SURRENDERED') return { voteResult: null, queuedVoteResults: [] };
    const finished = game.phase === 'FINISHED';
    const votes = [this.data.voteResult, ...(this.data.queuedVoteResults || [])]
      .filter(vote => vote && (!finished || !vote.forced));
    const last = votes.at(-1);
    if (result && (!finished || !result.forced) &&
        (last ? round.voteIndex(result) > round.voteIndex(last) : this.unseenVote(game, current, result))) votes.push(result);
    const [voteResult, ...queuedVoteResults] = votes;
    return { voteResult: voteResult || null, queuedVoteResults,
      ...(voteResult && voteResult !== this.data.voteResult
        ? { moreMenuOpen: false, historyOpen: false, roleOverlay: false, missionDetail: null, roleGuessSheet: null } : {}) };
  },
  spectatorResultUpdate(game, timeline) {
    if (!this.data.spectator) return {};
    if (game.finishReason === 'MERLIN_SURRENDERED') return { voteResult: null, queuedVoteResults: [] };
    const dark = round.isDarkVote(this.data.room, game);
    const votes = (timeline.proposals || []).filter(p => ['APPROVED', 'REJECTED'].includes(p.status))
      .map(p => round.voteResult({ ...p, approved: p.status === 'APPROVED' }, dark)).filter(Boolean)
      .sort((a, b) => round.voteIndex(a) - round.voteIndex(b));
    const missions = (timeline.missions || []).map(p => normalizeResult(p.mission || p)).filter(Boolean)
      .sort((a, b) => a.missionNo - b.missionNo);
    const previous = this.spectatorResultCursor?.gameId === game.gameId ? this.spectatorResultCursor : null;
    const voteFloor = Math.max(votes.length ? round.voteIndex(votes.at(-1)) : 0,
      game.latestVoteResult ? round.voteIndex(game.latestVoteResult) : 0);
    const missionFloor = Math.max(missions.at(-1)?.missionNo || 0, game.latestMissionResult?.missionNo || 0);
    this.spectatorResultCursor = { gameId: game.gameId,
      vote: previous ? Math.max(previous.vote, votes.length ? round.voteIndex(votes.at(-1)) : 0) : voteFloor,
      mission: previous ? Math.max(previous.mission, missions.at(-1)?.missionNo || 0) : missionFloor };
    if (!previous) return {};
    const pendingVotes = votes.filter(v => round.voteIndex(v) > previous.vote);
    const pendingMissions = missions.filter(m => m.missionNo > previous.mission);
    if (!pendingVotes.length && !pendingMissions.length && game.phase !== 'FINISHED') return {};
    const [vote, ...queuedVoteResults] = [this.data.voteResult, ...this.data.queuedVoteResults, ...pendingVotes]
      .filter(vote => vote && (game.phase !== 'FINISHED' || !vote.forced));
    const [mission, ...queuedMissionResults] = [this.data.missionResultOpen && this.data.missionResult,
      ...this.data.queuedMissionResults, ...pendingMissions].filter(Boolean);
    return { voteResult: vote || null, queuedVoteResults, missionResult: mission || null, queuedMissionResults,
      missionResultOpen: !!mission, missionResultKey: mission ? game.gameId + '-' + mission.missionNo : '',
      historyOpen: false, missionDetail: null, roleGuessSheet: null };
  },
  spectatorMissionReady(e) {
    if (!this.data.spectator || e.detail.resultKey !== this.data.missionResultKey || this.data.sceneResult !== 'mission') return;
    this.spectatorMissionShownKey = e.detail.resultKey;
    this.scheduleSpectatorClose('mission');
  },
  closeSpectatorResult(kind) {
    if (!this.data.spectator || !this.data.resultVisible || kind !== this.data.sceneResult) return;
    this.pauseRoundResult();
    if (this.data.sceneResult === 'vote') {
      const [voteResult, ...queuedVoteResults] = this.data.queuedVoteResults;
      this.setData({ voteResult: voteResult || null, queuedVoteResults });
    } else {
      const [missionResult, ...queuedMissionResults] = this.data.queuedMissionResults;
      this.setData({ missionResult: missionResult || null, missionResultOpen: !!missionResult,
        missionResultKey: missionResult ? this.data.game.gameId + '-' + missionResult.missionNo : '', queuedMissionResults });
    }
    this.updateRoundScene();
  },
  missionResultUpdate(game) {
    const result = normalizeResult(game.latestMissionResult);
    if (!result) return {};
    const key = `${game.gameId}-${result.missionNo}`;
    let stored = 0;
    try {
      if (typeof wx.getStorageSync === 'function') stored = wx.getStorageSync(storageKey(game.gameId));
    } catch (_) { /* Storage failure must never stop synchronization. */ }
    const memory = (this.missionResultAcks || {})[game.gameId] || 0;
    const acknowledged = Math.max(Number.isInteger(stored) && stored >= 0 && stored <= 5 ? stored : 0, memory);
    if (result.missionNo <= acknowledged)
      return { acknowledgedMissionResultKey: `${game.gameId}-${acknowledged}` };
    // Keep the current reveal stable while retaining newer results already observed.
    if (this.data.missionResultOpen) {
      const queued = this.data.queuedMissionResults || [];
      const latest = queued.at(-1) || this.data.missionResult;
      return result.missionNo > latest.missionNo ? { queuedMissionResults: [...queued, result] } : {};
    }
    return {
      moreMenuOpen: false, historyOpen: false, roleOverlay: false, missionDetail: null, roleGuessSheet: null,
      missionResultOpen: true, missionResult: result, missionResultKey: key,
      acknowledgedMissionResultKey: acknowledged ? `${game.gameId}-${acknowledged}` : '',
    };
  },
  confirmMissionResult(e) {
    if (this.data.spectator) {
      if (e?.detail?.resultKey === this.data.missionResultKey && this.spectatorMissionShownKey === this.data.missionResultKey)
        this.closeSpectatorResult('mission');
      return;
    }
    const { game, missionResult, missionResultOpen, missionResultKey } = this.data;
    if (!game || !this.data.resultVisible || this.data.sceneResult !== 'mission' || !missionResultOpen || !missionResult ||
        missionResultKey !== `${game.gameId}-${missionResult.missionNo}` ||
        !e || !e.detail || e.detail.missionNo !== missionResult.missionNo) return;
    this.missionResultAcks = this.missionResultAcks || {};
    this.missionResultAcks[game.gameId] = Math.max(this.missionResultAcks[game.gameId] || 0, missionResult.missionNo);
    try {
      if (typeof wx.setStorageSync === 'function')
        wx.setStorageSync(storageKey(game.gameId), this.missionResultAcks[game.gameId]);
    } catch (_) { /* Keep in-memory acknowledgment if the device storage is full. */ }
    const [next, ...queuedMissionResults] = this.data.queuedMissionResults || [];
    this.setData({ acknowledgedMissionResultKey: missionResultKey, queuedMissionResults,
      missionResultOpen: !!next,
      ...(next ? { missionResult: next, missionResultKey: `${game.gameId}-${next.missionNo}` } : {}) });
    if (!next) this.setData(this.missionResultUpdate(game));
    this.updateRoundScene();
  },
  decoratePlayers() {
    this.syncRoleGuesses();
    const { room, game, role, selectedIds } = this.data;
    if (!room) return;
    if (!game || game.phase === 'ROLE_CONFIRM') {
      const confirmed = new Set(game?.confirmedPlayerIds || []);
      const lobbyRows = ui.lobbySeatRows(room.players, room.maxPlayers)
        .map(row => row.map(player => ({ ...player, actionDone: confirmed.has(player.playerId) })));
      const lobbySeated = room.seatedPlayers ?? room.players.filter(p => p.seatNo != null).length;
      this.setData({
        lobbyRows,
        displayPlayers: [],
        lobbySeated,
        lobbyRoleText: ui.rules(room.maxPlayers).evilRoles.replace(/ · /g, ' / '),
        board: false,
        canEarlyAssassination: false,
      });
      return;
    }
    const privateByPlayer = Object.fromEntries(
      (game.phase === 'ASSASSINATION' ? [] : ((role && role.visiblePlayers) || [])).map((player) => [
        player.playerId,
        {
          knowledgeType: !role.roleCode || ui.identityMark(player, role.roleCode).markType ? player.knowledgeType : undefined,
          knowledgeHint: !role.roleCode || ui.identityMark(player, role.roleCode).markType ? player.hint : undefined,
          ...ui.identityMark(player, role.roleCode),
        },
      ]),
    );
    const revealedByPlayer = Object.fromEntries(ui.revealedEvilIdentities(game)
      .map(player => [player.playerId, ui.revealedEvilMark(player)]));
    const privatePlayers = room.players.map((player) => ({
      ...player,
      markType: '', markText: '', markClass: '',
      ...(privateByPlayer[player.playerId] || {}),
      ...(role && player.playerId === room.myPlayerId ? ui.identityMark({}, role.roleCode, true) : {}),
      ...(revealedByPlayer[player.playerId] || {}),
      ...ui.assassinationPlayerState(game, player, room.myPlayerId),
    })).map(player => ({ ...player,
      ...deduction.displayIdentityMark(player, this.data.personalGuesses[player.playerId], game.phase, this.data.spectator),
    }));
    const players = round.playersForRound(privatePlayers, selectedIds, game).map(p => ({
      ...p,
      disabled: game.phase === 'LADY_OF_LAKE' && game.ladyHolder &&
        !(game.ladyEligibleTargetIds || []).includes(p.playerId),
    }));
    this.setData({
      displayPlayers: players,
      targetName: players.filter(p => p.selected).map(p => p.nickname).join('、'),
      canEarlyAssassination: ui.canStartEarlyAssassination(game, role),
    });
    this.updateRoundScene();
  },
  voteResultStorageKey(gameId) { return `avalon:vote-result:${gameId}:${this.data.room?.myPlayerId}`; },
  unseenVote(game, current, result) {
    if (!result) return false;
    let stored = 0;
    try { stored = wx.getStorageSync(this.voteResultStorageKey(game.gameId)); } catch (_) { /* In-memory fallback. */ }
    const acknowledged = Math.max(this.voteAcks?.get(game.gameId) || 0, Number.isInteger(stored) ? stored : 0);
    if (round.voteIndex(result) <= acknowledged) return false;
    return round.shouldShowVote(game, current, result);
  },
  closeVoteResult() {
    if (this.data.spectator) return this.closeSpectatorResult('vote');
    const { game, voteResult, sceneResult } = this.data;
    if (!game || !voteResult || sceneResult !== 'vote' || !this.data.resultVisible) return;
    this.voteAcks ||= new Map();
    const acknowledged = round.voteIndex(voteResult);
    this.voteAcks.set(game.gameId, acknowledged);
    try { wx.setStorageSync(this.voteResultStorageKey(game.gameId), acknowledged); } catch (_) { /* In-memory fallback. */ }
    const [next, ...queuedVoteResults] = this.data.queuedVoteResults || [];
    this.setData({ voteResult: next || null, queuedVoteResults });
    this.updateRoundScene();
  },
  updateRoundScene() {
    const { game, room, rule, displayPlayers: players, isLeader, timeline, voteResult,
      missionResultOpen, missionResult, assassinationText, targetName } = this.data;
    if (!game || !room || !rule) return;
    const missionFirst = missionResultOpen && (!voteResult || missionResult.missionNo < voteResult.missionNo);
    const sceneResult = missionFirst ? 'mission' : voteResult ? 'vote' : '';
    const board = !!sceneResult || round.ACTIVE_PHASES.includes(game.phase);
    const vote = sceneResult === 'vote' ? voteResult : null;
    const mission = sceneResult === 'mission' ? missionResult : null;
    const completion = round.completionContext({ game, room, rule, timeline, vote, mission, previous: this.lastActionBoard });
    if (sceneResult && !completion) {
      const waiting = `${game.gameId}:${(vote || mission).missionNo}:${vote?.proposalNo || ''}:${sceneResult}`;
      if (this.waitingResult !== waiting) {
        this.waitingResult = waiting;
        this.refreshFromEvent();
      }
    } else this.waitingResult = '';
    let special = null;
    if (game.phase === 'ASSASSINATION') special = { title: '刺杀梅林阶段',
      text: '刺中梅林，邪恶阵营获胜；刺错则正义阵营获胜', detail: assassinationText };
    if (game.phase === 'LADY_OF_LAKE') special = { title: '湖中仙女',
      text: `当前持有者：${game.ladyHolderNickname || ''}`,
      detail: game.ladyHolder ? (targetName ? `已选择：${targetName}` : '选择从未持有过湖中仙女的玩家') : '等待持有者检查阵营' };
    const roundScene = board ? round.scene({ game, room, rule, players,
      isLeader, missions: timeline.missions, dark: round.isDarkVote(room, game), special, vote, mission,
      proposal: completion?.proposal, snapshot: completion?.snapshot }) : null;
    if (this.data.notesLease) {
      if (sceneResult || !round.ACTIVE_PHASES.includes(game.phase)) this.closeNotes();
      else this.setData({ notesProposal: notes.proposalText(game, room, timeline) });
    }
    if (!sceneResult) this.lastActionBoard = round.rememberActionBoard(game, roundScene, this.lastActionBoard);
    this.paintRoundScene({ board, sceneResult, roundScene }, completion?.key);
  },
  roleGuessContext() {
    const { room, role, spectator, game } = this.data;
    return { playerCount: room && room.maxPlayers, viewerPlayerId: room && room.myPlayerId,
      viewerRole: role && role.roleCode, players: (room && room.players) || [], spectator,
      visiblePlayers: spectator ? ui.revealedEvilIdentities(game) : (role && role.visiblePlayers) || [] };
  },
  clearPrivateGuesses(gameId, myPlayerId) {
    const key = deduction.storageKey(gameId, myPlayerId);
    if (key) {
      this.clearedGuessScopes = this.clearedGuessScopes || new Set();
      this.clearedGuessScopes.add(key);
      deduction.removeGuesses(key, wx);
    }
    this.setData({ personalGuesses: {}, roleGuessSheet: null, canGuessRoles: false });
  },
  syncRoleGuesses() {
    const { game, room, role } = this.data;
    const key = game && room && deduction.storageKey(game.gameId, room.myPlayerId);
    if (game && (game.phase === 'FINISHED' || !this.data.spectator && game.phase === 'ASSASSINATION')) {
      this.clearPrivateGuesses(game.gameId, room && room.myPlayerId);
      return;
    }
    if (!key || (!role && !this.data.spectator) || !deduction.allowedPhase(game.phase, this.data.spectator) || this.clearedGuessScopes && this.clearedGuessScopes.has(key)) {
      this.roleGuessScope = '';
      this.setData({ personalGuesses: {}, roleGuessSheet: null, canGuessRoles: false });
      return;
    }
    const c = this.roleGuessContext();
    let guesses = this.data.personalGuesses;
    if (key !== this.roleGuessScope) {
      guesses = deduction.loadGuesses(key, c, wx);
      this.roleGuessScope = key;
      this.setData({ roleGuessSheet: null });
    }
    const clean = deduction.sanitizeGuesses(c, guesses);
    this.setData({ personalGuesses: clean, canGuessRoles: true });
    const sheet = this.data.roleGuessSheet;
    if (sheet) this.setData({ roleGuessSheet: this.buildRoleGuessSheet(sheet.playerId, sheet.scope) });
  },
  buildRoleGuessSheet(playerId, scope) {
    if (!this.data.canGuessRoles) return null;
    const c = this.roleGuessContext(), options = deduction.candidateOptions(
      deduction.markCandidates(c, playerId, this.data.personalGuesses));
    const player = c.players.find(p => p.playerId === playerId);
    if (!player || !options.length) return null;
    const currentRole = this.data.personalGuesses[playerId] || '';
    return { scope, playerId, currentRole, options };
  },
  openRoleGuess(e) {
    const { game, busy, sceneResult, historyOpen, roleOverlay, missionDetail, ladyResult } = this.data;
    if (this.active === false || !game || !deduction.allowedPhase(game.phase, this.data.spectator) || busy ||
        sceneResult || historyOpen || roleOverlay || missionDetail || ladyResult || this.data.moreMenuOpen) return;
    this.syncRoleGuesses();
    const playerId = Number(e && e.detail && e.detail.playerId);
    const c = this.roleGuessContext();
    if (!this.data.canGuessRoles || deduction.knowledge(c, playerId).exactRole) return;
    this.roleGuessSequence = (this.roleGuessSequence || 0) + 1;
    const sheet = this.buildRoleGuessSheet(playerId, `${this.roleGuessScope}:${this.roleGuessSequence}`);
    if (!sheet) {
      if (typeof wx.showToast === 'function') wx.showToast({ title: '当前没有可用身份判断', icon: 'none' });
      return;
    }
    this.setData({ roleGuessSheet: sheet });
  },
  editRoleGuess(e, clear = false) {
    const { game, room, busy, roleGuessSheet: sheet } = this.data, detail = e && e.detail;
    if (this.active === false || !game || !room || busy || !deduction.allowedPhase(game.phase, this.data.spectator) ||
        !this.data.canGuessRoles || !sheet || !detail || detail.scope !== sheet.scope || detail.playerId !== sheet.playerId ||
        deduction.storageKey(game.gameId, room.myPlayerId) !== this.roleGuessScope) return;
    const c = this.roleGuessContext();
    if (deduction.knowledge(c, sheet.playerId).exactRole ||
        !clear && !deduction.markCandidates(c, sheet.playerId, this.data.personalGuesses).includes(detail.roleCode)) return;
    const cancel = clear || this.data.personalGuesses[sheet.playerId] === detail.roleCode;
    const next = cancel ? deduction.clearGuess(c, this.data.personalGuesses, sheet.playerId)
      : deduction.applyGuess(c, this.data.personalGuesses, sheet.playerId, detail.roleCode);
    if (!deduction.saveGuesses(this.roleGuessScope, next, wx)) {
      if (typeof wx.showToast === 'function') wx.showToast({ title: '个人推测无法保存，请重试', icon: 'none' });
      return;
    }
    this.setData({ personalGuesses: next, roleGuessSheet: null });
    this.decoratePlayers();
  },
  chooseRoleGuess(e) { this.editRoleGuess(e); },
  clearRoleGuess(e) { this.editRoleGuess(e, true); },
  closeRoleGuess(e) {
    const sheet = this.data.roleGuessSheet;
    if (!e || sheet && e.detail && e.detail.scope === sheet.scope) this.setData({ roleGuessSheet: null });
  },
  lobbyAvailable() {
    const { room, game, busy, lobbyMutation, ruleEditor, ruleSaving, roomConfirmation } = this.data;
    return this.active !== false && room?.status === 'WAITING' && !game && !busy && !lobbyMutation &&
      !ruleEditor && !ruleSaving && !roomConfirmation;
  },
  mayStand(room) {
    return room.mySeatNo != null && (!room.host || room.players.some(player =>
      player.playerId !== room.myPlayerId && !player.isBot && player.seatNo != null));
  },
  handleLobbySeat(e) {
    if (!this.lobbyAvailable()) return;
    const { room } = this.data, detail = e.detail || {};
    if (detail.empty) {
      const seatNo = Number(detail.seatNo);
      return this.runLobbyMutation('seat', () => api.seat(room.roomId, seatNo));
    }
    const player = room.players.find(p => p.playerId === Number(detail.playerId) && p.seatNo != null);
    if (!player) return;
    if (player.playerId === room.myPlayerId) {
      this.showRoomConfirmation({
        title: player.seatNo + '号 · ' + player.nickname,
        confirmText: '起立',
        confirmDisabled: !this.mayStand(room),
        success: ({ confirm }) => {
          if (confirm && this.data.roomId === room.roomId) this.standUp();
        },
      });
    } else if (room.host && !player.isBot) {
      this.showRoomConfirmation({
        title: player.seatNo + '号 · ' + player.nickname, confirmText: '移除成员', dangerFilled: true,
        success: ({ confirm }) => {
          if (confirm && this.data.roomId === room.roomId) this.confirmMemberRemoval(player.playerId);
        },
      });
    } else if (player.isBot && this.data.canManageBots) {
      wx.showActionSheet({
        itemList: ['移除' + player.seatNo + '号机器人'],
        success: result => {
          if (result.tapIndex === 0 && this.data.roomId === room.roomId) this.removeBot(player.playerId);
        },
      });
    }
  },
  confirmMemberRemoval(playerId) {
    if (!this.lobbyAvailable() || !this.data.room.host) return;
    const { roomId, players } = this.data.room;
    const target = players.find(p => p.playerId === playerId && p.seatNo != null && !p.me && !p.isBot);
    if (!target) return;
    const seatNo = target.seatNo;
    this.showRoomConfirmation({
      title: '移除成员？', content: '确定将' + seatNo + '号玩家移出房间？',
      confirmText: '确认移除', dangerFilled: true,
      success: ({ confirm }) => {
        if (confirm && this.data.roomId === roomId)
          return this.runLobbyMutation('member', room => {
            if (room.host && room.players.some(p => p.playerId === playerId && p.seatNo === seatNo))
              return api.removeMember(roomId, playerId);
          });
      },
    });
  },
  openLobbyRules() {
    const { room } = this.data;
    if (!this.lobbyAvailable() || !room.host) return;
    const ruleEditor = readRoomRules(room);
    if (!ruleEditor) {
      this.setData({ rulesWarning: '配置无法获取，请刷新后重试' });
      return;
    }
    this.setData({ ruleEditor, ruleSaveError: '' });
  },
  selectLobbyRule(e) {
    const { key, index } = e.currentTarget.dataset;
    const option = groups.find(group => group.key === key)?.options[index];
    if (option && this.data.ruleEditor && !this.data.ruleSaving)
      this.setData({ ruleEditor: { ...this.data.ruleEditor, [key]: option.value }, ruleSaveError: '' });
  },
  closeLobbyRules() {
    if (!this.data.ruleSaving) this.setData({ ruleEditor: null, ruleSaveError: '' });
  },
  async saveLobbyRules() {
    const { room, ruleEditor, ruleSaving, game, busy, lobbyMutation } = this.data;
    if (!room?.host || room.status !== 'WAITING' || game || busy || lobbyMutation || !ruleEditor || ruleSaving) return;
    const roomId = room.roomId;
    const current = () => this.active !== false && this.data.roomId === roomId;
    this.setData({ ruleSaving: true, ruleSaveError: '' });
    try {
      await this.refreshing;
      if (!current() || this.data.room?.status !== 'WAITING' || !this.data.room.host || !this.data.ruleEditor) return;
      const saved = await api.updateRoomRules(roomId, ruleEditor);
      if (!current()) return;
      const settings = readRoomRules(saved);
      if (!settings || groups.some(({ key }) => settings[key] !== ruleEditor[key]))
        throw new Error('服务器未确认保存结果，请刷新后重试');
      this.setData({ ruleEditor: null, rulesWarning: '' });
      await this.refreshAfterMutation();
    } catch (error) {
      if (current() && this.data.ruleEditor)
        this.setData({ ruleSaveError: error.message || '保存失败，请重试' });
    } finally {
      this.setData({ ruleSaving: false });
    }
  },
  returnLobbyHome() {
    if (!this.lobbyAvailable()) return;
    wx.reLaunch({ url: '/pages/index/index' });
  },
  confirmLobbyLeave() {
    const { room } = this.data;
    if (!this.data.canLeaveLobby || this.data.busy || this.data.lobbyMutation) return;
    if (this.data.game?.phase === 'ROLE_CONFIRM' && !this.data.spectator) return this.confirmLeaveRoom();
    if (!this.lobbyAvailable() && this.data.game?.phase !== 'ROLE_CONFIRM') return;
    this.showRoomConfirmation({
      title: '退出房间？', content: '退出后将释放你的座位。', confirmText: '确认退出',
      success: ({ confirm }) => {
        if (confirm && this.data.roomId === room.roomId &&
            (this.data.room?.status === 'WAITING' || this.data.game?.phase === 'ROLE_CONFIRM')) this.leaveRoom();
      },
    });
  },
  standUp() {
    if (!this.lobbyAvailable() || !this.mayStand(this.data.room)) return;
    return this.runLobbyMutation('seat', room => {
      if (this.mayStand(room)) return api.stand(room.roomId);
    });
  },
  togglePlayer(e) {
    if (this.data.spectator) return this.openRoleGuess(e);
    const game = this.data.game;
    if (this.active === false || !game || this.data.busy || this.data.sceneResult || this.data.moreMenuOpen) return;
    const id = Number(e.detail.playerId);
    if (game.phase === 'TEAM_BUILDING' && this.data.isLeader) {
      if (!(this.data.room.players || []).some(p => p.playerId === id)) return;
      const ids = this.data.selectedIds.slice(),
        i = ids.indexOf(id);
      if (i >= 0) ids.splice(i, 1);
      else if (ids.length < game.requiredTeamSize) ids.push(id);
      else {
        ids.shift();
        ids.push(id);
      }
      this.setData({ selectedIds: ids });
      if (this.teamSync) this.teamSync.select(ids);
    } else if (
      game.phase === 'ASSASSINATION' &&
      game.assassin &&
      id !== this.data.room.myPlayerId &&
      !ui.isRevealedEvil(game, id)
    )
      return this.runGameMutation(() => api.selectAssassinationTarget(game.gameId, id));
    else if (
      game.phase === 'LADY_OF_LAKE' &&
      game.ladyHolder &&
      game.ladyEligibleTargetIds.includes(id)
    )
      this.setData({ ladyTarget: id, selectedIds: [id] });
    this.decoratePlayers();
  },
  roomMutationScope() {
    const { roomId, room, game } = this.data;
    return { roomId, gameId: game?.gameId, playerId: room?.myPlayerId, status: room?.status,
      phase: game?.phase, epoch: this.stateEpoch || 0 };
  },
  roomMutationCurrent(scope, beforeRequest = false) {
    const current = this.roomMutationScope();
    return this.active !== false && current.roomId === scope.roomId && current.gameId === scope.gameId &&
      current.playerId === scope.playerId && current.epoch === scope.epoch &&
      (!beforeRequest || current.phase === scope.phase && current.status === scope.status);
  },
  async run(task, { leave = false, scope = this.roomMutationScope() } = {}) {
    if (this.data.busy || this.data.lobbyMutation || (!leave && (this.data.sceneResult || this.data.moreMenuOpen))) return;
    this.setData({ busy: true });
    try {
      await this.refreshing;
      if ((!leave && this.data.sceneResult) || !this.roomMutationCurrent(scope, true)) return;
      const result = await task(scope);
      if (!this.roomMutationCurrent(scope)) return;
      if (leave) {
        this.discardNotes();
        this.stop();
        wx.reLaunch({ url: '/pages/index/index' });
        return;
      }
      if (result && result.closed) {
        this.exitClosedRoom();
        return;
      }
      if (result && result.roomId) this.setData({ roomId: result.roomId });
      await this.refreshAfterMutation();
    } catch (error) {
      if ((error.code === 'ROOM_CHANGED' || (leave && error.code === 'NOT_FOUND')) && this.roomMutationCurrent(scope))
        await this.refreshAfterMutation();
    } finally {
      this.setData({ busy: false });
    }
  },
  dealRoles() {
    if (!this.lobbyAvailable() || !this.data.room.canStart || this.data.room.mySeatNo == null) return;
    return this.runLobbyMutation('deal', room => {
      if (!room.host || !room.canStart) return;
      this.autoViewIdentity = room.roomId;
      return api.dealRoles(room.roomId).catch(error => {
        if (this.autoViewIdentity === room.roomId) this.autoViewIdentity = null;
        throw error;
      });
    });
  },
  openIdentity() {
    if (this.data.game?.phase !== 'ROLE_CONFIRM' || this.data.spectator || this.data.busy) return;
    this.setData({ viewingIdentity: true, lobbyPhase: false, phaseTitle: '身份揭晓',
      revisitIdentity: this.data.identityRevealedGameId === this.data.game.gameId });
    return this.refreshFromEvent();
  },
  returnFromIdentity() {
    if (!this.data.viewingIdentity || this.data.game?.phase !== 'ROLE_CONFIRM') return;
    this.setData({ viewingIdentity: false, role: null, lobbyPhase: true, phaseTitle: '等待大厅' });
  },
  startGame() {
    if (!this.data.canStartConfirmed || !this.data.room?.host || this.data.game?.phase !== 'ROLE_CONFIRM') return;
    const gameId = this.data.game.gameId;
    return this.run(async () => {
      if (this.data.game?.gameId !== gameId || !this.data.canStartConfirmed) return;
      this.setData({ startSubmitting: true });
      try { await api.startConfirmed(gameId); }
      finally { if (this.data.game?.gameId === gameId) this.setData({ startSubmitting: false }); }
    });
  },
  requestEarlyAssassination() {
    const { game, role, roomId, busy } = this.data;
    if (this.active === false || busy || this.data.sceneResult || this.data.roomConfirmation || this.earlyAssassinationDialog || !ui.canStartEarlyAssassination(game, role)) return;
    this.earlyAssassinationDialog = true;
    let handled = false;
    this.showRoomConfirmation({
      title: '发动提前刺杀？',
      content: '所有邪恶玩家的具体身份将向全员公开。发动后不可撤销，不能回到任务阶段。刺中梅林：邪恶获胜；刺杀失败：正义获胜。',
      confirmText: '发动刺杀',
      success: result => {
        if (handled) return;
        handled = true;
        this.earlyAssassinationDialog = false;
        if (!result.confirm || this.data.roomId !== roomId || !this.data.game ||
            this.data.game.gameId !== game.gameId || !ui.canStartEarlyAssassination(this.data.game, this.data.role)) return;
        this.runGameMutation(() => {
          // Pending GET / socket updates can invalidate a confirmation before its POST.
          if (this.data.roomId === roomId && this.data.game && this.data.game.gameId === game.gameId &&
              ui.canStartEarlyAssassination(this.data.game, this.data.role)) return api.startAssassination(game.gameId);
        }, { waitForCurrent: true });
      },
    });
  },
  async runLobbyMutation(kind, task) {
    if (!this.lobbyAvailable()) return;
    const { roomId } = this.data;
    const epoch = this.stateEpoch || 0;
    const currentRoom = () => this.active !== false && this.data.roomId === roomId && (this.stateEpoch || 0) === epoch;
    this.setData({ lobbyMutation: kind });
    try {
      await this.refreshing;
      if (!currentRoom() || this.data.room?.status !== 'WAITING' || this.data.game) return;
      const request = task(this.data.room);
      if (!request) return;
      await request;
      if (currentRoom()) await this.refreshAfterMutation();
    } catch (_) {
      /* Request helper reports failures. */
    } finally {
      this.setData({ lobbyMutation: '' });
    }
  },
  mayManageBots(room) {
    return room?.testFeatures === true && room.host && room.status === 'WAITING';
  },
  addBot() {
    if (!this.data.showAddBot) return;
    return this.runLobbyMutation('bot', room => {
      if (this.mayManageBots(room) && room.seatedPlayers < room.maxPlayers && room.currentPlayers < room.maxRoomMembers)
        return api.addBot(room.roomId);
    });
  },
  removeBot(playerId) {
    if (!this.data.canManageBots) return;
    return this.runLobbyMutation('bot', room => {
      if (this.mayManageBots(room) && room.players.some(p => p.playerId === playerId && p.isBot))
        return api.removeBot(room.roomId, playerId);
    });
  },
  endGame() {
    const { room, game, busy } = this.data;
    if (!room || !room.host || busy || this.data.roomConfirmation || this.roomConfirmationOpen || this.data.lobbyMutation || (game && game.phase === 'FINISHED')) return;
    const scope = this.roomMutationScope();
    this.roomConfirmationOpen = true;
    this.showRoomConfirmation({
      complete: () => { this.roomConfirmationOpen = false; },
      title: game ? '结束当前对局？' : '关闭房间？',
      content: game ? '结束后房间将关闭，所有玩家返回首页，本局不保留战绩。' : '关闭后所有玩家返回首页。',
      confirmText: game ? '确认结束' : '确认关闭',
      dangerFilled: true,
      success: result => {
        if (!result.confirm) return;
        this.run(() => {
          if (this.data.room?.host) return api.endGame(scope.roomId);
        }, { scope });
      },
    });
  },
  identityRevealed(e) {
    if (
      this.data.game && this.data.game.phase === 'ROLE_CONFIRM' &&
      Number(e.detail.gameId) === this.data.game.gameId
    ) this.setData({ identityRevealedGameId: this.data.game.gameId });
  },
  confirmRole(e) {
    const { game, role, identityRevealedGameId, busy, viewingIdentity } = this.data;
    if (!viewingIdentity || !game || game.phase !== 'ROLE_CONFIRM' || !role || busy ||
        (!role.confirmed && identityRevealedGameId !== game.gameId) ||
        Number(e?.detail?.gameId) !== game.gameId) return;
    if (role.confirmed) return this.returnFromIdentity();
    const gameId = game.gameId;
    return this.run(async scope => {
      await api.confirmRole(gameId);
      if (this.roomMutationCurrent(scope)) this.returnFromIdentity();
    });
  },
  teamActionAllowed() {
    const { game, isLeader, busy, selectedIds, sceneResult, teamSyncError } = this.data;
    if (this.active === false || !game || game.phase !== 'TEAM_BUILDING' || !isLeader || busy || sceneResult || teamSyncError) return false;
    if (selectedIds.length !== game.requiredTeamSize) {
      wx.showToast({ title: `请选择 ${game.requiredTeamSize} 名任务成员`, icon: 'none' }); return false;
    }
    return true;
  },
  submitTeam() {
    if (!this.teamActionAllowed()) return;
    // Legacy DTOs keep the released direct-dispatch API, with no nomination request.
    if (!this.teamSync) return this.run(() => api.submitTeam(this.data.game.gameId, this.data.selectedIds));
    return this.dispatchTeam(false);
  },
  nominateTeam() {
    if (!this.teamActionAllowed() || !this.teamSync || this.data.teamNominated || ui.rejectionState(this.data.game).forced) return;
    return this.dispatchTeam(true);
  },
  dispatchTeam(nominate) {
    const sync = this.teamSync;
    if (this.active === false || !sync) return;
    return this.runGameMutation(async () => {
      const draft = await sync.flush();
      const game = this.data.game;
      if (sync !== this.teamSync || !game || game.phase !== 'TEAM_BUILDING' || teamDraft.scope(game) !== teamDraft.scope(draft)) return;
      if (nominate) {
        const result = await api.nominateTeam(game.gameId, teamDraft.requestFor(draft));
        if (this.active !== false && sync === this.teamSync) this.applyTeamDraft(result);
        return; // Nomination remains TEAM_BUILDING and never generates a formal proposal.
      }
      return api.submitTeam(game.gameId, draft.selectedPlayerIds, { missionNo:draft.missionNo,
        proposalNo:draft.proposalNo, leaderPlayerId:draft.leaderPlayerId, expectedDraftRevision:draft.revision });
    }, { waitForCurrent: true });
  },
  approve() {
    return this.vote('APPROVE');
  },
  reject() {
    return this.vote('REJECT');
  },
  vote(choice) {
    const game = this.data.game;
    if (!game || game.phase !== 'TEAM_VOTING' || game.hasVoted || this.data.sceneResult) return;
    return this.runGameMutation(() => api.vote(game.gameId, choice));
  },
  missionSuccess() { return this.submitMission('SUCCESS'); },
  missionFail() { return this.submitMission('FAIL'); },
  submitMission(choice) {
    const { game, busy, sceneResult } = this.data;
    if (!game || busy || sceneResult || game.phase !== 'MISSION_EXECUTING' || !game.onMission ||
        game.hasSubmittedMission || (choice !== 'SUCCESS' && (choice !== 'FAIL' || !game.evil))) return;
    return this.runGameMutation(() => {
      const current = this.data.game;
      // A websocket refresh may finish while we wait. Choices belong only to their original proposal.
      if (current && current.gameId === game.gameId && current.missionNo === game.missionNo &&
          current.proposalNo === game.proposalNo && current.phase === 'MISSION_EXECUTING' &&
          current.onMission && !current.hasSubmittedMission && (choice === 'SUCCESS' || current.evil))
        return api.mission(game.gameId, choice);
    }, { waitForCurrent: true });
  },
  canOpenRoundOverlay() {
    const d = this.data;
    return this.active !== false && (d.board || d.spectator && d.game?.phase === 'FINISHED') && !d.sceneResult && !d.historyOpen &&
      !d.notesLease && !d.roleOverlay && !d.missionDetail && !d.roleGuessSheet && !d.ladyResult &&
      !d.moreMenuOpen && !d.roomConfirmation && !this.roomConfirmationOpen && !this.earlyAssassinationDialog;
  },
  openNotes() {
    const { game, room, timeline } = this.data;
    if (!this.canOpenRoundOverlay() || room?.status !== 'PLAYING' || this.data.notesEndedGameId === game?.gameId ||
        !round.ACTIVE_PHASES.includes(game?.phase)) return;
    const scope = notes.key(game.gameId, room?.myPlayerId);
    if (!scope) return;
    this.setData({ notesLease: notes.open(scope), notesProposal: notes.proposalText(game, room, timeline) });
  },
  closeNotes(event) {
    const { notesLease } = this.data;
    if (!notesLease || (event && event.detail.leaseId !== notesLease)) return;
    notes.close(notesLease);
    this.setData({ notesLease: 0, notesProposal: null });
  },
  endNotes(gameId) {
    this.discardNotes(gameId);
    if (this.data.notesEndedGameId !== gameId) this.setData({ notesEndedGameId: gameId });
  },
  discardNotes(gameId = this.data.game?.gameId, myPlayerId = this.data.room?.myPlayerId) {
    notes.discard(notes.key(gameId, myPlayerId));
    this.closeNotes();
  },
  openHistory() {
    if (this.canOpenRoundOverlay()) {
      this.setData({ historyOpen: true });
      if (this.data.spectator || this.data.game.ladyEnabled) this.refreshFromEvent();
    }
  },
  closeHistory() { this.setData({ historyOpen: false }); },
  inspectLady() {
    const { game, room, ladyTarget } = this.data;
    if (!game || !room || !ladyTarget || this.data.sceneResult || game.phase !== 'LADY_OF_LAKE' || !game.ladyHolder) return;
    const { gameId } = game;
    const inspectorId = room.myPlayerId;
    const isCurrentInspector = () => this.active !== false &&
      this.data.game?.gameId === gameId && this.data.game.phase !== 'FINISHED' && this.data.room?.myPlayerId === inspectorId;
    return this.run(async () => {
      const current = this.data.game;
      if (!isCurrentInspector() || current.phase !== 'LADY_OF_LAKE' || !current.ladyHolder ||
          !(current.ladyEligibleTargetIds || []).includes(ladyTarget)) return;
      const { alignment, targetPlayerId, targetSeatNo, targetNickname } = await api.inspectLady(gameId, ladyTarget);
      if (!isCurrentInspector()) return;
      const side = alignment === 'GOOD' ? { alignmentLabel: '正义阵营', tone: 'good' }
        : alignment === 'EVIL' ? { alignmentLabel: '邪恶阵营', tone: 'evil' } : null;
      if (!side) return;
      const target = this.data.room.players.find(player => player.playerId === (targetPlayerId ?? ladyTarget));
      const seatNo = targetSeatNo ?? target?.seatNo;
      const nickname = targetNickname || target?.nickname;
      const targetLabel = [seatNo != null ? `${seatNo} 号` : '', nickname].filter(Boolean).join(' · ');
      this.setData({ ladyResult: { targetLabel, ...side, inspectorId }, ladyResultGameId: gameId });
    });
  },
  dismissLady() {
    this.setData({ ladyResult: null, ladyResultGameId: null });
  },
  roomMoreScope() {
    const { roomId, room, game } = this.data;
    return JSON.stringify([roomId, room?.status, game?.gameId, game?.phase, game?.missionNo, game?.proposalNo]);
  },
  canOpenRoomMore() {
    const d = this.data;
    return this.active !== false && !d.spectator && d.board && d.room && d.game &&
      !['ROLE_CONFIRM', 'FINISHED'].includes(d.game.phase) &&
      !d.busy && !d.sceneResult && !d.notesLease && !d.historyOpen && !d.roleOverlay &&
      !d.missionDetail && !d.roleGuessSheet && !d.ladyResult && !d.roomConfirmation &&
      !this.earlyAssassinationDialog && !this.roomConfirmationOpen;
  },
  openRoomMore() {
    if (this.data.moreMenuOpen || this.moreMenuActionPending || !this.canOpenRoomMore()) return;
    this.moreMenuScope = this.roomMoreScope();
    this.setData({ moreMenuOpen: true,
      canEarlyAssassination: ui.canStartEarlyAssassination(this.data.game, this.data.role),
      canMerlinSurrender: ui.canMerlinSurrender(this.data.game, this.data.role) });
  },
  closeRoomMore() { this.setData({ moreMenuOpen: false }); },
  selectRoomMoreAction(event) {
    if (!this.data.moreMenuOpen || this.moreMenuActionPending) return;
    const scope = this.moreMenuScope, action = event.currentTarget.dataset.action;
    this.moreMenuActionPending = true;
    // Wait for the mask to disappear before opening a child sheet/native confirmation.
    this.setData({ moreMenuOpen: false }, () => {
      this.moreMenuActionPending = false;
      if (scope !== this.roomMoreScope() || !this.canOpenRoomMore()) return;
      if (action === 'end' && this.data.room.host) this.endGame();
      else if (action === 'assassination' && ui.canStartEarlyAssassination(this.data.game, this.data.role))
        this.requestEarlyAssassination();
      else if (action === 'surrender') this.requestMerlinSurrender();
    });
  },
  requestMerlinSurrender() {
    if (!this.canOpenRoomMore() || this.data.notesEndedGameId === this.data.game.gameId ||
        !ui.canMerlinSurrender(this.data.game, this.data.role)) return;
    const scope = this.roomMutationScope();
    const eligible = () => this.roomMutationCurrent(scope) && !this.data.spectator &&
      this.data.notesEndedGameId !== scope.gameId && ui.canMerlinSurrender(this.data.game, this.data.role);
    this.showRoomConfirmation({ ...ui.MERLIN_SURRENDER_CONFIRMATION, success: ({ confirm }) => {
      if (confirm && eligible())
        this.runGameMutation(() => eligible() ? api.surrenderMerlin(scope.gameId) : undefined, { waitForCurrent: true });
    } });
  },
  openRoleOverlay() {
    if (this.data.role && this.canOpenRoundOverlay())
      this.setData({ roleOverlay: true, missionDetail: null });
  },
  openMissionDetail(event) {
    const { game, room, timeline, sceneResult } = this.data;
    if (!game || !room || sceneResult || this.data.notesLease || this.data.moreMenuOpen ||
      !['TEAM_BUILDING','TEAM_VOTING','MISSION_EXECUTING','LADY_OF_LAKE','ASSASSINATION'].includes(game.phase)) return;
    const detail = ui.missionDetail(timeline, room.players, Number(event.detail.missionNo));
    if (!detail) {
      wx.showToast({ title: '任务记录暂不可用', icon: 'none' });
      return;
    }
    this.setData({ missionDetail: detail, roleOverlay: false });
  },
  closeMissionDetail() { this.setData({ missionDetail: null }); },
  openSettledRoleCard(e) {
    const { game, room, sceneResult } = this.data;
    if (game?.phase !== 'FINISHED' || sceneResult) return;
    this.setData({ publicRoleCard: settledRoleCard(game.identities, e.currentTarget.dataset.playerId, room.maxPlayers) });
  },
  closeSettledRoleCard() { this.setData({ publicRoleCard: null }); },
  closeRoleOverlay() {
    this.setData({ roleOverlay: false });
  },
  ignoreTap() {},
  assassinate() {
    const game = this.data.game;
    if (!game || game.phase !== 'ASSASSINATION' || !game.assassin ||
        !this.data.assassinationTarget || this.data.busy || this.data.sceneResult ||
        ui.isRevealedEvil(game, this.data.assassinationTarget)) return;
    const id = this.data.assassinationTarget,
      gameId = this.data.game.gameId;
    this.showRoomConfirmation({
      title: '确认刺杀',
      content: `确定刺杀「${this.data.targetName}」？提交后不可更改。`,
      confirmText: '确认刺杀',
      success: (r) => {
        if (r.confirm) this.run(() => {
          const current = this.data.game;
          if (current && current.gameId === gameId && current.phase === 'ASSASSINATION' &&
              current.assassin && this.data.assassinationTarget === id && !ui.isRevealedEvil(current, id)) return api.assassinate(gameId, id);
        });
      },
    });
  },
  returnToLobby() {
    if (this.data.game?.phase !== 'FINISHED') return;
    return this.run(scope => api.returnToLobby(scope.gameId));
  },
  copyCode() {
    const { room, roomId } = this.data;
    if (!room || !room.roomCode) return;
    const roomCode = room.roomCode;
    wx.setClipboardData({
      data: String(roomCode),
      success: () => {
        // Preserve WeChat's copied toast and ignore a callback from an old room.
        if (this.active !== false && this.data.roomId === roomId && this.data.room &&
            this.data.room.roomCode === roomCode)
          this.setData({ copiedRoomCode: roomCode });
      },
    });
  },
  confirmLeaveRoom() {
    if (this.data.game?.phase !== 'ROLE_CONFIRM' || !this.data.canLeaveLobby || this.data.busy || this.data.roomConfirmation || this.roomConfirmationOpen || !this.data.room) return;
    const roomId = this.data.roomId;
    const gameId = this.data.game && this.data.game.gameId;
    this.roomConfirmationOpen = true;
    this.showRoomConfirmation({
      complete: () => { this.roomConfirmationOpen = false; },
      title: '退出房间？',
      content: '退出后将取消本次开局，其他玩家返回等待大厅。',
      confirmText: '确认退出',
      success: result => {
        if (result.confirm && this.active !== false && this.data.roomId === roomId &&
            this.data.game?.gameId === gameId && this.data.game.phase === 'ROLE_CONFIRM')
          this.leaveRoom();
      },
    });
  },
  leaveRoom() {
    const { game, room, spectator } = this.data;
    if (!room || (!spectator && game && !['ROLE_CONFIRM', 'FINISHED'].includes(game.phase))) return;
    return this.run(scope => api.leaveRoom(scope.roomId), { leave: true });
  },
});
