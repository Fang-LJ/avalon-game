const { resultCards } = require('./mission-result');
const ROLE_NAMES = {
  MERLIN: '梅林',
  PERCIVAL: '派西维尔',
  LOYAL_SERVANT: '忠臣',
  MORGANA: '莫甘娜',
  ASSASSIN: '刺客',
  MINION: '爪牙',
  MORDRED: '莫德雷德',
  OBERON: '奥伯伦',
};
const FINISH = {
  HOST_ENDED: '房主结束对局 · 不计胜负',
  THREE_REJECTED_TEAMS: '连续三次组队被否决',
  FIVE_REJECTED_TEAMS: '连续五次组队被否决',
  THREE_FAILED_MISSIONS: '三个任务失败',
  MERLIN_SURRENDERED: '梅林交牌，刺杀成功',
  MERLIN_ASSASSINATED: '刺客刺中梅林',
  ASSASSINATION_MISSED: '刺客刺杀失败 · 梅林存活',
  EARLY_MERLIN_ASSASSINATED: '提前刺杀命中梅林 · 邪恶获胜',
  EARLY_ASSASSINATION_MISSED: '提前刺杀失败 · 正义获胜',
};
const TEAMS = {
  5: [2, 3, 2, 3, 3],
  6: [2, 3, 4, 3, 4],
  7: [2, 3, 3, 4, 4],
  8: [3, 4, 4, 5, 5],
  9: [3, 4, 4, 5, 5],
  10: [3, 4, 4, 5, 5],
};
// Public composition only; kept in parity with GameRuleConfig by a regression test.
const ROLE_CONFIGS = Object.freeze(Object.fromEntries([
  [5, 1, {}], [6, 2, {}], [7, 2, { OBERON: 1 }], [8, 3, { MINION: 1 }],
  [9, 4, { MORDRED: 1 }], [10, 4, { MORDRED: 1, OBERON: 1 }],
].map(([n, loyal, extra]) => [n, Object.freeze({
  MERLIN: 1, PERCIVAL: 1, LOYAL_SERVANT: loyal, MORGANA: 1, ASSASSIN: 1, ...extra,
})])));
function roleConfig(n) { return { ...(ROLE_CONFIGS[n] || {}) }; }
function rules(n) {
  const config = roleConfig(n);
  const good = config.MERLIN + config.PERCIVAL + config.LOYAL_SERVANT;
  const extra = Object.keys(config).filter(role => ['MINION', 'MORDRED', 'OBERON'].includes(role)).map(role => ROLE_NAMES[role]);
  return {
    good,
    evil: n - good,
    goodRoles: '梅林 · 派西维尔 · 忠臣 × ' + (good - 2),
    evilRoles: ['莫甘娜', '刺客'].concat(extra).join(' · '),
    teamText: TEAMS[n].join(' / '),
    teamSizes: TEAMS[n].slice(),
    maxMissionSlots: Math.max(...TEAMS[n]),
    fourth: n >= 7 ? 2 : 1,
    lady: n === 10,
  };
}
function initial(name) {
  return Array.from(name || '玩家')[0];
}
function dateText(value) {
  return value ? value.replace('T', ' ').slice(0, 16) : '';
}
function historyItem(game) {
  return {
    ...game,
    timeText: dateText(game.finishedAt),
    resultText: game.winner ? (game.winner === 'GOOD' ? '正义' : '邪恶') + '胜利' : '房主结束',
    reasonText: FINISH[game.finishReason] || game.finishReason,
  };
}
function seatPosition(seatNo, maxPlayers, formal = false, geometry) {
  if (geometry) return circularSeatPosition(seatNo, maxPlayers, geometry);
  const angle = -Math.PI / 2 + ((seatNo - 1) * 2 * Math.PI) / maxPlayers;
  const x = 50 + 42 * Math.cos(angle);
  const y = formal
    ? (maxPlayers >= 9 ? 39 + 36 * Math.sin(angle) : 37 + 34 * Math.sin(angle))
    : maxPlayers >= 9
      ? 41 + 39 * Math.sin(angle)
      : 38.5 + 36.5 * Math.sin(angle);
  return `left:${x.toFixed(2)}%;top:${y.toFixed(2)}%;`;
}
function privateKnowledge(player) {
  const type = player.knowledgeType;
  if (!type) return player;
  return {
    ...player,
    knowledgeSymbol: type === 'MERLIN_OR_MORGANA' ? '?' : '',
    knowledgeClass:
      type === 'MERLIN_OR_MORGANA' ? 'knowledge-candidate' : 'knowledge-evil',
  };
}
const ROLE_MARKS = Object.freeze({
  LOYAL_SERVANT: ['忠', 'loyal'], MERLIN: ['梅', 'merlin'], PERCIVAL: ['派', 'percival'],
  MORGANA: ['娜', 'evil'], ASSASSIN: ['刺', 'evil'], MINION: ['爪', 'evil'],
  MORDRED: ['莫', 'evil'], OBERON: ['奥', 'evil'],
});
const ORDINARY_EVIL = ['MORGANA', 'ASSASSIN', 'MINION', 'MORDRED'];
const EARLY_ASSASSINATION_PHASES = ['TEAM_BUILDING', 'TEAM_VOTING', 'MISSION_EXECUTING', 'LADY_OF_LAKE'];
function canStartEarlyAssassination(game, role) {
  return !!(game && role && role.roleCode === 'ASSASSIN' && EARLY_ASSASSINATION_PHASES.includes(game.phase));
}
function canMerlinSurrender(game, role) {
  return role?.roleCode === 'MERLIN' && !!game &&
    (game.phase === 'ASSASSINATION' || EARLY_ASSASSINATION_PHASES.includes(game.phase));
}
const MERLIN_SURRENDER_CONFIRMATION = {
  title: '确认交牌？',
  content: '交牌后本局将立即结束，邪恶阵营获胜，此操作不可撤销。',
  confirmText: '确认交牌',
  dangerFilled: true,
};
function revealedEvilIdentities(game) {
  // Phase and role whitelist: never turn a GOOD identity into a public UI mark.
  return game && game.phase === 'ASSASSINATION'
    ? (game.revealedEvilIdentities || []).filter(p => [...ORDINARY_EVIL, 'OBERON'].includes(p.roleCode)) : [];
}
function isRevealedEvil(game, playerId) {
  return revealedEvilIdentities(game).some(p => p.playerId === playerId);
}
function revealedEvilMark(player) {
  return [...ORDINARY_EVIL, 'OBERON'].includes(player.roleCode)
    ? { markType: 'ROLE', markText: ROLE_MARKS[player.roleCode][0], markClass: 'evil' }
    : { markType: '', markText: '', markClass: '' };
}
function assassinationPlayerState(game, player, myPlayerId) {
  const assassination = !!game && game.phase === 'ASSASSINATION';
  const revealedEvil = isRevealedEvil(game, player.playerId);
  return {
    revealedEvil,
    unselectable: assassination && (revealedEvil || player.playerId === myPlayerId || game.assassin !== true),
    dimmed: false,
  };
}
function assassinationTarget(game) {
  const target = game && game.phase === 'ASSASSINATION' && game.assassinationTarget;
  if (!target || !Number.isSafeInteger(target.playerId) || target.playerId <= 0 ||
      !Number.isInteger(target.seatNo) || target.seatNo < 1 || target.seatNo > 10 ||
      typeof target.nickname !== 'string' || isRevealedEvil(game, target.playerId)) return null;
  // Public target projection contains no GOOD role or private knowledge metadata.
  return { playerId: target.playerId, seatNo: target.seatNo, nickname: target.nickname };
}
function assassinationText(game) {
  const target = assassinationTarget(game);
  return target ? `已选择：${target.seatNo}号 ${target.nickname}` : '等待刺客刺杀';
}
function rejectionState(game) {
  const max = game && Number.isInteger(game.maxRejections) && game.maxRejections > 0 && game.maxRejections <= 10
    ? game.maxRejections : 0;
  const count = game && Number.isInteger(game.consecutiveRejections)
    ? Math.max(0, Math.min(max, game.consecutiveRejections)) : 0;
  return { dots: Array.from({ length: max }, (_, i) => i < count), forced: max > 0 && count >= max - 1 };
}
// Only private /my-role data enters here. Never infer identity from public players.
function identityMark(player, viewerRole, self = false) {
  if (self && ROLE_MARKS[viewerRole]) {
    const [markText, markClass] = ROLE_MARKS[viewerRole];
    return { markType: 'ROLE', markText, markClass };
  }
  if (player.knowledgeType === 'EVIL_ALLY' && ORDINARY_EVIL.includes(viewerRole) &&
      ORDINARY_EVIL.includes(player.roleCode)) {
    return { markType: 'ROLE', markText: ROLE_MARKS[player.roleCode][0], markClass: 'evil' };
  }
  if (player.knowledgeType === 'MERLIN_OR_MORGANA' && (!viewerRole || viewerRole === 'PERCIVAL'))
    return { markType: 'MERLIN_OR_MORGANA', markText: '?', markClass: 'candidate' };
  if (player.knowledgeType === 'EVIL' && (!viewerRole || viewerRole === 'MERLIN'))
    return { markType: 'EVIL', markText: '', markClass: 'evil' };
  return { markType: '', markText: '', markClass: '' };
}
function privateVisiblePlayer(player, viewerRole) {
  const mark = identityMark(player, viewerRole);
  const exact = mark.markType === 'ROLE';
  // Explicit projection prevents accidental role metadata from reaching candidate UI/DOM.
  return {
    playerId: player.playerId, seatNo: player.seatNo, nickname: player.nickname,
    knowledgeType: player.knowledgeType,
    hint: { EVIL: '邪恶阵营', MERLIN_OR_MORGANA: '梅林或莫甘娜', EVIL_ALLY: '邪恶同伴' }[player.knowledgeType] || '',
    ...privateKnowledge({ knowledgeType: player.knowledgeType }), ...mark,
    ...(exact ? { roleCode: player.roleCode, roleName: ROLE_NAMES[player.roleCode] } : {}),
  };
}
function actionDone(game, player) {
  if (!game) return false;
  // Keep numeric callers compatible; private fallback is only available for an explicit me player.
  const { playerId, me } = typeof player === 'object' && player ? player : { playerId: player };
  if (game.phase === 'TEAM_VOTING')
    return (game.votedPlayerIds || []).includes(playerId) || (me === true && game.hasVoted === true);
  if (game.phase === 'MISSION_EXECUTING')
    return (game.selectedPlayerIds || []).includes(playerId) &&
      ((game.missionSubmittedPlayerIds || []).includes(playerId) || (me === true && game.hasSubmittedMission === true));
  return false;
}
function seats(players, selected = [], leaderId, maxPlayers = players.length, phase = 'TEAM_BUILDING', geometry) {
  const selectionClass = phase === 'ASSASSINATION' ? 'selected-assassination'
    : phase === 'LADY_OF_LAKE' ? 'selected-lady' : 'selected-team';
  return players.filter((p) => p.seatNo != null).map((p) => {
    return {
      ...privateKnowledge(p),
      initial: initial(p.nickname),
      selected: selected.includes(p.playerId) && !(phase === 'ASSASSINATION' && p.revealedEvil),
      selectionClass: selected.includes(p.playerId) && !(phase === 'ASSASSINATION' && p.revealedEvil) ? selectionClass : '',
      leader: p.playerId === leaderId,
      position: seatPosition(p.seatNo, maxPlayers, true, geometry),
    };
  });
}
function formalGeometry(maxPlayers) {
  const radius = maxPlayers <= 6 ? 270 : maxPlayers <= 8 ? 260 : 280;
  const avatarSize = maxPlayers >= 9 ? 84 : 96;
  // Crown protrudes 16rpx above the seat. Below: gap + caption margin + line + clearance.
  const topInset = 24;
  const captionHeight = 4 + 8 + (maxPlayers >= 9 ? 30 : maxPlayers === 8 ? 32 : 34);
  return { radius, avatarSize, centerTop: topInset + radius + avatarSize / 2,
    height: topInset + radius * 2 + avatarSize + captionHeight + 24 };
}
function circularSeatPosition(seatNo, maxPlayers, { radius, centerTop, avatarSize }) {
  // Wider side gaps keep a host badge clear of the next avatar after ownership changes.
  const angles = maxPlayers === 10 ? [0, 35, 70, 110, 145, 180, 215, 250, 290, 325]
    : maxPlayers === 8 ? [0, 42, 90, 138, 180, 222, 270, 318] : null;
  const degrees = angles ? angles[seatNo - 1] : (seatNo - 1) * 360 / maxPlayers;
  const angle = (degrees - 90) * Math.PI / 180;
  return `left:calc(50% + ${(radius * Math.cos(angle)).toFixed(3)}rpx);top:${(centerTop + radius * Math.sin(angle) - avatarSize / 2).toFixed(3)}rpx;`;
}
const LOBBY_ROW_COUNTS = { 5: [2, 3], 6: [3, 3], 7: [3, 4], 8: [4, 4], 9: [3, 3, 3], 10: [3, 4, 3] };

function lobbySeatRows(players, maxPlayers) {
  const bySeat = new Map(players.filter(player => player.seatNo != null).map(player => [player.seatNo, player]));
  let seatNo = 0;
  return (LOBBY_ROW_COUNTS[maxPlayers] || []).map(count => Array.from({ length: count }, () => {
    seatNo++;
    const player = bySeat.get(seatNo);
    return {
      ...player,
      empty: !player,
      seatNo,
      seatLabel: String(seatNo).padStart(2, '0') + ' 号',
      initial: player?.isBot ? '机' : player ? initial(player.nickname) : '+',
    };
  }));
}

function lobbyStatus(room, seatedCount) {
  if (seatedCount === room.maxPlayers) return '所有玩家已入座';
  if (room.currentPlayers < room.maxPlayers)
    return `等待 ${room.maxPlayers - room.currentPlayers} 人加入 · 点击空座换座`;
  return '仍有玩家未入座 · 点击空座入座';
}

function logs(timeline, players, replay = false) {
  const byId = Object.fromEntries(players.map((p) => [p.playerId, p]));
  const label = (id) =>
    byId[id] ? `${byId[id].seatNo} ${byId[id].nickname}` : String(id);
  return (timeline.proposals || []).map((p) => {
    const bundle = (timeline.missions || []).find(
      (m) => (m.mission || m).approvedProposalId === p.proposalId,
    );
    const mission = bundle && (bundle.mission || bundle);
    const lady =
      replay &&
      mission &&
      (timeline.ladyActions || []).find(
        (a) => a.sequenceNo + 1 === mission.missionNo,
      );
    return {
      ...p,
      teamText: p.teamPlayerIds.map(label).join(' · '),
      teamSeatText: (p.teamSeatNos || p.teamPlayerIds.map(id => byId[id]?.seatNo)).filter(Number.isInteger).join(' · '),
      leaderText: `${p.leaderSeatNo ?? byId[p.leaderPlayerId]?.seatNo ?? ''} 号 · ${p.leaderNickname || byId[p.leaderPlayerId]?.nickname || ''}`,
      resolved: p.status === 'APPROVED' || p.status === 'REJECTED',
      approveText: p.votes
        .filter((v) => v.choice === 'APPROVE')
        .map((v) => v.seatNo)
        .join(' '),
      rejectText: p.votes
        .filter((v) => v.choice === 'REJECT')
        .map((v) => v.seatNo)
        .join(' '),
      statusText: p.forced ? '强制发车' : {
        VOTING: '等待全员投票',
        APPROVED: '组队通过',
        REJECTED: '组队未通过',
      }[p.status],
      mission,
      missionCards: p.status === 'APPROVED' ? resultCards(mission) : [],
      actions:
        replay && bundle
          ? (bundle.actions || []).map((a) => ({
              ...a,
              playerText:
                label(a.gamePlayerId) +
                '（' +
                (byId[a.gamePlayerId]?.roleName || '') +
                '）',
            }))
          : [],
      ladyText: lady
        ? label(lady.holderGamePlayerId) +
          ' → ' +
          label(lady.targetGamePlayerId) +
          '：' +
          ({ GOOD: '正义阵营', EVIL: '邪恶阵营' }[lady.resultAlignment] || '')
        : '',
    };
  });
}
// The replay mapper remains complete. Only live history excludes unfinished proposals/tasks.
function liveLogs(timeline, players) {
  return logs(timeline, players).filter(entry => entry.resolved).map(entry => ({
    ...entry,
    mission: entry.mission && ['SUCCESS', 'FAILED'].includes(entry.mission.status)
      ? entry.mission : null,
  }));
}
function finishedIdentities(identities = []) {
  return identities.slice().sort((a, b) => a.seatNo - b.seatNo).map(player => ({
    ...player,
    initial: player.isBot ? '机' : initial(player.nickname),
    seatLabel: player.seatNo + '号',
    roleClass: player.roleCode === 'MERLIN' ? 'role-merlin' : player.roleCode === 'PERCIVAL' ? 'role-percival' : '',
  }));
}
function finishedGroups(identities = [], winner) {
  const players = finishedIdentities(identities);
  const order = winner === 'EVIL' ? ['EVIL', 'GOOD'] : ['GOOD', 'EVIL'];
  return order.map(alignment => {
    const group = players.filter(player => player.alignment === alignment);
    return {
      alignment,
      title: alignment === 'GOOD' ? '正义阵营' : '邪恶阵营',
      tone: alignment === 'GOOD' ? 'settlement-good' : 'settlement-evil',
      columns: group.length <= 4 ? group.length : 3,
      players: group,
    };
  });
}
function settlement(game, timeline, endedText = '房主已结束本局') {
  const tone = game.finishReason === 'HOST_ENDED' ? 'ended' : { GOOD: 'good', EVIL: 'evil' }[game.winner] || 'ended';
  const merlinSeat = game.identities?.find(player => player.roleCode === 'MERLIN')?.seatNo;
  const reason = game.finishReason;
  let reasonText = FINISH[reason] || reason || '';
  if (reason === 'THREE_FAILED_MISSIONS') reasonText = '破坏三次任务';
  if (merlinSeat && ['MERLIN_ASSASSINATED', 'EARLY_MERLIN_ASSASSINATED'].includes(reason))
    reasonText = '刺杀（' + merlinSeat + '号梅林）成功';
  if (merlinSeat && ['ASSASSINATION_MISSED', 'EARLY_ASSASSINATION_MISSED'].includes(reason))
    reasonText = '刺杀失败（梅林：' + merlinSeat + '号）';
  const summary = { tone, title: { good: '亚瑟的忠臣获胜', evil: '莫德雷德的爪牙获胜' }[tone] || endedText, reasonText };
  if (!Array.isArray(timeline?.missions) || (timeline.gameId != null && timeline.gameId !== game.gameId)) return summary;
  const results = new Map(timeline.missions.map(entry => {
    const mission = entry.mission || entry;
    return [mission.missionNo, mission.status];
  }));
  const rounds = Array.from({ length: 5 }, (_, index) => {
    const status = results.get(index + 1);
    if (status === 'SUCCESS') return { number: index + 1, tone: 'success', label: '成功' };
    if (status === 'FAILED') return { number: index + 1, tone: 'failed', label: '失败' };
    return { number: index + 1, tone: 'pending', label: '未执行' };
  });
  return { ...summary, rounds };
}
function missionDetail(timeline, players, missionNo) {
  if (!timeline || !Number.isInteger(missionNo) || missionNo < 1 || missionNo > 5) return null;
  const bundle = (timeline.missions || []).find(value => (value.mission || value).missionNo === missionNo);
  const mission = bundle && (bundle.mission || bundle);
  if (!mission || !['SUCCESS', 'FAILED'].includes(mission.status)) return null;
  const proposal = (timeline.proposals || []).find(value => value.proposalId === mission.approvedProposalId &&
    value.status === 'APPROVED' && value.missionNo === missionNo);
  if (!proposal) return null;
  const cards = resultCards(mission);
  if (!cards.length) return null;
  const view = logs({ proposals: [proposal], missions: [mission] }, players)[0];
  // Explicit public display fields only: never pass participant actions or Lady results to the overlay.
  return { missionNo, proposalId: proposal.proposalId, proposalNo: proposal.proposalNo,
    leaderText: view.leaderText, teamSeatText: view.teamSeatText, approveText: view.approveText,
    rejectText: view.rejectText, status: mission.status,
    ...(proposal.forced ? { forced: true } : {}),
    ...(proposal.dark || proposal.forced ? { dark: !!proposal.dark, approveCount: proposal.approveCount, rejectCount: proposal.rejectCount } : {}),
    cards: cards.map(({ index, type }) => ({ index, type })) };
}
const RULES_TEXT = '5–10 人 · 后端自动裁定。队长选人，普通提案经全员严格过半同意后执行；同一任务的第 3 或第 5 次提案按本局设置免投票直接执行。正义只能出成功，邪恶可出成功或失败。三个任务失败时邪恶获胜；三个任务成功后刺杀梅林决定胜负。刺客可提前刺杀，梅林也可提前交牌，交牌时邪恶获胜。进入刺杀后所有邪恶身份公开，不能返回任务，刺中梅林邪恶胜，否则正义胜。7 人以上第 4 任务需 2 张失败票。仅 10 人局在第 2/3/4 任务后使用湖中仙女。梅林看不到莫德雷德；派西维尔看到梅林/莫甘娜；刺杀前奥伯伦与邪恶同伴互不可见。';
function showRules() {
  wx.showModal({
    title: '规则与角色说明',
    content: RULES_TEXT,
    showCancel: false,
  });
}
module.exports = {
  RULES_TEXT,
  ROLE_CONFIGS,
  ROLE_MARKS,
  roleConfig,
  lobbyStatus,
  ROLE_NAMES,
  FINISH,
  rules,
  initial,
  dateText,
  historyItem,
  seatPosition,
  privateKnowledge,
  identityMark,
  canStartEarlyAssassination,
  canMerlinSurrender,
  MERLIN_SURRENDER_CONFIRMATION,
  revealedEvilIdentities,
  revealedEvilMark,
  assassinationPlayerState,
  assassinationTarget,
  assassinationText,
  rejectionState,
  isRevealedEvil,
  privateVisiblePlayer,
  actionDone,
  seats,
  lobbySeatRows,
  formalGeometry,
  logs,
  liveLogs,
  finishedIdentities,
  finishedGroups,
  settlement,
  missionDetail,
  showRules,
};
