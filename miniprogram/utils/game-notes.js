const LIMIT = 10000;
const notes = new Map();
let lease;
let nextLease = 0;

function key(gameId, myPlayerId) {
  return gameId != null && myPlayerId != null ? JSON.stringify([gameId, myPlayerId]) : '';
}

function open(scope) {
  lease = { id: ++nextLease, scope };
  return lease.id;
}
function close(id) {
  if (lease?.id === id) lease = undefined;
}
function read(id) {
  return lease?.id === id ? notes.get(lease.scope) || '' : '';
}
function write(id, value) {
  if (lease?.id !== id) return false;
  if (value) notes.set(lease.scope, value.slice(0, LIMIT));
  else notes.delete(lease.scope);
  return true;
}
function discard(scope) {
  notes.delete(scope);
  if (lease?.scope === scope) lease = undefined;
}
function clear() {
  notes.clear();
  lease = undefined;
}
function reconcileRoom(room) {
  const current = room?.status === 'PLAYING' ? key(room.currentGameId, room.myPlayerId) : '';
  for (const scope of notes.keys()) if (scope !== current) discard(scope);
  if (lease && lease.scope !== current) discard(lease.scope);
}
function insert(value, text, start, end) {
  const at = Number.isInteger(start) && start >= 0 && start <= value.length ? start : value.length;
  const to = Number.isInteger(end) && end >= at && end <= value.length ? end : at;
  const chunk = text.slice(0, LIMIT - value.length + to - at);
  return { value: value.slice(0, at) + chunk + value.slice(to), cursor: at + chunk.length };
}
function proposalText(game, room, timeline) {
  if (!game || !room || (timeline?.gameId != null && timeline.gameId !== game.gameId)) return null;
  const { missionNo, proposalNo, leaderPlayerId, phase } = game;
  let ids;
  if (phase === 'TEAM_BUILDING') {
    const draft = game.teamDraft;
    if (draft?.nominated && draft.gameId === game.gameId && draft.missionNo === missionNo &&
        draft.proposalNo === proposalNo && draft.leaderPlayerId === leaderPlayerId)
      ids = draft.nominatedPlayerIds;
  } else if (phase === 'TEAM_VOTING' || phase === 'MISSION_EXECUTING') {
    const status = phase === 'TEAM_VOTING' ? 'VOTING' : 'APPROVED';
    const proposal = timeline?.proposals?.find(p => p.missionNo === missionNo && p.proposalNo === proposalNo &&
      p.leaderPlayerId === leaderPlayerId && p.status === status);
    ids = proposal?.teamPlayerIds || game.selectedPlayerIds;
  }
  if (!ids?.length || ids.length !== game.requiredTeamSize || new Set(ids).size !== ids.length) return null;
  const seats = new Map(room.players.map(p => [p.playerId, p.seatNo]));
  const leader = seats.get(leaderPlayerId);
  const team = ids.map(id => seats.get(id));
  if (!Number.isInteger(leader) || !team.every(Number.isInteger)) return null;
  const teamText = '提名：' + team.sort((a, b) => a - b).join('、') + '号';
  return { team: teamText, full: '第' + missionNo + '轮 · 第' + proposalNo + '次提案\n队长：' + leader + '号\n' + teamText };
}

module.exports = { LIMIT, key, open, close, read, write, discard, clear, reconcileRoom, insert, proposalText };
