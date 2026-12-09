import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { createServer } from 'node:http';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';

const run = promisify(execFile);
const probe = fileURLToPath(new URL('probe-editor.mjs', import.meta.url));
const release = '2026-10-05';

test('bootstrap verifies the same read-only catalog protocol the editor needs', async t => {
    const dir = await mkdtemp(join(tmpdir(), 'aurora-probe-'));
    const settings = join(dir, 'settings.json');
    let reply;
    const requests = [];
    const server = createServer((req, res) => {
        const url = new URL(req.url, 'http://localhost');
        requests.push({method: req.method, path: url.pathname, header: req.headers['x-aurora-client'],
            release: url.searchParams.get('release'), strength: url.searchParams.get('strength')});
        const [status, body] = reply(url);
        res.writeHead(status, {'Content-Type':'application/json'});
        res.end(JSON.stringify(body));
    });
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    t.after(async () => {
        await new Promise(resolve => server.close(resolve));
        await rm(dir, {recursive:true, force:true});
    });
    const origin = 'http://127.0.0.1:' + server.address().port;
    const runProbe = async overrides => {
        await writeFile(settings, JSON.stringify({'clinicalDsl.rxnorm.release': release,
            'clinicalDsl.rxnorm.searchUrl': origin, ...overrides}));
        return (await run(process.execPath, [probe, 'autocomplete', settings])).stdout.trim();
    };
    reply = url => [200, {release, query: url.searchParams.get('q'), status:'not-found', regimenVerified:false}];
    assert.equal(await runProbe(), 'ready');
    assert.deepEqual(requests, [{method:'GET', path:'/default-product', header:'vscode', release, strength:'1 mg'}]);
    // This legacy service would have passed the old /products-only probe.
    reply = url => url.pathname === '/products' ? [200, {schemaVersion:'1', release, query:'aspi',
        items:[{rxcui:'1234', release}]}] : [404, {code:'NOT_FOUND'}];
    assert.match(await runProbe(), /^incompatible-service: /);
    for (const [code, status, expected] of [
        ['INVALID_DEFAULT_QUERY', 400, 'incompatible-service'], ['RXNORM_RELEASE_UNAVAILABLE', 404, 'release-unavailable'],
        ['DPD_UNAVAILABLE', 503, 'dpd-unavailable'], ['SEARCH_UNAVAILABLE', 503, 'catalog-unavailable']
    ]) {
        reply = () => [status, {code}];
        assert.equal((await runProbe()).split(': ')[0], expected);
    }
    reply = () => [200, {status:'not-found', release}];
    assert.match(await runProbe(), /^unexpected-response: /);
    const count = requests.length;
    assert.match(await runProbe({'clinicalDsl.rxnorm.searchUrl': origin + '/wrong'}), /^unsupported-endpoint: /);
    assert.equal(await runProbe({'clinicalDsl.rxnorm.searchEnabled': false}), 'disabled');
    assert.equal(requests.length, count);
});
