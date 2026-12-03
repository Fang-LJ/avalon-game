const { createGame } = require('../../utils/demo-game-engine');
const { chooseAction } = require('../../utils/demo-bot-strategy');
const { readNavigationMetrics } = require('../../utils/guest-navigation');
const { backToLogin } = require('../../utils/guest-content');
const ui = require('../../utils/presentation');
const { ruleSummary, groups, defaults } = require('../../utils/room-rules');
const round = require('../../utils/round-room');
const { CARDS, roleCard, settledRoleCard } = require('../../utils/cards');
const roomConfirmation = require('../../utils/room-confirmation');
const resultTransition = require('../../utils/round-result-transition');

Page({
  ...roomConfirmation,
  ...resultTransition,
  data: { roomConfirmation: null, room: null, game: null, role: null, displayPlayers: [], selectedIds: [], entries: [],
    rule: ui.rules(5), overlayTop: 68, canEarlyAssassination: false, canMerlinSurrender: false, error: '', isLeader: false,
    missionResultOpen: false, missionResult: null, voteResult: null, sceneResult: '', resultVisible: false, roundScene: null,
    historyOpen: false, moreMenuOpen: false, missionDetail: null,
    roleOverlay: false, targetId: null, targetName: '', finishedGroups: [], finished: null,
    mySeatNo: null, publicRoleCard: null, roleCardFront: '', roleCardBack: CARDS.back.ROLE },
  onLoad(options = {}) {
    this.demoRules = { ...defaults };
    for (const group of groups) {
      const selected = group.options.find(option => String(option.value) === options[group.key]);
      if (selected) this.demoRules[group.key] = selected.value;
    }
    this.updateLayout(); this.epoch = 0; this.createRound();
  },
  onResize() { this.updateLayout(); },
  updateLayout() { this.setData({ overlayTop: readNavigationMetrics().contentTop }); },
  createRound() {
    this.resetRoundResult();
    this.cancelBot();
    if (this.engine) this.engine.dispose();
    this.engine = createGame(this.demoRules); this.resultAck = 0; this.voteAck = 0; this.stageKey = null;
    // No waiting-room state is ever published to the page.
    this.engine.dispatch({ type: 'ADD_BOT', actorId: 1, count: 4 });
    this.engine.dispatch({ type: 'START', actorId: 1 });
    this.setData({ error: '', voteResult: null, resultVisible: false, selectedIds: [], historyOpen: false, moreMenuOpen: false, missionDetail: null }); this.syncView();
  },
  disposeGame(clearView = false) {
    this.pause();
    this.dismissRoomConfirmation();
    if (this.engine) this.engine.dispose();
    this.engine = null; this.stageKey = null; this.resultAck = 0; this.voteAck = 0; this.confirmingAction = false;
    const cleared = { room: null, game: null, role: null, displayPlayers: [], selectedIds: [],
      entries: [], missionResult: null, missionResultOpen: false, voteResult: null, sceneResult: '', resultVisible: false, roundScene: null,
      roleOverlay: false, mySeatNo: null, publicRoleCard: null, roleCardFront: '', targetId: null, targetName: '',
      finishedGroups: [], finished: null, error: '', canEarlyAssassination: false,
      historyOpen: false, moreMenuOpen: false, missionDetail: null };
    if (clearView) this.setData(cleared); else Object.assign(this.data, cleared);
  },
  onShow() { if (this.engine) { this.active = true; this.syncView(); } },
  onHide() { this.pause(); this.dismissRoomConfirmation(); },
  onUnload() { this.disposeGame(); },
  pause() { this.active = false; this.pauseRoundResult(); this.cancelBot(); },
  cancelBot() { this.epoch = (this.epoch || 0) + 1; clearTimeout(this.botTimer); this.botTimer = null; },
  syncView() {
    if (!this.engine || this.engine.isDisposed()) return;
    this.cancelBot();
    const { revision, room, game, role, timeline: rawTimeline } = this.engine.getView();
    const dark = round.isDarkVote(room, game);
    const timeline = round.publicTimeline(rawTimeline, dark);
    this.publicTimeline = timeline;
    const mySeatNo = room.players.find(player => player.playerId === room.myPlayerId)?.seatNo;
    const key = game ? `${game.gameId}:${game.phase}:${game.missionNo}:${game.proposalNo}` : 'waiting';
    const changed = key !== this.stageKey; this.stageKey = key;
    const result = game && game.latestMissionResult;
    const surrendered = game?.finishReason === 'MERLIN_SURRENDERED';
    const missionResultOpen = !surrendered && !!(result && result.missionNo > this.resultAck);
    const resolved = timeline.proposals.filter(p => p.status === 'APPROVED' || p.status === 'REJECTED').at(-1);
    const vote = resolved && round.voteResult({ ...resolved, approved: resolved.status === 'APPROVED' }, dark);
    const voteResult = vote && !surrendered && (!vote.forced || game.phase !== 'FINISHED') && round.voteIndex(vote) > this.voteAck ? vote : null;
    const sceneResult = voteResult ? 'vote' : missionResultOpen ? 'mission' : '';
    const selectedIds = game && game.phase === 'TEAM_BUILDING'
      ? (changed ? [] : this.data.selectedIds) : game && game.phase === 'ASSASSINATION'
        ? (changed ? [] : this.data.selectedIds) : game ? game.selectedPlayerIds : [];
    const isLeader = !!game && game.leaderPlayerId === 1;
    const visible = Object.fromEntries((role ? role.visiblePlayers : []).map(p => [p.playerId, p]));
    const revealed = Object.fromEntries((game ? game.revealedEvilIdentities : []).map(p => [p.playerId, p]));
    const decorated = room.players.map(p => ({ ...p,
      ...ui.identityMark(visible[p.playerId] || {}, role && role.roleCode, p.me),
      ...(revealed[p.playerId] ? ui.revealedEvilMark(revealed[p.playerId]) : {}),
      revealedEvil: !!revealed[p.playerId],
      unselectable: !!game && (game.phase === 'ASSASSINATION'
        ? !game.assassin || !!revealed[p.playerId] : game.phase !== 'TEAM_BUILDING' || !isLeader),
    }));
    const displayPlayers = game ? round.playersForRound(decorated, selectedIds, game) : [];
    const projectedRole = role ? { ...role, visiblePlayers: role.visiblePlayers.map(p => ui.privateVisiblePlayer(p, role.roleCode)) } : null;
    const mission = sceneResult === 'mission' ? result : null;
    const completion = game && round.completionContext({ game, room, rule: this.data.rule, timeline,
      vote: voteResult, mission, previous: this.lastActionBoard });
    const special = game?.phase === 'ASSASSINATION' ? {
      title: '刺杀梅林阶段', text: '刺中梅林，邪恶阵营获胜；刺错则正义阵营获胜',
      detail: game.assassin ? (this.data.targetName ? `已选择：${this.data.targetName}` : '选择一名正义玩家') : '等待刺客行动',
    } : null;
    const roundScene = game && (sceneResult || round.ACTIVE_PHASES.includes(game.phase))
      ? round.scene({ game, room, rule: this.data.rule, players: displayPlayers, isLeader,
        missions: timeline.missions, dark, special, vote: voteResult,
        mission, proposal: completion?.proposal, snapshot: completion?.snapshot }) : null;
    if (game && !sceneResult) this.lastActionBoard = round.rememberActionBoard(game, roundScene, this.lastActionBoard);
    this.paintRoundScene({ revision, room, roomRulesText: ruleSummary(room), game, role: projectedRole, displayPlayers, isLeader, selectedIds,
      canEarlyAssassination: !!game && game.assassin && ['TEAM_BUILDING', 'TEAM_VOTING', 'MISSION_EXECUTING'].includes(game.phase) && !sceneResult,
      canMerlinSurrender: ui.canMerlinSurrender(game, role),
      entries: ui.liveLogs(timeline, room.players), missionResult: result, missionResultOpen, voteResult, sceneResult, roundScene,
      mySeatNo,
      publicRoleCard: game?.phase === 'FINISHED' ? this.data.publicRoleCard : null,
      roleCardFront: role ? roleCard(role.roleCode, mySeatNo, room.maxPlayers) : '',
      finishedGroups: game && game.phase === 'FINISHED' ? ui.finishedGroups(game.identities, game.winner) : [],
      finished: game?.phase === 'FINISHED' ? ui.settlement(game, timeline, '体验已结束') : null,
      ...(changed ? { targetId: null, targetName: '' } : {}),
      ...(sceneResult || game && ['ROLE_CONFIRM', 'FINISHED'].includes(game.phase)
        ? { roleOverlay: false, historyOpen: false, moreMenuOpen: false, missionDetail: null } : {}),
    }, completion?.key);
    this.scheduleBot();
  },
  scheduleBot() {
    if (!this.active || !this.engine || this.data.sceneResult || this.confirmingAction || this.botTimer) return;
    const turn = this.engine.botTurn(); if (!turn) return;
    const engine = this.engine, epoch = this.epoch;
    this.botTimer = setTimeout(() => {
      if (!this.active || this.confirmingAction || engine !== this.engine || epoch !== this.epoch || engine.isDisposed()) return;
      this.botTimer = null;
      try { engine.dispatch(chooseAction(turn), turn.revision); this.syncView(); }
      catch (e) { this.setData({ error: e.message }); }
    }, 550);
  },
  act(action) {
    if (!this.active || !this.engine || this.confirmingAction || this.data.sceneResult) return;
    try { this.engine.dispatch({ ...action, actorId: 1 }, this.data.revision); this.setData({ error: '' }); this.syncView(); }
    catch (e) { this.setData({ error: e.message }); }
  },
  confirmRole(e) { if (this.data.game && e.detail.gameId === this.data.game.gameId) this.act({ type: 'CONFIRM' }); },
  selectSeat(e) {
    const game = this.data.game, id = e.detail.playerId;
    if (!this.active || this.data.sceneResult || !game || !this.data.room.players.some(p => p.playerId === id)) return;
    if (game.phase === 'TEAM_BUILDING' && this.data.isLeader) {
      const selected = this.data.selectedIds;
      if (!selected.includes(id) && selected.length >= game.requiredTeamSize) return;
      this.setData({ selectedIds: selected.includes(id) ? selected.filter(value => value !== id) : [...selected, id] }); this.syncView();
    } else if (game.phase === 'ASSASSINATION' && game.assassin && !game.revealedEvilIdentities.some(p => p.playerId === id)) {
      this.setData({ selectedIds: [id], targetId: id, targetName: this.data.room.players.find(p => p.playerId === id).nickname }); this.syncView();
    }
  },
  submitTeam() { this.act({ type: 'TEAM', team: this.data.selectedIds }); },
  approve() { this.act({ type: 'VOTE', choice: 'APPROVE' }); },
  reject() { this.act({ type: 'VOTE', choice: 'REJECT' }); },
  missionSuccess() { this.submitMission('SUCCESS'); },
  missionFail() { this.submitMission('FAIL'); },
  submitMission(choice) {
    const game = this.data.game;
    if (game?.phase !== 'MISSION_EXECUTING' || !game.onMission || game.hasSubmittedMission || (choice === 'FAIL' && !game.evil)) return;
    this.act({ type: 'MISSION', choice });
  },
  closeVoteResult() {
    if (!this.active || !this.data.resultVisible || this.data.sceneResult !== 'vote') return;
    this.voteAck = round.voteIndex(this.data.voteResult);
    this.syncView();
  },
  confirmResult(e) {
    const result = this.data.missionResult;
    if (!this.active || !this.data.resultVisible || this.data.sceneResult !== 'mission' || !result || e.detail.missionNo !== result.missionNo) return;
    this.resultAck = result.missionNo; this.syncView();
  },
  canOpenRoundOverlay() {
    const d = this.data;
    return this.active && !d.sceneResult && !d.historyOpen && !d.roleOverlay &&
      !d.moreMenuOpen && !d.missionDetail && !d.roomConfirmation;
  },
  openHistory() { if (this.canOpenRoundOverlay()) this.setData({ historyOpen: true }); },
  closeHistory() { this.setData({ historyOpen: false }); },
  openMore() { if (this.canOpenRoundOverlay()) this.setData({ moreMenuOpen: true }); },
  closeMore() { this.setData({ moreMenuOpen: false }); },
  openMissionDetail(e) {
    const { room, sceneResult } = this.data;
    if (sceneResult || !room) return;
    const detail = ui.missionDetail(this.publicTimeline, room.players, e.detail.missionNo);
    if (detail) this.setData({ missionDetail: detail });
    else wx.showToast({ title: '任务记录暂不可用', icon: 'none' });
  },
  closeMissionDetail() { this.setData({ missionDetail: null }); },
  openSettledRoleCard(e) {
    const { game, room, sceneResult } = this.data;
    if (!this.active || game?.phase !== 'FINISHED' || sceneResult) return;
    this.setData({ publicRoleCard: settledRoleCard(game.identities, e.currentTarget.dataset.playerId, room.maxPlayers) });
  },
  closeSettledRoleCard() { this.setData({ publicRoleCard: null }); },
  openRole() { if (this.engine && this.data.role && this.canOpenRoundOverlay()) this.setData({ roleOverlay: true }); },
  closeRole() { if (this.active && this.engine) this.setData({ roleOverlay: false }); },
  ignoreTap() {},
  assassinate() { this.act({ type: 'ASSASSINATE', targetId: this.data.targetId }); },
  earlyAssassination() { if (!this.active || !this.data.canEarlyAssassination) return; this.closeMore(); this.confirmAction('提前刺杀', '立即进入刺杀阶段。刺错会让正义获胜，是否继续？', () => this.act({ type: 'EARLY_ASSASSINATION' })); },
  surrenderMerlin() {
    if (!this.active || this.data.sceneResult || !this.data.canMerlinSurrender) return;
    this.closeMore();
    this.confirmAction(ui.MERLIN_SURRENDER_CONFIRMATION.title, ui.MERLIN_SURRENDER_CONFIRMATION.content,
      () => this.act({ type: 'MERLIN_SURRENDER' }), ui.MERLIN_SURRENDER_CONFIRMATION);
  },
  confirmAction(title, content, callback, options = {}) {
    if (this.confirmingAction || !this.engine) return;
    this.confirmingAction = true; this.cancelBot();
    const engine = this.engine;
    this.showRoomConfirmation({ ...options, title, content, success: result => {
      if (engine !== this.engine) return;
      this.confirmingAction = false;
      if (!this.active) return;
      if (result.confirm) callback();
      if (this.engine) this.syncView();
    } });
  },
  restart() {
    if (this.active && this.engine && this.data.game && this.data.game.phase === 'FINISHED') this.createRound();
  },
  exit() { if (!this.engine) return; this.disposeGame(true); backToLogin(); },
});
