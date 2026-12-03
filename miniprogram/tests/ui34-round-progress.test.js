const assert = require('node:assert/strict');
const { test } = require('node:test');
const round = require('../utils/round-room');
const { rules } = require('../utils/presentation');
const transition = require('../utils/round-result-transition');

const players = Array.from({ length: 10 }, (_, index) => ({
  playerId: 201 + index, seatNo: index + 1, nickname: `玩家${index + 1}`,
}));
const room = { myPlayerId: 201, maxPlayers: 10 };
const team = [201, 203, 205, 208, 210];
const game = { gameId: 7, phase: 'TEAM_VOTING', missionNo: 4, proposalNo: 3, playerCount: 10,
  leaderPlayerId: 203, leaderSeatNo: 3, requiredTeamSize: 5, selectedPlayerIds: team, maxRejections: 3 };

test('progress validates player IDs, maps seat numbers, and uses counts when identities are incomplete', () => {
  const votes = { ...game, hasVoted: true, votedPlayerIds: [202, 203, 204, 205, 206, 999], voteCount: 6 };
  const progress = round.actionProgress(votes, players, room.myPlayerId);
  assert.equal(progress.value, '7 · 8 · 9 · 10');
  assert.deepEqual([...progress.done], [201, 202, 203, 204, 205, 206]);
  assert.equal(round.actionProgress({ ...votes, voteCount: 9 }, players, room.myPlayerId).value, '1 / 10');
  assert.equal(round.actionProgress({ ...votes, votedPlayerIds: players.slice(0, 9).map(p => p.playerId) },
    players, room.myPlayerId).value, '10 号');
  assert.equal(round.actionProgress({ ...game, hasVoted: true, voteCount: 9 }, players, room.myPlayerId).value, '1 / 10');
  const legacy = { ...game, hasVoted: true };
  const fallback = round.actionProgress(round.mergeActionProgress(legacy, legacy), players, room.myPlayerId);
  assert.equal(fallback.label, '已确认投票');
  assert.equal(fallback.value, '1 / 10');
});

test('older progress merges only inside one stage and only task members tick', () => {
  const active = { ...game, phase: 'MISSION_EXECUTING', hasSubmittedMission: true, missionSubmittedPlayerIds: [203, 205, 999] };
  const stale = { ...active, hasSubmittedMission: false, missionSubmittedPlayerIds: [203, 202] };
  const merged = round.mergeActionProgress(active, stale);
  const progress = round.actionProgress(merged, players, room.myPlayerId);
  assert.deepEqual([...progress.done], [201, 203, 205]);
  assert.equal(progress.value, '8 · 10');
  const next = { ...stale, proposalNo: 4, missionSubmittedPlayerIds: [] };
  assert.equal(round.mergeActionProgress(active, next), next);
  assert.equal(round.actionProgress({ ...active, phase: 'ASSASSINATION' }, players, room.myPlayerId), null);
});

test('completed scenes use the matching authoritative proposal and cannot infer all ticks from a phase change', () => {
  const rule = rules(10);
  const mission = { missionNo: 4, successCount: 4, failCount: 1, status: 'SUCCESS' };
  const newer = { ...game, missionNo: 5, phase: 'LADY_OF_LAKE', leaderPlayerId: 204 };
  const proposal = { proposalId: 8, missionNo: 4, proposalNo: 3, status: 'APPROVED', leaderPlayerId: 203, teamPlayerIds: team };
  const timeline = { gameId: 7, proposals: [proposal], missions: [{ ...mission, approvedProposalId: 8 }] };
  const context = round.completionContext({ game: newer, room, rule, timeline, mission });
  assert.equal(context.key, '7:4:3:mission');
  const result = round.scene({ game: newer, players, rule, room, mission, proposal: context.proposal, missions: timeline.missions });
  assert.equal(result.leaderName, '3 号 · 玩家3');
  assert.equal(result.progress.value, '5 / 5');
  assert.deepEqual(result.players.filter(p => p.actionDone).map(p => p.playerId), team);
  assert.equal(round.completionContext({ game: newer, room, rule, timeline: { gameId: 7 }, mission }), null);
  assert.equal(round.completionContext({ game: newer, room, rule, timeline: { ...timeline, gameId: 77 }, mission }), null);
});

test('identity confirmations display sorted seats only when the IDs and count agree', () => {
  const roleGame = { ...game, phase: 'ROLE_CONFIRM', confirmedCount: 7,
    confirmedPlayerIds: [201, 202, 203, 204, 206, 207, 209] };
  assert.deepEqual(round.roleConfirmationProgress(roleGame, players), { total: 10, count: 3, seats: [5, 8, 10] });
  assert.deepEqual(round.roleConfirmationProgress({ ...roleGame, confirmedPlayerIds: undefined }, players),
    { total: 10, count: 3, seats: [] });
  assert.deepEqual(round.roleConfirmationProgress({ ...roleGame, confirmedCount: 3 }, players.slice(0, 8)),
    { total: 10, count: 7, seats: [] });
  assert.equal(round.roleConfirmationProgress({ ...roleGame, confirmedCount: 10 }, players), null);
});

test('Lady path stays public and only the matching inspection contributes a private row', () => {
  const timeline = {
    ladyActions: [
      { sequenceNo: 2, missionNo: 3, holderSeatNo: 9, targetSeatNo: 7, targetPlayerId: 207 },
      { sequenceNo: 1, missionNo: 2, holderSeatNo: 2, targetSeatNo: 9, targetPlayerId: 209 },
    ],
    myLadyInspections: [
      { sequenceNo: 1, holderPlayerId: 202, targetPlayerId: 209, resultAlignment: 'EVIL' },
      { sequenceNo: 2, holderPlayerId: 209, targetPlayerId: 207, resultAlignment: 'GOOD' },
    ],
  };
  const state = { ladyEnabled: true, ladyHolderSeatNo: 7, ladyUsedCount: 2 };
  assert.deepEqual(round.ladyHistory(state, timeline, 202).actions.map(p => p.result), ['红方', '']);
  assert.deepEqual(round.ladyHistory(state, timeline, 209).actions.map(p => p.result), ['', '蓝方']);
  assert.deepEqual(round.ladyHistory(state, timeline, 207).actions.map(p => p.result), ['', '']);
  assert.deepEqual(round.ladyHistory(state, timeline, 207).path, [2, 9, 7]);
  assert.deepEqual(round.ladyHistory({ ...state, ladyHolderSeatNo: 2, ladyUsedCount: 0 }, {}, 202).path, [2]);
  assert.equal(round.ladyHistory({ ladyEnabled: false }, timeline, 207), null);
  assert.deepEqual(round.ladyHistory(state, {}, 202),
    { currentSeat: 7, used: 2, unsynced: true, actions: [], path: [] });
  assert.equal(round.ladyHistory({ ...state, ladyUsedCount: 1 }, timeline, 202).unsynced, true);
  assert.equal(round.ladyHistory({ ...state, ladyUsedCount: undefined }, {}, 202).unsynced, true);
});

test('500ms hold starts at paint, ignores duplicate updates and resumes with remaining time', async t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  let render;
  const page = { ...transition, data: { resultVisible: false }, active: true, setData(update, callback) {
    Object.assign(this.data, update);
    if (callback) render = callback;
  } };
  page.paintRoundScene({ sceneResult: 'vote' }, '7:4:3:vote');
  t.mock.timers.tick(1000);
  assert.equal(page.data.resultVisible, false);
  render();
  t.mock.timers.tick(200);
  page.paintRoundScene({ sceneResult: 'vote' }, '7:4:3:vote');
  page.pauseRoundResult();
  page.active = false;
  t.mock.timers.tick(1000);
  assert.equal(page.data.resultVisible, false);
  page.active = true;
  page.paintRoundScene({ sceneResult: 'vote' }, '7:4:3:vote');
  render();
  t.mock.timers.tick(299);
  assert.equal(page.data.resultVisible, false);
  t.mock.timers.tick(1);
  assert.equal(page.data.resultVisible, true);
  page.paintRoundScene({ sceneResult: 'mission' }, '7:4:3:mission');
  assert.equal(page.data.resultVisible, false);
  render();
  t.mock.timers.tick(500);
  assert.equal(page.data.resultVisible, true);
});

test('spectator results time out only when visible and use the current result render', t => {
  t.mock.timers.enable({ apis: ['setTimeout', 'Date'] });
  const closed = [];
  const page = {
    ...transition, active: true, data: { spectator: true, resultVisible: false },
    setData(update, callback) {
      Object.assign(this.data, update);
      callback?.();
    },
    closeSpectatorResult(kind) { closed.push(kind); },
  };

  page.paintRoundScene({ sceneResult: 'vote' }, '7:4:3:vote');
  t.mock.timers.tick(500);
  t.mock.timers.tick(2499);
  assert.deepEqual(closed, []);
  t.mock.timers.tick(1);
  assert.deepEqual(closed, ['vote']);

  page.paintRoundScene({ sceneResult: 'mission' }, '7:4:3:mission');
  t.mock.timers.tick(500);
  t.mock.timers.tick(4000);
  assert.deepEqual(closed, ['vote']);
  page.scheduleSpectatorClose('mission');
  t.mock.timers.tick(2499);
  assert.deepEqual(closed, ['vote']);
  t.mock.timers.tick(1);
  assert.deepEqual(closed, ['vote', 'mission']);

  page.paintRoundScene({ sceneResult: 'vote' }, '7:5:1:vote');
  t.mock.timers.tick(500);
  t.mock.timers.tick(2000);
  page.pauseRoundResult();
  page.paintRoundScene({ sceneResult: 'mission' }, '7:5:1:mission');
  t.mock.timers.tick(500);
  assert.deepEqual(closed, ['vote', 'mission']);

  page.scheduleSpectatorClose('mission');
  page.pauseRoundResult();
  page.active = false;
  t.mock.timers.tick(6000);
  assert.deepEqual(closed, ['vote', 'mission']);
});


test('a displayed spectator result re-arms on foreground only for its own result key', t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'] });
  const closed = [];
  const page = {
    ...transition, active: true, data: { spectator: true, resultVisible: false },
    setData(update, callback) { Object.assign(this.data, update); callback?.(); },
    closeSpectatorResult(kind) { closed.push(kind); },
  };
  page.paintRoundScene({ sceneResult: 'mission', missionResultKey: '7-4' }, '7:4:3:mission');
  t.mock.timers.tick(500);
  page.pauseRoundResult();
  page.active = false;
  t.mock.timers.tick(3000);
  assert.deepEqual(closed, []);
  page.spectatorMissionShownKey = '7-4';
  page.active = true;
  page.paintRoundScene({ sceneResult: 'mission' }, '7:4:3:mission');
  t.mock.timers.tick(2499);
  assert.deepEqual(closed, []);
  t.mock.timers.tick(1);
  assert.deepEqual(closed, ['mission']);
});

test('forced result records only totals and never paints player vote checks', () => {
  const force = { missionNo: 4, proposalNo: 3, approveCount: 10, rejectCount: 0, approved: true, forced: true, votes: [] };
  const vote = round.voteResult(force, false);
  assert.equal(vote.forced, true);
  assert.equal(vote.approveText, undefined);
  const executing = { ...game, phase: 'MISSION_EXECUTING' };
  const proposal = { ...force, teamPlayerIds: team, leaderPlayerId: 203, status: 'APPROVED' };
  const rule = rules(10);
  const context = round.completionContext({ game: executing, room, rule, timeline: { proposals: [proposal] }, vote });
  assert.equal(context.key, '7:4:3:forced');
  const scene = round.scene({ game: executing, room, rule, players, vote, proposal: context.proposal });
  assert.equal(scene.progress, null);
  assert.equal(scene.players.some(p => p.actionDone), false);
  assert.equal(round.shouldShowVote(executing, null, vote), false);
  assert.equal(round.shouldShowVote(executing, { ...game, phase: 'TEAM_BUILDING' }, vote), true);
  assert.equal(round.shouldShowVote({ ...executing, phase: 'FINISHED' }, game, vote), false);
});

for (const spectator of [false, true]) test('forced result auto-closes after 1.5 seconds, spectator=' + spectator, t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'] });
  let closed = 0;
  const page = {
    ...transition, active: true, data: { spectator, resultVisible: false, voteResult: { forced: true } },
    setData(update, callback) { Object.assign(this.data, update); callback?.(); },
    closeVoteResult() { closed++; this.resetRoundResult(); },
  };
  page.paintRoundScene({ sceneResult: 'vote' }, '7:4:3:forced');
  t.mock.timers.tick(500);
  t.mock.timers.tick(700);
  page.paintRoundScene({ sceneResult: 'vote' }, '7:4:3:forced');
  t.mock.timers.tick(799);
  assert.equal(closed, 0);
  t.mock.timers.tick(1);
  assert.equal(closed, 1);
  page.paintRoundScene({ sceneResult: 'vote' }, '7:5:3:forced');
  t.mock.timers.tick(500);
  page.resetRoundResult();
  t.mock.timers.tick(2000);
  assert.equal(closed, 1);
});
