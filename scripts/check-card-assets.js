// Explicit deployment smoke check, not part of offline npm test.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { CARDS, CARD_BASE } = require('../miniprogram/utils/cards');
// --version=v4 verifies publication before the frontend switches its current base.
const version = (process.argv.find(arg => arg.startsWith('--version=')) || '').slice('--version='.length)
  || CARD_BASE.split('/').at(-1);
assert.ok(['v1', 'v2', 'v3', 'v4'].includes(version), 'Unsupported asset version');
const base = CARD_BASE.replace(/\/v\d+$/, '/' + version);
const directory = path.join(__dirname, '../static-assets/avalon/cards', version);
const manifest = version === 'v1' ? null
  : JSON.parse(fs.readFileSync(path.join(__dirname, '../static-assets/avalon', 'card-export-' + version + '.json'), 'utf8'));
const legacyPaths = Object.entries(CARDS).filter(([group]) => group !== 'loyal')
  .flatMap(([, cards]) => Object.values(cards)).map(url => url.slice(CARD_BASE.length + 1));
const loyalPaths = Object.values(CARDS.loyal).map(url => url.slice(CARD_BASE.length + 1));
const mapped = version === 'v4' ? [...legacyPaths, ...loyalPaths] : legacyPaths;
const paths = manifest ? manifest.assets.map(asset => asset.asset) : mapped.map(file => file.replace(/\.png$/, '.jpg'));
const expectedCount = version === 'v4' ? 21 : 19;
assert.equal(paths.length, expectedCount);
assert.equal(new Set(paths).size, expectedCount);
if (manifest) assert.deepEqual([...paths].sort(), [...mapped].sort());
const type = version === 'v1' ? 'image/jpeg' : 'image/png';
const hash = value => crypto.createHash('sha256').update(value).digest('hex');
(async () => {
  for (const relative of paths) {
    assert.match(relative, /^(roles|actions|back|special)\/[a-z-]+\.(png|jpg)$/);
    const url = base + '/' + relative;
    for (const method of ['HEAD', 'GET']) {
      const response = await fetch(url, { method, signal: AbortSignal.timeout(15000), redirect: 'error' });
      assert.equal(response.status, 200, `${method} ${url}`);
      assert.equal((response.headers.get('content-type') || '').split(';')[0], type);
      const cache = response.headers.get('cache-control') || '';
      assert.match(cache, /public/); assert.match(cache, /max-age=31536000/); assert.match(cache, /immutable/);
      if (method === 'GET') {
        const bytes = Buffer.from(await response.arrayBuffer());
        const source = fs.readFileSync(path.join(directory, relative));
        const sha256 = hash(source);
        assert.equal(hash(bytes), sha256, `GET content mismatch: ${url}`);
        if (manifest) {
          const asset = manifest.assets.find(item => item.asset === relative);
          assert.equal(sha256, asset.sha256, `Local hash differs from export manifest: ${relative}`);
          assert.equal(bytes.length, asset.bytes);
          assert.equal(bytes.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
          assert.equal(bytes.subarray(12, 16).toString(), 'IHDR');
          assert.equal(bytes.readUInt32BE(16), asset.export_width);
          assert.equal(bytes.readUInt32BE(20), asset.export_height);
          assert.equal(bytes[24], 8);
          assert.equal(bytes[25], 2);
        }
      }
    }
    console.log(`HEAD/GET 200 ${type} immutable: ${url}`);
  }
  const listing = await fetch('https://api.playmatespace.cloud/avalon-assets/?list-type=2', { signal: AbortSignal.timeout(15000) });
  assert.equal(listing.status, 403, 'Anonymous ListBucket must be forbidden');
  console.log(`${version}: ${paths.length}/${expectedCount} objects verified; anonymous bucket listing denied.`);
})().catch(error => { console.error(error.message); process.exitCode = 1; });
