const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const { historyCard } = require('../utils/history-presentation');
const { ROOM_FULL } = require('../utils/room-join-feedback');

const root = path.join(__dirname, '..');
const read = file => fs.readFileSync(path.join(root, file), 'utf8');
const failure = code => Object.assign(new Error(code), { code });

function fixture(api, query = { roomCode: '000123', roomRootId: '7' }) {
  let page, session = true;
  const storage = new Map(), routes = [];
  const wx = {
    getStorageSync: key => storage.get(key),
    setStorageSync: (key, value) => storage.set(key, value),
    removeStorageSync: key => storage.delete(key),
    redirectTo: options => routes.push(options.url),
    reLaunch: options => routes.push(options.url),
  };
  const inviteModule = { exports: {} };
  vm.runInNewContext(read('utils/invite.js'), { module: inviteModule, wx });
  const invite = inviteModule.exports;
  const dependencies = { '../../services/avalon': api, '../../services/auth': { requireSession: () => session },
    '../../utils/invite': invite, '../../utils/room-join-feedback': { ROOM_FULL } };
  vm.runInNewContext(read('pages/join/join.js'), { Page: config => { page = config; }, require: name => dependencies[name], wx });
  page.data = structuredClone(page.data);
  page.setData = update => Object.assign(page.data, update);
  page.onLoad(query);
  return { page, invite, routes, session: value => { session = value; } };
}

test('own alignment maps every winning/losing camp without role-name assumptions',()=>{
 for(const alignment of ['GOOD','EVIL'])for(const winner of ['GOOD','EVIL']){
  const card=historyCard({alignment,winner,roleName:'任意角色',won:alignment!==winner});
  assert.equal(card.outcome,alignment===winner?'win':'loss');assert.equal(card.roleTone,alignment==='GOOD'?'good':'evil');
  assert.equal(card.outcomeText,(alignment==='GOOD'?'正义':'邪恶')+'阵营'+(alignment===winner?'胜利':'失败'));
 }
 assert.equal(historyCard({alignment:'EVIL',winner:null,finishReason:'HOST_ENDED'}).outcomeText,'房主结束 · 不计胜负');
 assert.equal(historyCard({alignment:'GOOD',winner:'GOOD',finishReason:'HOST_ENDED'}).outcome,'neutral');
});
test('share landing automatically joins once and never requests a seat', async () => {
  let finish, calls = 0;
  const reply = new Promise(resolve => { finish = resolve; });
  const f = fixture({
    joinRoom: request => {
      calls++;
      assert.equal(request.roomCode, '000123');
      assert.equal(request.roomRootId, 7);
      assert.equal(request.fromInvite, true);
      return reply;
    },
    seat: () => assert.fail('automatic seating'),
  });
  const joining = f.page.onShow();
  f.page.onShow();
  finish({ roomId: 9, mySeatNo: null });
  await joining;
  f.page.onShow();
  assert.equal(calls, 1);
  assert.equal(f.invite.get(), '');
  assert.deepEqual(f.routes, ['/pages/room/room?roomId=9']);
});

test('an active room prompts for permission to navigate back to the original room', async () => {
  const f = fixture({
    joinRoom: async () => { throw failure('ACTIVE_ROOM_EXISTS'); },
    currentRoom: async () => ({ roomId: 8 }),
  });
  await f.page.onShow();
  assert.equal(f.page.data.feedback.title, '你已有房间');
  assert.deepEqual(f.routes, []);
  f.page.accept();
  assert.deepEqual(f.routes, ['/pages/room/room?roomId=8']);
});

test('full room retries against the server and only a successful join clears the intent', async () => {
  let attempts = 0;
  const f = fixture({ joinRoom: async () => {
    if (!attempts++) throw failure('ROOM_FULL');
    return { roomId: 15 };
  } });
  await f.page.onShow();
  assert.deepEqual(f.page.data.feedback, ROOM_FULL);
  assert.equal(f.invite.get(), '000123');
  await f.page.accept();
  assert.equal(attempts, 2);
  assert.equal(f.invite.get(), '');
});

test('expired or malformed invitations display an error without a join confirmation screen', async () => {
  const f = fixture({ joinRoom: async () => { throw failure('INVITE_EXPIRED'); } });
  await f.page.onShow();
  assert.equal(f.page.data.feedback.expired, true);
  const invalid = fixture({}, { roomCode: 'not-a-code' });
  await invalid.page.onShow();
  assert.equal(invalid.page.data.feedback.expired, true);
  const markup = read('pages/join/join.wxml');
  assert.doesNotMatch(markup, /加入并落座|暂不加入|invite-seats/);
  assert.match(markup, /正在进入房间/);
});

test('login retains the complete invitation and resumes after authentication', async () => {
  let calls = 0;
  const f = fixture({ joinRoom: async () => { calls++; return { roomId: 12 }; } });
  f.session(false);
  await f.page.onShow();
  assert.equal(calls, 0);
  assert.equal(f.invite.destinationOrHome(), '/pages/join/join?roomCode=000123&roomRootId=7');
  f.session(true);
  await f.page.onShow();
  assert.equal(calls, 1);
});

test('a late success leaves a newer invitation intact and cannot reopen an unloaded page', async () => {
  let resolve;
  const f = fixture({ joinRoom: () => new Promise(done => { resolve = done; }) });
  const pending = f.page.onShow();
  f.page.onUnload();
  f.invite.save('000123', 14);
  resolve({ roomId: 12 });
  await pending;
  assert.deepEqual(f.routes, []);
  assert.equal(f.invite.destinationOrHome(), '/pages/join/join?roomCode=000123&roomRootId=14');
});
