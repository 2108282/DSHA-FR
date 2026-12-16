const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

test('source-only CI explicitly skips native ABI, without loading a nonexistent runtime', () => {
  const target = path.join(__dirname, 'test-lan-runtime.cjs');
  let skipped = false;
  vm.runInNewContext(fs.readFileSync(target, 'utf8'), {
    __dirname,
    require(name) {
      if (name === 'node:fs') return { ...fs, existsSync: () => false };
      if (name === 'node:module') return { createRequire() { throw new Error('native ABI must not load'); } };
      if (name === 'node:test') return (_name, options) => {
        assert.match(options.skip, /No native DSH installation/);
        skipped = true;
      };
      return require(name);
    },
  }, { filename: target });
  assert.equal(skipped, true);
});
