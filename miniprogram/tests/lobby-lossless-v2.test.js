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
  const paths = Object.values(CARDS).flatMap(Object.values).map(url=>url.slice(CARD_BASE.length+1));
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

test('publisher only adds v2 objects and read policy; verifies v1 and rejects immutable collisions', () => {
  const script = read('../scripts/publish-card-assets-container.sh');
  assert.match(script,/Content-Type=image\/png/);
  assert.match(script,/Immutable collision/);
  assert.match(script,/v1-before.sha256/); assert.match(script,/v1-after.sha256/);
  assert.match(script,/Unexpected bucket policy; refusing to replace it/);
  assert.doesNotMatch(script,/mc mb|mc rm|mc anonymous set public|s3:ListBucket|s3:PutObject|s3:DeleteObject/);
  assert.match(read('../scripts/check-card-assets.js'),/for \(const method of \['HEAD', 'GET'\]\)/);
  assert.match(read('../scripts/check-card-assets.js'),/GET content mismatch/);
});
