const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.join(__dirname, '..');
const defer = () => {
  let done;
  const promise = new Promise(resolve => { done = resolve; });
  return { promise, done };
};
function fixture(api = {}) {
  let page;
  const wx = { showActionSheet() {}, reLaunch() {}, showToast() {} };
  vm.runInNewContext(fs.readFileSync(path.join(root, 'pages/room/room.js'), 'utf8'), {
    Page: definition => { page = definition; }, wx,
    require: name => name.includes('services/avalon') ? api : require(path.resolve(root, 'pages/room', name)),
  });
  page.setData = update => Object.assign(page.data, update);
  page.active = true;
  page.refreshAfterMutation = async () => {};
  page.refresh = async () => {};
  const room = { roomId: 9, myPlayerId: 10, mySeatNo: 1, status: 'WAITING', host: true, canStart: true,
    players: [{ playerId: 10, seatNo: 1, nickname: '房主', me: true }, { playerId: 11, seatNo: 5, nickname: '清禾' }] };
  page.setData({ room, roomId: room.roomId });
  return { page, room };
}
const tap = playerId => ({ detail: { playerId } });

test('seat requests have their own lock, block conflicting requests, and never change global busy', async () => {
  const server = defer();
  let count = 0;
  const { page } = fixture({ seat: (id, seat) => {
    count++;
    assert.equal(id, 9);
    assert.equal(seat, 2);
    return server.promise;
  }, dealRoles: () => assert.fail('conflicting deal') });
  const request = page.handleLobbySeat({ detail: { empty: true, seatNo: 2 } });
  assert.equal(page.data.lobbyMutation, 'seat');
  assert.equal(page.data.busy, false);
  page.handleLobbySeat({ detail: { empty: true, seatNo: 2 } });
  page.dealRoles();
  server.done();
  await request;
  assert.equal(count, 1);
  assert.equal(page.data.lobbyMutation, '');
  const markup = fs.readFileSync(path.join(root, 'pages/room/room.wxml'), 'utf8');
  assert.match(markup, /loading="\{\{startSubmitting\}\}"/);
  assert.doesNotMatch(markup, /lobby-room-button[^>]*\sdisabled="\{\{busy|lobby-stand/);
});

test('standing works in release mode and start shows its own request state', async () => {
  const standing = defer(), starting = defer();
  const f = fixture({ stand: () => standing.promise, startConfirmed: () => starting.promise });
  f.page.handleLobbySeat(tap(10));
  assert.equal(f.page.data.roomConfirmation.confirmText, '起立');
  assert.equal(f.page.data.roomConfirmation.confirmDisabled, false);
  f.page.acceptRoomConfirmation();
  assert.equal(f.page.data.lobbyMutation, 'seat');
  standing.done();
  await new Promise(setImmediate);
  f.page.setData({ game: { phase: 'ROLE_CONFIRM', gameId: 9 }, canStartConfirmed: true });
  const pending = f.page.startGame();
  await new Promise(setImmediate);
  assert.equal(f.page.data.startSubmitting, true);
  starting.done();
  await pending;
  assert.equal(f.page.data.startSubmitting, false);
});

test('sole seated human host sees disabled stand even when bots or unseated humans are present', () => {
  for (const others of [[], [{ playerId: 11, seatNo: 2, isBot: true }], [{ playerId: 11, seatNo: null }]]) {
    const { page, room } = fixture({ stand: () => assert.fail('disabled stand requested') });
    room.players = [room.players[0], ...others];
    page.handleLobbySeat(tap(room.myPlayerId));
    assert.equal(page.data.roomConfirmation.confirmText, '起立');
    assert.equal(page.data.roomConfirmation.confirmDisabled, true);
    page.acceptRoomConfirmation();
    assert.equal(page.data.roomConfirmation.confirmDisabled, true);
    page.dismissRoomConfirmation();
    assert.equal(page.data.roomConfirmation, null);
  }
});

test('only the host can confirm removal twice and changes of seat invalidate a stale confirmation', async () => {
  let removals = 0;
  const f = fixture({ removeMember: (room, player) => {
    assert.equal(room, 9);
    assert.equal(player, 11);
    removals++;
    return Promise.resolve();
  } });
  f.room.host = false;
  f.page.handleLobbySeat(tap(11));
  assert.equal(f.page.data.roomConfirmation, null);
  f.room.host = true;
  f.page.handleLobbySeat(tap(11));
  assert.equal(f.page.data.roomConfirmation.title, '5号 · 清禾');
  f.page.acceptRoomConfirmation();
  assert.equal(f.page.data.roomConfirmation.content, '确定将5号玩家移出房间？');
  f.room.players[1].seatNo = 4;
  f.page.acceptRoomConfirmation();
  await new Promise(setImmediate);
  assert.equal(removals, 0);
  f.page.handleLobbySeat(tap(11));
  f.page.acceptRoomConfirmation();
  f.page.acceptRoomConfirmation();
  await new Promise(setImmediate);
  assert.equal(removals, 1);
});

test('bot controls require server permission in an owned waiting room', () => {
  const { page, room } = fixture();
  assert.equal(page.mayManageBots(room), false);
  room.testFeatures = true;
  assert.equal(page.mayManageBots(room), true);
  room.status = 'PLAYING';
  assert.equal(page.mayManageBots(room), false);
  room.status = 'WAITING';
  room.host = false;
  assert.equal(page.mayManageBots(room), false);
});
