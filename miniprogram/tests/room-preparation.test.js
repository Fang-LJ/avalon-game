const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const read = name => fs.readFileSync(path.join(__dirname, '..', name), 'utf8');
const w = read('pages/room/room.wxml'), css = read('pages/room/room.wxss');
const ui = require('../utils/presentation');
const { readRoomRules, ruleSummary } = require('../utils/room-rules');

test('preparation scrolling is contained, non-bouncing and independent of refresh/reconnect',()=>{
 assert.equal(JSON.parse(read('pages/room/room.json')).enablePullDownRefresh,false);
 assert.equal((w.match(/class="preparation-scroll"/g)||[]).length,2);
 const preparationScrolls=w.match(/<scroll-view class="preparation-scroll"[^>]*>/g)||[];
 assert.ok(preparationScrolls.every(tag=>tag.includes('bounces="{{false}}"')));
 assert.match(css,/\.room-page.preparation-page \{[^}]*position: fixed;[^}]*min-height: 0;/);
 assert.match(css,/\.preparation-scroll \{ flex: 1; height: 0; min-height: 0/);
 assert.match(read('pages/room/room.js'),/setInterval\(\(\) => this.refresh\(\), 5000\)/);
 assert.match(read('utils/socket.js'),/retryTimer = setTimeout\(open, 2000\)/);
 assert.match(read('components/play-card/play-card.wxss'), /\.size-large \{ width: 400rpx; height: 715rpx; \}/);
 assert.match(w, /<view class="identity-body">[\s\S]*card-deal-stage[\s\S]*<\/view>\s*<\/scroll-view>/);
});

function fixture(name, api, wx = {}) {
  let page;
  const file = path.join('pages', name, name + '.js');
  vm.runInNewContext(read(file), { Page: value => { page = value; }, wx, clearInterval() {},
    require: name => /services\/avalon/.test(name) ? api :
      /services\/auth|utils\/socket/.test(name) ? {} : require(path.resolve(__dirname, '..', path.dirname(file), name)) });
  page.data = structuredClone(page.data);
  page.setData = changes => Object.assign(page.data, changes);
  page.active = true;
  return page;
}

const room = { host: true, roomId: 7, roomCode: '000007', status: 'WAITING', maxPlayers: 10,
  currentPlayers: 7, seatedPlayers: 6, players: [], voteMode: 'DARK', maxRejections: 3, leaderMode: 'RANDOM' };

test('lobby separates seats from members and uses actual rule fields', () => {
  const page = fixture('room', {});
  page.setData({ room });
  page.decoratePlayers();
  assert.equal(page.data.lobbySeated, 6);
  assert.equal(page.data.lobbyRows.flat().length, 10);
  assert.doesNotMatch(w, /role-progress|等待房主开始游戏/);
  assert.equal(ui.lobbyStatus({ ...room, currentPlayers: 10 }, 9), '仍有玩家未入座 · 点击空座入座');
  assert.equal(ui.lobbyStatus({ ...room, currentPlayers: 10 }, 10), '所有玩家已入座');
  assert.equal(ruleSummary(room), '暗票 · 3轮强制 · 随机队长');
  assert.equal(readRoomRules({ ...room, voteMode: undefined }), null);
  assert.equal(ruleSummary({ maxPlayers: 10 }), '配置无法获取');
});

test('a successful update refreshes authoritative settings, while a failed update keeps the editor open', async () => {
  let stored = room, submitted, fail = true;
  const page = fixture('room', {
    room: async () => stored,
    updateRoomRules: async (id, rules) => {
      submitted = { id, ...rules };
      if (fail) throw Error('网络连接失败');
      stored = { ...stored, ...rules };
      return stored;
    },
  });
  page.setData({ roomId: 7, room });
  page.openLobbyRules();
  assert.deepEqual(page.data.ruleEditor, readRoomRules(room));
  page.selectLobbyRule({ currentTarget: { dataset: { key: 'voteMode', index: 0 } } });
  await page.saveLobbyRules();
  assert.equal(page.data.room.voteMode, 'DARK');
  assert.equal(page.data.ruleSaveError, '网络连接失败');
  assert.equal(page.data.ruleEditor.voteMode, 'OPEN');
  fail = false;
  await page.saveLobbyRules();
  assert.deepEqual(submitted, { id: 7, voteMode: 'OPEN', maxRejections: 3, leaderMode: 'RANDOM' });
  assert.equal(page.data.ruleEditor, null);
  assert.equal(page.data.room.voteMode, 'OPEN');
  assert.deepEqual(page.data.lobbyRuleLabels, ['明票', '3轮强制', '随机队长']);
});

test('member and started room cannot open the editor or send an update', async () => {
  const page = fixture('room', { updateRoomRules: () => assert.fail('unexpected PUT') });
  for (const snapshot of [{ ...room, host: false }, { ...room, status: 'PLAYING' }]) {
    page.setData({ room: snapshot });
    page.openLobbyRules();
    assert.equal(page.data.ruleEditor, null);
    await page.saveLobbyRules();
  }
});

test('creation transmits custom rules and reports missing or mismatched responses', async () => {
  for (const [rules, warning] of [[{}, 'missing'], [room, ''], [{ ...room, voteMode: 'OPEN' }, 'mismatch']]) {
    let url, sent;
    const page = fixture('create', { createRoom: async data => { sent = data; return { roomId: 7, ...rules }; } },
      { redirectTo: route => { url = route.url; } });
    page.setData({ maxPlayers: 10, settings: readRoomRules(room) });
    page.submit();
    await new Promise(setImmediate);
    assert.deepEqual({ ...sent }, { maxPlayers: 10, ...readRoomRules(room) });
    assert.equal(url, '/pages/room/room?roomId=7' + (warning ? '&rulesWarning=' + warning : ''));
  }
});
