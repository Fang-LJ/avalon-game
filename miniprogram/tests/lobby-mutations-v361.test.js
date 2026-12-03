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
function fixture(api = {}, env = 'release') {
  let page, menu;
  const wx = { getAccountInfoSync: () => ({ miniProgram: { envVersion: env } }), showActionSheet: options => { menu = options; }, reLaunch() {}, showToast() {} };
  vm.runInNewContext(fs.readFileSync(path.join(root, 'pages/room/room.js'), 'utf8'), {
    Page: definition => { page = definition; }, wx,
    require: name => name.includes('services/avalon') ? api : require(path.resolve(root, 'pages/room', name)),
  });
  page.setData = update => Object.assign(page.data, update);
  page.active = true;
  page.refreshAfterMutation = async () => {};
  const room = { roomId: 9, myPlayerId: 10, mySeatNo: 1, status: 'WAITING', host: true, canStart: true,
    players: [{ playerId: 10, seatNo: 1, nickname: '房主', me: true }, { playerId: 11, seatNo: 5, nickname: '清禾' }] };
  page.setData({ room, roomId: room.roomId });
  return { page, room, menu: () => menu };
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
  }, start: () => assert.fail('conflicting start') });
  const request = page.handleLobbySeat({ detail: { empty: true, seatNo: 2 } });
  assert.equal(page.data.lobbyMutation, 'seat');
  assert.equal(page.data.busy, false);
  page.handleLobbySeat({ detail: { empty: true, seatNo: 2 } });
  page.startGame();
  server.done();
  await request;
  assert.equal(count, 1);
  assert.equal(page.data.lobbyMutation, '');
  const markup = fs.readFileSync(path.join(root, 'pages/room/room.wxml'), 'utf8');
  assert.match(markup, /loading="\{\{lobbyMutation === 'start'\}\}"/);
  assert.doesNotMatch(markup, /lobby-room-button[^>]*\sdisabled="\{\{busy|lobby-stand/);
});

test('standing works in release mode and start shows its own request state', async () => {
  const standing = defer(), starting = defer();
  const f = fixture({ stand: () => standing.promise, start: () => starting.promise });
  f.page.handleLobbySeat(tap(10));
  assert.equal(f.menu().itemList[0], '起立');
  f.menu().success({ tapIndex: 0 });
  assert.equal(f.page.data.lobbyMutation, 'seat');
  standing.done();
  await new Promise(setImmediate);
  const pending = f.page.startGame();
  assert.equal(f.page.data.lobbyMutation, 'start');
  starting.done();
  await pending;
  assert.equal(f.page.data.lobbyMutation, '');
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

test('the room permission enables bot controls on develop, trial, and release', () => {
  for (const env of ['develop', 'trial', 'release']) {
    const { page, room } = fixture({}, env);
    assert.equal(page.mayManageBots(room), false);
    room.testFeatures = true;
    assert.equal(page.mayManageBots(room), true);
    room.status = 'PLAYING';
    assert.equal(page.mayManageBots(room), false);
    room.status = 'WAITING';
    room.host = false;
    assert.equal(page.mayManageBots(room), false);
  }
});
