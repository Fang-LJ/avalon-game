const ui = require('./presentation');

const ACTIVE_PHASES = ['TEAM_BUILDING', 'TEAM_VOTING', 'MISSION_EXECUTING', 'ASSASSINATION', 'LADY_OF_LAKE'];
const TITLES = {
  ROLE_CONFIRM: '身份揭晓',
  TEAM_BUILDING: '提名阶段', TEAM_VOTING: '组队投票', MISSION_EXECUTING: '执行任务',
  ASSASSINATION: '刺杀梅林', LADY_OF_LAKE: '湖中仙女',
};

function isDarkVote(room, game, fallback = false) {
  const mode = game?.voteMode ?? room?.voteMode;
  if (mode === 'OPEN' || mode === 'PUBLIC') return false;
  return fallback || mode === 'DARK' || mode === 'SECRET';
}

function voteTotals(votes = []) {
  return {
    approveCount: votes.filter(vote => vote.choice === 'APPROVE').length,
    rejectCount: votes.filter(vote => vote.choice === 'REJECT').length,
  };
}

function voteResult(result, dark) {
  if (!result || !Number.isInteger(result.missionNo) || !Number.isInteger(result.proposalNo)) return null;
  const { approveCount, rejectCount } = Number.isInteger(result.approveCount) && Number.isInteger(result.rejectCount)
    ? result : voteTotals(result.votes);
  if (!Number.isInteger(approveCount) || !Number.isInteger(rejectCount) || approveCount < 0 || rejectCount < 0 || approveCount + rejectCount === 0) return null;
  const { missionNo, proposalNo, approved } = result;
  const forced = result.forced === true;
  const seats = choice => (result.votes || []).filter(vote => vote.choice === choice).map(vote => vote.seatNo).join(' · ');
  return { missionNo, proposalNo, approved, approveCount, rejectCount, dark, ...(forced ? { forced } : {}),
    ...(dark || forced ? {} : { approveText: seats('APPROVE'), rejectText: seats('REJECT') }) };
}

function voteIndex({ missionNo, proposalNo }) { return missionNo * 100 + proposalNo; }

function shouldShowVote(game, previous, result) {
  if (!result) return false;
  const sameProposal = game.missionNo === result.missionNo && game.proposalNo === result.proposalNo;
  if (result.forced) return game.phase !== 'FINISHED' && previous?.gameId === game.gameId && voteIndex(result) >= voteIndex(previous);
  if (sameProposal && game.phase === 'TEAM_VOTING') return false;
  if (previous?.gameId === game.gameId && voteIndex(result) >= voteIndex(previous)) return true;
  return sameProposal && game.phase === 'MISSION_EXECUTING' ||
    !result.approved && game.missionNo === result.missionNo && game.proposalNo === result.proposalNo + 1;
}

function publicTimeline(timeline, dark) {
  if (!dark) return timeline;
  return { ...timeline, proposals: (timeline.proposals || []).map(({ votes, approveText, rejectText, ...proposal }) => ({
    ...proposal,
    ...(Number.isInteger(proposal.approveCount) && Number.isInteger(proposal.rejectCount) ? {} : voteTotals(votes)),
    votes: [], dark: true,
  })) };
}

function playersForRound(players, selected, game) {
  const phase = game.phase;
  const selection = phase === 'ASSASSINATION' ? 'selected-assassination' :
    phase === 'LADY_OF_LAKE' ? 'selected-lady' : 'selected-team';
  return players.filter(p => p.seatNo != null).sort((a, b) => a.seatNo - b.seatNo).map(player => {
    const chosen = selected.includes(player.playerId) && !(phase === 'ASSASSINATION' && player.revealedEvil);
    return {
      ...ui.privateKnowledge(player), initial: player.isBot ? '机' : ui.initial(player.nickname),
      seatLabel: String(player.seatNo).padStart(2, '0'), selected: chosen,
      selectionClass: chosen ? selection : '', leader: player.playerId === game.leaderPlayerId,
      lady: game.ladyEnabled !== false && (game.ladyHolderPlayerId != null && player.playerId === game.ladyHolderPlayerId ||
        game.ladyHolderSeatNo != null && player.seatNo === game.ladyHolderSeatNo),
    };
  });
}

function mergeActionProgress(previous, game) {
  if (!previous || previous.gameId !== game.gameId || previous.phase !== game.phase ||
      previous.missionNo !== game.missionNo || previous.proposalNo !== game.proposalNo) return game;
  if (game.phase === 'TEAM_VOTING') return { ...game,
    ...(Array.isArray(previous.votedPlayerIds) || Array.isArray(game.votedPlayerIds)
      ? { votedPlayerIds: [...new Set([...(previous.votedPlayerIds || []), ...(game.votedPlayerIds || [])])] } : {}),
    hasVoted: previous.hasVoted === true || game.hasVoted === true,
    ...(Number.isInteger(previous.voteCount) || Number.isInteger(game.voteCount)
      ? { voteCount: Math.max(previous.voteCount || 0, game.voteCount || 0) } : {}),
  };
  if (game.phase === 'MISSION_EXECUTING') return { ...game,
    ...(Array.isArray(previous.missionSubmittedPlayerIds) || Array.isArray(game.missionSubmittedPlayerIds)
      ? { missionSubmittedPlayerIds: [...new Set([...(previous.missionSubmittedPlayerIds || []), ...(game.missionSubmittedPlayerIds || [])])] } : {}),
    hasSubmittedMission: previous.hasSubmittedMission === true || game.hasSubmittedMission === true,
  };
  return game;
}

function actionProgress(game, players, myPlayerId, completedPhase = '', expectedTeam) {
  const phase = completedPhase || game.phase;
  const voting = phase === 'TEAM_VOTING';
  if (!voting && phase !== 'MISSION_EXECUTING') return null;
  const teamIds = expectedTeam || game.selectedPlayerIds || [];
  const eligible = players.filter(p => Number.isInteger(p.seatNo) &&
    (voting || teamIds.includes(p.playerId)));
  const total = (voting ? game.playerCount : expectedTeam?.length || game.requiredTeamSize) || eligible.length;
  const done = new Set(eligible.filter(p => !!completedPhase ||
    ui.actionDone(game, { playerId: p.playerId, me: myPlayerId != null ? p.playerId === myPlayerId : p.me }))
    .map(p => p.playerId));
  if (completedPhase) return { done, complete: true, label: voting ? '投票已完成' : '任务已完成', value: `${total} / ${total}` };

  const hasIds = Array.isArray(voting ? game.votedPlayerIds : game.missionSubmittedPlayerIds);
  const hasVoteCount = voting && Number.isInteger(game.voteCount);
  if (!hasIds && !hasVoteCount)
    return { done, complete: false, label: voting ? '已确认投票' : '已确认出牌', value: `${done.size} / ${total}` };
  const count = hasVoteCount ? Math.max(done.size, Math.min(total, game.voteCount)) : done.size;
  const remaining = Math.max(0, total - count);
  const exact = hasIds && eligible.length === total && count === done.size;
  let value = `${remaining} / ${total}`;
  if (exact && remaining > 0 && remaining <= 4) {
    const seats = eligible.filter(p => !done.has(p.playerId)).map(p => p.seatNo).sort((a, b) => a - b);
    value = seats.length === 1 ? `${seats[0]} 号` : seats.join(' · ');
  }
  return { done, complete: false, label: voting ? '未投票' : '未做任务', value };
}

function rememberActionBoard(game, scene, previous) {
  if (!scene || !['TEAM_VOTING', 'MISSION_EXECUTING'].includes(game.phase)) return previous;
  return { gameId: game.gameId, phase: game.phase, scene,
    proposal: { missionNo: game.missionNo, proposalNo: game.proposalNo, leaderPlayerId: game.leaderPlayerId,
      leaderSeatNo: game.leaderSeatNo, leaderNickname: game.leaderNickname,
      teamPlayerIds: [...(game.selectedPlayerIds || [])] } };
}

function completionContext({ game, room, rule, timeline, vote, mission, previous }) {
  const result = vote || mission;
  if (!result || (timeline.gameId != null && timeline.gameId !== game.gameId)) return null;
  const phase = vote ? 'TEAM_VOTING' : 'MISSION_EXECUTING';
  const missionRecord = mission && (timeline.missions || []).find(m => m.missionNo === mission.missionNo);
  const proposals = timeline.proposals || [];
  const recorded = proposals.find(p => p.missionNo === result.missionNo &&
    (vote ? p.proposalNo === vote.proposalNo : missionRecord?.approvedProposalId
      ? p.proposalId === missionRecord.approvedProposalId : p.status === 'APPROVED'));
  const prior = previous?.gameId === game.gameId && previous.phase === phase &&
    previous.proposal.missionNo === result.missionNo &&
    (vote ? previous.proposal.proposalNo === vote.proposalNo :
      !recorded || previous.proposal.proposalNo === recorded.proposalNo) ? previous : null;
  const proposal = recorded || prior?.proposal;
  const teamSize = rule.teamSizes[result.missionNo - 1];
  const resultTotal = vote ? vote.approveCount + vote.rejectCount : mission.successCount + mission.failCount;
  if (!proposal || !teamSize || new Set(proposal.teamPlayerIds || []).size !== teamSize ||
      !(proposal.leaderPlayerId || proposal.leaderSeatNo) ||
      resultTotal !== (vote ? game.playerCount || room.maxPlayers : teamSize)) return null;
  return {
    proposal, snapshot: prior?.scene,
    key: `${game.gameId}:${result.missionNo}:${proposal.proposalNo}:${vote?.forced ? 'forced' : vote ? 'vote' : 'mission'}`,
  };
}

function roleConfirmationProgress(game, players) {
  if (game?.phase !== 'ROLE_CONFIRM' || !Number.isInteger(game.confirmedCount)) return null;
  const total = game.playerCount;
  const count = total - game.confirmedCount;
  if (!Number.isInteger(count) || count < 1 || count > total) return null;
  const known = new Set(game.confirmedPlayerIds || []);
  const seated = players.filter(player => Number.isInteger(player.seatNo));
  const remaining = seated.filter(player => !known.has(player.playerId));
  const seats = count <= 4 && seated.length === total && remaining.length === count && Array.isArray(game.confirmedPlayerIds)
    ? remaining.map(player => player.seatNo).sort((a, b) => a - b) : [];
  return { total, count, seats };
}

function ladyHistory(game, timeline, viewerId) {
  if (!game?.ladyEnabled || !game.ladyHolderSeatNo) return null;
  const currentSeat = game.ladyHolderSeatNo;
  const used = Number.isInteger(game.ladyUsedCount) && game.ladyUsedCount >= 0 ? game.ladyUsedCount : null;
  const transfers = (timeline.ladyActions || []).slice().sort((a, b) => a.sequenceNo - b.sequenceNo);
  const complete = used !== null && transfers.length === used && transfers.every((item, index) =>
    item.sequenceNo === index + 1 && item.holderSeatNo && item.targetSeatNo &&
    (index === 0 || item.holderSeatNo === transfers[index - 1].targetSeatNo)) &&
    (used === 0 || transfers.at(-1).targetSeatNo === currentSeat);
  if (!complete) return { currentSeat, used, unsynced: true, actions: [], path: [] };
  const privateBySequence = new Map((timeline.myLadyInspections || [])
    .filter(item => item.holderPlayerId === viewerId)
    .map(item => [item.sequenceNo, item]));
  const actions = transfers.map(item => {
      const inspection = privateBySequence.get(item.sequenceNo);
      const alignment = inspection && inspection.targetPlayerId === item.targetPlayerId ? inspection.resultAlignment : '';
      const result = alignment === 'EVIL' ? '红方' : alignment === 'GOOD' ? '蓝方' : '';
      return { sequenceNo: item.sequenceNo, missionNo: item.missionNo,
        holderSeatNo: item.holderSeatNo, targetSeatNo: item.targetSeatNo,
        result, tone: alignment === 'EVIL' ? 'evil' : 'good' };
    });
  const path = actions.length ? [actions[0].holderSeatNo, ...actions.map(item => item.targetSeatNo)] : [game.ladyHolderSeatNo];
  return { actions, path, currentSeat, used, unsynced: false };
}

function scene({ game, players, isLeader, room, rule, missions, dark, special, vote, mission, proposal, snapshot, roleProgress }) {
  if (!game) return null;
  const count = game.playerCount || room.maxPlayers;
  const result = vote || mission;
  const showingResult = !!result;
  if (showingResult && !proposal) return {
    dark, spectator: room.memberMode === 'SPECTATOR', title: '正在同步对局结果', players: [], track: [],
    subtitle: room.roomCode ? `房间 ${room.roomCode} · ${count} 人局` : `${count} 人局`,
    special: { title: '正在同步提案记录', text: '请稍候' },
  };
  const phase = vote?.forced || mission ? 'MISSION_EXECUTING' : vote ? 'TEAM_VOTING' : game.phase;
  const spectator = room.memberMode === 'SPECTATOR';
  const revealing = phase === 'ROLE_CONFIRM';
  const missionNo = result?.missionNo ?? game.missionNo;
  const proposalNo = proposal?.proposalNo ?? game.proposalNo;
  const boardPlayers = snapshot?.players || players;
  const lead = proposal ? boardPlayers.find(p => p.playerId === proposal.leaderPlayerId || p.seatNo === proposal.leaderSeatNo)
    : boardPlayers.find(p => p.leader);
  const size = showingResult ? rule.teamSizes[missionNo - 1] : game.requiredTeamSize;
  const team = proposal ? boardPlayers.filter(p => proposal.teamPlayerIds.includes(p.playerId)) : boardPlayers.filter(p => p.selected);
  const teamIds = new Set(team.map(p => p.playerId));
  const progress = vote?.forced ? null : actionProgress(game, boardPlayers, room.myPlayerId,
    showingResult ? phase : '', proposal?.teamPlayerIds);
  const roundPlayers = boardPlayers.map(p => {
    if (spectator && revealing) return { ...p, leader: false, lady: false, selected: false, selectionClass: '' };
    if (!showingResult) return { ...p, actionDone: progress?.done.has(p.playerId) || false };
    // A current assassination snapshot can contain newly exposed identities.
    const visible = !snapshot && p.revealedEvil ? { markType: '', markText: '', markClass: '' } : {};
    return { ...p, ...visible, revealedEvil: false,
      leader: p.playerId === lead?.playerId, selected: teamIds.has(p.playerId),
      selectionClass: teamIds.has(p.playerId) ? 'selected-team' : '',
      actionDone: progress?.done.has(p.playerId) || false, disabled: true };
  });
  const label = TITLES[phase];
  const title = ['TEAM_BUILDING', 'TEAM_VOTING', 'MISSION_EXECUTING'].includes(phase)
    ? `第 ${missionNo} 轮 · ${label}` : label;
  const forced = vote?.forced === true || phase === 'TEAM_BUILDING' && ui.rejectionState(game).forced;
  const leaderName = proposal?.leaderSeatNo && proposal?.leaderNickname
    ? `${proposal.leaderSeatNo} 号 · ${proposal.leaderNickname}` :
    lead ? `${lead.seatNo} 号 · ${lead.nickname}` : '';
  const activeProposal = ['TEAM_BUILDING', 'TEAM_VOTING', 'MISSION_EXECUTING'].includes(phase);
  return { dark, title, forced, spectator, revealing, roleProgress, subtitle: room.roomCode ? `房间 ${room.roomCode} · ${count} 人局` : `${count} 人局`,
    players: roundPlayers, slots: Array.from({ length: size || 0 }, (_, index) => ({ index, seatNo: team[index]?.seatNo })),
    selectedCount: team.length, size, proposalTitle: `第 ${missionNo} 轮 · 第 ${proposalNo} 次提名`,
    leaderName, special: showingResult ? null : special,
    progress: progress && { label: progress.label, value: progress.value, complete: progress.complete },
    summary: !spectator && phase === 'TEAM_BUILDING' ? (isLeader ? '点击头像选择队员' : forced ? '等待队长确认发车' : '等待队长提名') : '',
    track: snapshot?.track || rule.teamSizes.map((teamSize, index) => {
      const number = index + 1;
      const record = (missions || []).find(item => (item.mission || item).missionNo === number);
      const state = activeProposal && number >= missionNo ? null : (record?.mission || record)?.status;
      const tone = state === 'SUCCESS' ? 'success' : state === 'FAILED' ? 'failed'
        : number === missionNo ? 'current' : 'pending';
      return { number, teamSize, tone, twoFails: number === 4 && rule.fourth === 2 };
    }),
  };
}

module.exports = { ACTIVE_PHASES, isDarkVote, voteTotals, voteResult, voteIndex, shouldShowVote,
  publicTimeline, playersForRound, scene, actionProgress, mergeActionProgress, rememberActionBoard, completionContext, ladyHistory, roleConfirmationProgress };
