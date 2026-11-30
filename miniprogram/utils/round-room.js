const ui = require('./presentation');

const ACTIVE_PHASES = ['TEAM_BUILDING', 'TEAM_VOTING', 'MISSION_EXECUTING', 'ASSASSINATION', 'LADY_OF_LAKE'];
const TITLES = {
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
  const seats = choice => (result.votes || []).filter(vote => vote.choice === choice).map(vote => vote.seatNo).join(' · ');
  return { missionNo, proposalNo, approved, approveCount, rejectCount, dark,
    ...(dark ? {} : { approveText: seats('APPROVE'), rejectText: seats('REJECT') }) };
}

function voteIndex({ missionNo, proposalNo }) { return missionNo * 100 + proposalNo; }

function shouldShowVote(game, previous, result) {
  if (!result) return false;
  const sameProposal = game.missionNo === result.missionNo && game.proposalNo === result.proposalNo;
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

function scene({ game, players, isLeader, room, rule, missions, dark, special, vote, mission, proposal }) {
  if (!game) return null;
  const count = game.playerCount || room.maxPlayers;
  const phase = game.phase;
  const missionNo = vote?.missionNo ?? mission?.missionNo ?? game.missionNo;
  const showingResult = !!(vote || mission);
  const proposalNo = vote?.proposalNo ?? proposal?.proposalNo ?? game.proposalNo;
  const lead = proposal ? players.find(p => p.playerId === proposal.leaderPlayerId || p.seatNo === proposal.leaderSeatNo)
    : players.find(p => p.leader);
  const size = showingResult ? rule.teamSizes[missionNo - 1] : game.requiredTeamSize;
  const team = proposal ? players.filter(p => (proposal.teamPlayerIds || []).includes(p.playerId)) : players.filter(p => p.selected);
  const ids = new Set(team.map(p => p.playerId));
  const roundPlayers = showingResult ? players.map(p => ({
    ...p, leader: p.playerId === lead?.playerId, selected: ids.has(p.playerId),
    selectionClass: ids.has(p.playerId) ? 'selected-team' : '',
    actionDone: !!vote, disabled: false,
  })) : players;
  const completed = (ids, didAct) => {
    const submitted = new Set(ids || []);
    if (didAct && room.myPlayerId != null) submitted.add(room.myPlayerId);
    return submitted.size;
  };
  const summary = vote ? `已投票 ${vote.approveCount + vote.rejectCount} / ${count}`
    : mission ? '' : phase === 'TEAM_VOTING' ? `已投票 ${Math.max(game.voteCount || 0, completed(game.votedPlayerIds, game.hasVoted))} / ${count}`
      : phase === 'MISSION_EXECUTING' ? `任务进行中 · ${completed(game.missionSubmittedPlayerIds, game.hasSubmittedMission)} / ${size} 已完成`
        : phase === 'TEAM_BUILDING' ? (isLeader ? '点击头像选择队员' : '等待队长提名') : '';
  let title = vote ? '投票结果' : mission ? '任务结果' : TITLES[phase];
  if (showingResult || ['TEAM_BUILDING', 'TEAM_VOTING', 'MISSION_EXECUTING'].includes(phase))
    title = `第 ${missionNo} 轮 · ${title}`;
  const forced = !showingResult && ['TEAM_BUILDING', 'TEAM_VOTING'].includes(phase)
    && game.proposalNo === game.maxRejections && [3, 5].includes(game.maxRejections);
  return { dark, title, forced, subtitle: room.roomCode ? `房间 ${room.roomCode} · ${count} 人局` : `${count} 人局`,
    players: roundPlayers, slots: Array.from({ length: size || 0 }, (_, index) => ({ index, seatNo: team[index]?.seatNo })),
    selectedCount: team.length, size, proposalTitle: `第 ${missionNo} 轮 · 第 ${proposalNo} 次提名`,
    leaderName: lead ? `${lead.seatNo} 号 · ${lead.nickname}` : '',
    special: showingResult ? null : special, summary,
    track: rule.teamSizes.map((teamSize, index) => {
      const number = index + 1;
      const record = (missions || []).find(item => (item.mission || item).missionNo === number);
      const state = mission?.missionNo === number ? mission.status : (record?.mission || record)?.status;
      const tone = state === 'SUCCESS' ? 'success' : state === 'FAILED' ? 'failed'
        : number === missionNo ? 'current' : 'pending';
      return { number, teamSize, tone, twoFails: number === 4 && rule.fourth === 2 };
    }),
  };
}

module.exports = { ACTIVE_PHASES, isDarkVote, voteTotals, voteResult, voteIndex, shouldShowVote,
  publicTimeline, playersForRound, scene };
