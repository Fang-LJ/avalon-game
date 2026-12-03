const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const crypto = require('node:crypto');
const { CARDS, CARD_BASE } = require('../utils/cards');
const root = path.join(__dirname, '..');
const read = file => fs.readFileSync(path.join(root, file), 'utf8');

test('v2 provenance has exactly 19 original PNG crops, 2x dimensions, RGB pixels and matching hashes', () => {
  const report = JSON.parse(read('../static-assets/avalon/card-export-v2.json'));
  assert.equal(report.version,'v2'); assert.equal(report.scale,2); assert.equal(report.resampling,'LANCZOS');
  assert.deepEqual(report.sources.map(s=>s.source),['01-actions.png','02-special.png','03-roles.png']);
  assert.ok(report.sources.every(s=>s.width===1448&&s.height===1086&&s.mode==='RGB'&&s.format==='PNG'));
  const { roles, actions, back, special } = CARDS;
  const paths = [roles, actions, back, special].flatMap(Object.values).map(url=>url.slice(CARD_BASE.length+1));
  assert.deepEqual(report.assets.map(a=>a.asset).sort(),paths.sort());
  let total = 0;
  for (const asset of report.assets) {
    const bytes = fs.readFileSync(path.join(root,'../static-assets/avalon/cards/v2',asset.asset));
    assert.equal(asset.source_crop_width,asset.crop[2]-asset.crop[0]);
    assert.equal(asset.source_crop_height,asset.crop[3]-asset.crop[1]);
    assert.equal(asset.export_width,asset.source_crop_width*2); assert.equal(asset.export_height,asset.source_crop_height*2);
    assert.equal(asset.export_width,bytes.readUInt32BE(16)); assert.equal(asset.export_height,bytes.readUInt32BE(20));
    assert.equal(asset.format,'PNG'); assert.equal(asset.mode,'RGB'); assert.equal(bytes[25],2);
    assert.equal(asset.bytes,bytes.length); assert.equal(asset.sha256,crypto.createHash('sha256').update(bytes).digest('hex'));
    total += bytes.length;
    assert.ok(fs.existsSync(path.join(root,'../static-assets/avalon/cards/v1',asset.asset.replace(/\.png$/,'.jpg'))));
  }
  assert.equal(total,report.total_bytes);
  assert.doesNotMatch(read('utils/cards.js'),/\.jpg|\.webp/);
  assert.equal(fs.existsSync(path.join(root,'assets/cards')),false);
});

test('publisher writes only the selected version and checks older objects before opening its read prefix', () => {
  const script = read('../scripts/publish-card-assets-container.sh');
  assert.match(script,/Content-Type=image\/png/);
  assert.match(script,/Immutable collision/);
  assert.match(script,/prior-before.sha256/); assert.match(script,/prior-after.sha256/);
  assert.match(script,/prior_versions='v1 v2 v3'/);
  assert.match(script,/target="\$bucket\/cards\/\$version\/\$relative"/);
  assert.match(script,/Unexpected bucket policy; refusing to replace it/);
  assert.doesNotMatch(script,/mc mb|mc rm|mc anonymous set public|s3:ListBucket|s3:PutObject|s3:DeleteObject/);
  assert.match(read('../scripts/check-card-assets.js'),/for \(const method of \['HEAD', 'GET'\]\)/);
  assert.match(read('../scripts/check-card-assets.js'),/GET content mismatch/);
});


test('V3 exports ten native-size RGB crops and preserves nine V2 files byte for byte', () => {
  const report = JSON.parse(read('../static-assets/avalon/card-export-v3.json'));
  const v2 = JSON.parse(read('../static-assets/avalon/card-export-v2.json'));
  const [original] = report.sources;
  assert.equal(report.version, 'v3');
  assert.equal(report.scale, 1);
  assert.equal(report.resampling, null);
  assert.equal(original.width, 4344);
  assert.equal(original.height, 3258);
  assert.equal(original.source, 'round_table_cards_original_percival_4k.png');
  assert.equal(report.assets.length, 19);
  assert.deepEqual(report.assets.map(a => a.asset).sort(), v2.assets.map(a => a.asset).sort());
  const native = report.assets.filter(asset => !asset.copied_from);
  assert.deepEqual(native.map(a => a.asset), [
    'roles/merlin.png', 'roles/percival.png', 'roles/loyal-servant.png', 'special/lady-of-the-lake.png',
    'roles/assassin.png', 'roles/morgana.png', 'roles/mordred.png', 'roles/oberon.png', 'roles/minion.png',
    'back/role-back.png',
  ]);
  let total = 0;
  for (const asset of report.assets) {
    const bytes = fs.readFileSync(path.join(root, '../static-assets/avalon/cards/v3', asset.asset));
    assert.equal(bytes.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
    assert.equal(bytes.readUInt32BE(16), asset.export_width);
    assert.equal(bytes.readUInt32BE(20), asset.export_height);
    assert.equal(bytes[24], 8);
    assert.equal(bytes[25], 2);
    assert.equal(bytes.length, asset.bytes);
    assert.equal(crypto.createHash('sha256').update(bytes).digest('hex'), asset.sha256);
    if (asset.copied_from) {
      assert.equal(asset.copied_from, 'cards/v2/' + asset.asset);
      assert.deepEqual(bytes, fs.readFileSync(path.join(root, '../static-assets/avalon', asset.copied_from)));
    } else {
      const [left, top, right, bottom] = asset.crop;
      assert.equal(asset.source, original.source);
      assert.ok(0 <= left && left < right && right <= original.width);
      assert.ok(0 <= top && top < bottom && bottom <= original.height);
      assert.equal(asset.export_width, right - left);
      assert.equal(asset.export_height, bottom - top);
    }
    total += bytes.length;
  }
  assert.equal(report.total_bytes, total);
});


test('V4 publishes eleven original RGB assets, the male fallback and nine unchanged files', () => {
  const rootAssets = path.join(root, '../static-assets/avalon');
  const report = JSON.parse(read('../static-assets/avalon/card-export-v4.json'));
  assert.equal(report.version, 'v4');
  assert.equal(report.base_version, 'v3');
  assert.equal(report.assets.length, 21);
  const originals = report.assets.filter(asset => !asset.copied_from && asset.asset !== 'roles/loyal-servant.png');
  assert.equal(originals.length, 11);
  assert.ok(originals.every(asset => asset.asset === asset.source && asset.export_width === 1024 && asset.export_height === 1638));
  const inherited = report.assets.filter(asset => asset.copied_from);
  assert.equal(inherited.length, 9);
  const byName = new Map();
  let total = 0;
  for (const asset of report.assets) {
    const bytes = fs.readFileSync(path.join(rootAssets, 'cards/v4', asset.asset));
    assert.equal(bytes.subarray(0, 8).toString('hex'), '89504e470d0a1a0a');
    assert.equal(bytes.readUInt32BE(16), asset.export_width);
    assert.equal(bytes.readUInt32BE(20), asset.export_height);
    assert.equal(asset.mode, 'RGB');
    assert.equal(asset.format, 'PNG');
    assert.equal(bytes[25], 2);
    assert.equal(crypto.createHash('sha256').update(bytes).digest('hex'), asset.sha256);
    assert.equal(bytes.length, asset.bytes);
    if (asset.copied_from) {
      assert.equal(asset.copied_from, 'cards/v3/' + asset.asset);
      assert.deepEqual(bytes, fs.readFileSync(path.join(rootAssets, asset.copied_from)));
    }
    byName.set(asset.asset, asset.sha256);
    total += bytes.length;
  }
  assert.equal(byName.size, 21);
  assert.equal(byName.get('roles/loyal-servant.png'), byName.get('roles/loyal-servant-male.png'));
  assert.notEqual(byName.get('roles/loyal-servant-female.png'), byName.get('roles/loyal-servant-male.png'));
  assert.equal(total, report.total_bytes);
});
