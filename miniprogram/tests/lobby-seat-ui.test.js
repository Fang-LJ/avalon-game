const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const ui = require('../utils/presentation');
const read = file => fs.readFileSync(path.join(__dirname, '..', file), 'utf8');

for (const [count, rowSizes] of [[5,[2,3]],[6,[3,3]],[7,[3,4]],[8,[4,4]],[9,[3,3,3]],[10,[3,4,3]]]) {
  test(`${count} player lobby rows preserve every numbered slot through changes in occupancy`, () => {
    const players = [{ playerId: 4, seatNo: 2, host: true, nickname: '房主' },
      { playerId: 8, seatNo: count, isBot: true, nickname: '机器人' },
      { playerId: 9, seatNo: null, me: true, nickname: '站立玩家' }];
    const rows = ui.lobbySeatRows(players, count);
    const slots = rows.flat();
    assert.deepEqual(rows.map(row => row.length), rowSizes);
    assert.deepEqual(slots.map(player => player.seatNo), Array.from({ length: count }, (_, i) => i + 1));
    assert.equal(slots[0].seatLabel, '01 号');
    assert.equal(slots[0].empty, true);
    assert.equal(slots[1].host, true);
    assert.equal(slots.at(-1).initial, '机');
    assert.equal(slots.some(player => player.playerId === 9), false);
    assert.deepEqual(ui.lobbySeatRows([], count).map(row => row.map(player => player.seatNo)),
      rows.map(row => row.map(player => player.seatNo)));
    assert.ok(slots.every(player => !('position' in player)));
  });
}

test('lobby avatar renders a host badge independently of the viewer and truncates nicknames', () => {
  const markup = read('components/player-seat/player-seat.wxml').split('wx:elif="{{lobby}}"')[1].split('<view wx:else')[0];
  assert.match(markup, /wx:if="{{player.host}}" class="lobby-host-badge"/);
  assert.match(markup, /player.me \? 'lobby-seat-self'/);
  assert.match(markup, /player.empty \? '空座' : player.nickname/);
  assert.doesNotMatch(markup, />我</);
  assert.match(read('components/player-seat/player-seat.wxss'), /\.lobby-seat-name \{[^}]*text-overflow: ellipsis; white-space: nowrap/);
});
