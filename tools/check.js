// node tools/check.js — syntax of the page script + invariants of ecus.js
const fs = require('fs'), vm = require('vm'), assert = require('assert');
const html = fs.readFileSync(__dirname + '/../index.html', 'utf8');
const scripts = [...html.matchAll(/<script>([\s\S]*?)<\/script>/g)].map(m => m[1]);
assert(scripts.length >= 1); for (const s of scripts) new vm.Script(s);          // throws on syntax error
const ctx = {}; vm.runInNewContext(fs.readFileSync(__dirname + '/../ecus.js', 'utf8') + ';this.ECU_DB=ECU_DB', ctx);
const db = ctx.ECU_DB, addrs = new Set();
for (const e of db) {
  assert(!addrs.has(e.addr), 'dup addr ' + e.addr); addrs.add(e.addr);
  for (const c of [e.ident, ...e.fsRead, ...e.fsClear]) assert(/^(00|04|05)[0-9A-F]*$/.test(c), e.name + ' unsafe cmd ' + c);
}
// DS2 telegram build/checksum (same algorithm as telegram() in index.html)
const tel = (cmd, a) => { const b = [a, cmd.length / 2 + 3, ...cmd.match(/../g).map(h => parseInt(h, 16))]; b.push(b.reduce((x, y) => x ^ y, 0)); return b; };
assert.deepStrictEqual(tel('0401', 0x5B), [0x5B, 0x05, 0x04, 0x01, 0x5B ^ 0x05 ^ 0x04 ^ 0x01]);
assert.deepStrictEqual(tel('00', 0x80), [0x80, 0x04, 0x00, 0x84]);
const ihka = db.find(e => e.addr === 0x5B); assert.deepStrictEqual([...ihka.fsRead], ['0401']); assert.deepStrictEqual([...ihka.fsClear], ['05']);
console.log('ok:', db.length, 'ECUs, scripts', scripts.length);
