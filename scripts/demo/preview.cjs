// Only approved static routes can reach the generated MVC snapshots.
const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const net = require('node:net');
const { createHash } = require('node:crypto');

const root = fs.realpathSync(path.join(__dirname, '../..'));
const key = createHash('sha256').update(root.toLowerCase()).digest('hex');
const pipe = '\\\\.\\pipe\\triage-preview-' + key;
if (process.argv[2] === 'stop') {
  const client = net.connect(pipe, () => client.end('stop'));
  client.on('error', err => {
    if (err.code === 'ENOENT') console.log('No preview running for this checkout.');
    else { console.error('Cannot reach the checkout preview control pipe.'); process.exitCode = 1; }
  });
} else {
  const pages = path.join(root, 'build/interview-preview/pages');
  const assets = new Map([['/review.css', 'text/css'], ['/approvals/ui/review.js', 'text/javascript']]);
  const states = new Set(['ALL','PENDING_APPROVAL','APPROVED','REJECTED','EXECUTED','EXECUTION_FAILED','SUPERSEDED','STALE']);
  const server = http.createServer((req, res) => {
    const reply = (code, body, type = 'text/plain') => {
      res.writeHead(code, {'Content-Type': type + '; charset=utf-8', 'Cache-Control':'no-store',
        'Content-Security-Policy': "default-src 'self'; connect-src 'none'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'",
        'X-Content-Type-Options':'nosniff'});
      res.end(body);
    };
    if (req.method !== 'GET') return reply(405, 'Read-only synthetic preview. No changes were saved.');
    const url = new URL(req.url, 'http://127.0.0.1');
    const p = url.pathname;
    if (assets.has(p)) return reply(200, fs.readFileSync(path.join(root, 'src/main/resources/static', p)), assets.get(p));
    if (p === '/favicon.ico') return reply(204, '');
    if (!/^\/approvals(?:\/[a-z0-9-]+){0,2}$/.test(p)) return reply(404, 'Unknown preview page.');
    let name = p.slice(1).replaceAll('/', '_');
    if (p === '/approvals' && url.search) {
      const state = url.searchParams.get('status') || 'PENDING_APPROVAL';
      const query = (url.searchParams.get('q') || '').trim().toLowerCase();
      if (!states.has(state) || !['','cache','missing'].includes(query))
        return reply(400, 'Preview search examples are cache and missing. Use Back to return to the queue.');
      name += '_status_' + state + (query ? '_q_' + query : '');
    }
    const file = path.join(pages, name + '.html');
    if (!fs.existsSync(file)) return reply(404, 'Unknown preview page.');
    const html = fs.readFileSync(file, 'utf8')
      .replace(/href="https?:\/\/[^"]+"/g, 'aria-disabled="true"')
      .replace(/(<main\b[^>]*>)/, '$1<p role="note">Synthetic interview preview · Edits stay in this page. Search examples: cache, missing.</p>');
    reply(200, html, 'text/html');
  });
  const control = net.createServer(socket => {
    socket.setTimeout(1500, () => socket.destroy());
    socket.once('data', data => {
      socket.end();
      if (data.toString() === 'stop') { server.close(); control.close(); }
    });
  });
  control.on('error', () => { console.error('Another preview owns the checkout control pipe.'); process.exit(1); });
  server.on('error', () => { console.error('Loopback port unavailable. Select another -Port.'); process.exit(1); });
  control.listen(pipe, () => server.listen(Number(process.argv[2]), '127.0.0.1', () =>
    console.log('http://127.0.0.1:' + server.address().port + '/approvals/overview')));
}
