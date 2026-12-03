const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const notes = require('../utils/game-notes');
const roomSource = path.resolve(__dirname, '../pages/room/room.js');

const room = { roomId: 10, currentGameId: 10, status: 'PLAYING', myPlayerId: 91, maxPlayers: 5,
  players: Array.from({ length: 5 }, (_, i) => ({ playerId: 91 + i, seatNo: i + 1 })) };
const game = { gameId: 10, missionNo: 2, proposalNo: 3, leaderPlayerId: 93, requiredTeamSize: 3,
  selectedPlayerIds: [93, 95, 91], phase: 'TEAM_BUILDING' };
function page(api = {}) {
  let definition;
  const launches = [];
  vm.runInNewContext(fs.readFileSync(roomSource, 'utf8'), {
    Page: def => { definition = def; },
    require: name => name === '../../services/avalon' ? api : ['../../services/auth', '../../utils/socket'].includes(name) ? {}
      : require(path.resolve(path.dirname(roomSource), name)),
    wx: { reLaunch: value => launches.push(value) },
  });
  return { ...definition, active: true, launches, data: { ...definition.data, board: true, roomId: 10, room, game },
    setData(update) { Object.assign(this.data, update); },
    refreshAfterMutation() { this.refreshed = true; },
  };
}
test.afterEach(() => notes.clear());

test('notes are isolated by viewer and game and an old lease cannot restore closed notes', () => {
  const a = notes.key(10, 91), spectator = notes.key(10, 101), next = notes.key(11, 91);
  const first = notes.open(a);
  assert.equal(notes.write(first, '1号保3号\n'), true);
  notes.close(first);
  assert.equal(notes.write(first, 'late'), false);
  const second = notes.open(spectator);
  assert.equal(notes.read(second), '');
  notes.write(second, '观战者私人笔记');
  const reopened = notes.open(a);
  assert.equal(notes.read(reopened), '1号保3号\n');
  notes.discard(a);
  assert.equal(notes.write(reopened, 'late again'), false);
  assert.equal(notes.read(notes.open(spectator)), '观战者私人笔记');
  assert.equal(notes.read(notes.open(next)), '');
  notes.reconcileRoom(null);
  assert.equal(notes.read(notes.open(spectator)), '');
});

test('safe cursor insertion and end fallback preserve text and respect the length cap', () => {
  assert.deepEqual(notes.insert('1号3号', '保', 2), { value: '1号保3号', cursor: 3 });
  assert.deepEqual(notes.insert('1号保3号', '踩', 2, 3), { value: '1号踩3号', cursor: 3 });
  assert.equal(notes.insert('1号', '\n', -1).value, '1号\n');
  assert.equal(notes.insert('x'.repeat(notes.LIMIT), '保', 1, 2).value.length, notes.LIMIT);
});

test('public proposal uses the exact round and rejects private draft picks and stale proposals', () => {
  const draft = { gameId: 10, missionNo: 2, proposalNo: 3, leaderPlayerId: 93,
    selectedPlayerIds: [92, 93, 94], nominatedPlayerIds: [93, 95, 91], nominated: false };
  assert.equal(notes.proposalText({ ...game, teamDraft: draft }, room), null);
  const expected = { full: '第2轮 · 第3次提案\n队长：3号\n提名：1、3、5号', team: '提名：1、3、5号' };
  assert.deepEqual(notes.proposalText({ ...game, teamDraft: { ...draft, nominated: true } }, room), expected);
  assert.equal(notes.proposalText({ ...game, proposalNo: 4, teamDraft: { ...draft, nominated: true } }, room), null);
  assert.deepEqual(notes.proposalText({ ...game, phase: 'TEAM_VOTING' }, room), expected);
  assert.deepEqual(notes.proposalText({ ...game, phase: 'MISSION_EXECUTING' }, room), expected);
  assert.equal(notes.proposalText({ ...game, phase: 'LADY_OF_LAKE' }, room), null);
  assert.equal(notes.proposalText({ ...game, phase: 'ASSASSINATION' }, room), null);
});

test('observers can reopen notes after a result but FINISHED immediately invalidates the lease', () => {
  const p = page();
  p.data.spectator = true;
  p.openNotes();
  const lease = p.data.notesLease;
  assert.ok(lease);
  notes.write(lease, '观战笔记');
  p.closeNotes();
  p.data.game = { ...game, phase: 'ASSASSINATION' };
  p.openNotes();
  assert.equal(notes.read(p.data.notesLease), '观战笔记');
  const ending = p.data.notesLease;
  p.endNotes(10);
  p.openNotes();
  assert.equal(p.data.notesLease, 0);
  assert.equal(notes.write(ending, 'late'), false);
});

test('leave refreshes on ROOM_CHANGED and a late response cannot leave the next game page', async () => {
  const p = page({ leaveRoom: async () => { throw Object.assign(new Error(), { code: 'ROOM_CHANGED' }); } });
  p.data.game = { ...game, phase: 'FINISHED' };
  await p.leaveRoom();
  assert.equal(p.refreshed, true);
  let finish;
  const old = page({ returnToLobby: () => new Promise(resolve => { finish = resolve; }) });
  old.data.game = { ...game, phase: 'FINISHED' };
  const returning = old.returnToLobby();
  await Promise.resolve();
  old.data.roomId = 12;
  old.data.game = { ...game, gameId: 12, phase: 'ROLE_CONFIRM' };
  finish({ roomId: 11 });
  await returning;
  assert.equal(old.data.roomId, 12);
  assert.equal(old.refreshed, undefined);
});
