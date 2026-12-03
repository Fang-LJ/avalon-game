const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

test('production client cannot submit mock login while local keeps ten test identities', () => {
  const storage = {};
  global.wx = {
    getStorageSync: key => storage[key],
    setStorageSync: (key, value) => { storage[key] = value; },
    removeStorageSync: key => { delete storage[key]; }
  };

  const auth = require('../services/auth');
  const config = require('../utils/config').getConfig();
  const source = fs.readFileSync(path.join(__dirname, '..', 'utils', 'config.js'), 'utf8');

  assert.equal(config.mockLogin, false);
  assert.equal(auth.isMockLogin(), false);
  assert.equal(auth.MOCK_USERS.length, 10);
  assert.equal(auth.MOCK_USERS[0].mockOpenid, 'avalon_mock_1');
  assert.equal(auth.MOCK_USERS[9].mockOpenid, 'avalon_mock_10');
  assert.match(source, /local:.*mockLogin: true/);
  assert.match(source, /prod:.*mockLogin: false/);
  assert.doesNotMatch(source, /mock:\s*\{/);
});

test('a leftover developer-tools setting cannot switch production login to mock users', () => {
  const storage = new Map([
    ['AVALON_DEV_API_ENV', 'local'],
    ['AVALON_GAME_TOKEN', 'prod-session'],
    ['AVALON_LOCAL_GAME_TOKEN', 'local-session'],
  ]);
  let version = 'develop';
  global.wx = {
    getAccountInfoSync: () => ({ miniProgram: { envVersion: version } }),
    getDeviceInfo: () => ({ platform: 'devtools' }),
    getStorageSync: key => storage.get(key),
    setStorageSync: (key, value) => storage.set(key, value),
  };
  const { getEnvironment, getConfig } = require('../utils/config');
  const token = require('../utils/token');
  const consent = require('../utils/legal-consent');
  consent.accept('prod-session');
  for (version of ['develop', 'trial', 'release']) {
    assert.equal(getEnvironment(), 'prod');
    assert.equal(getConfig().mockLogin, false);
    assert.equal(getConfig().apiBaseUrl, 'https://api.playmatespace.cloud/avalon');
    assert.equal(token.getToken(), 'prod-session');
    assert.ok(consent.isCurrent('prod-session'));
  }
  assert.equal(storage.get('AVALON_LOCAL_GAME_TOKEN'), 'local-session');
});
