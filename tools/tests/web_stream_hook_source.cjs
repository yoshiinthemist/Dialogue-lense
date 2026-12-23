const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

function hook({ scout = false, muted = false, isolate = true } = {}) {
  const sourcePath = process.env.DL_WEBSTREAM_SOURCE || path.resolve(
    __dirname, '../../app/src/main/java/com/example/ui/player/WebStreamPlayer.kt',
  );
  const kotlin = fs.readFileSync(sourcePath, 'utf8');
  const start = kotlin.indexOf('fun buildWebStreamHookScript(');
  assert.ok(start >= 0, 'Actual hook builder must exist in Kotlin source');
  const match = kotlin.slice(start).match(/return """\r?\n([\s\S]*?)\r?\n"""\.trimIndent\(\)/);
  assert.ok(match, 'Extract the actual shipped script, never a test reimplementation');
  const script = match[1]
    .replaceAll('${if (initialMuted || isScoutInstance) "true" else "false"}', String(muted || scout))
    .replaceAll('${if (initialMuted) "true" else "false"}', String(muted))
    .replaceAll('${if (isScoutInstance) "true" else "false"}', String(scout))
    .replaceAll('${if (initialIsolate) "true" else "false"}', String(isolate))
    .replaceAll('$safeSeedDomain', 'example.test');
  assert.ok(!script.includes('${'), 'New Kotlin interpolation needs an explicit fixture binding');
  return script;
}

module.exports = { hook };
