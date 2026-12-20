// github.com:443 当前不通（api 正常），走 Git Data API 直接落提交：
// 把本地 HEAD 相对远端 main 的全部改动推上去（新增 / 修改 / 删除 / 可执行位都保留）。
// 不打印令牌；所有请求都带 Authorization。
//   node test/push_api.js            # 提交说明取 base..HEAD 的 git log
//   CI_MSG='...' node test/push_api.js
const https = require('https');
const fs = require('fs');
const path = require('path');
const { execSync } = require('child_process');

const REPO = '1010003460-art/decal-app';
const ROOT = path.resolve(__dirname, '..');
const git = (cmd) => execSync(cmd, { cwd: ROOT, encoding: 'utf8', maxBuffer: 64 * 1024 * 1024 });

const TOK = execSync(
  `printf 'protocol=https\\nhost=github.com\\n\\n' | git credential fill`,
  { encoding: 'utf8', shell: 'C:\\Program Files\\Git\\bin\\bash.exe' }
).split('\n').find(l => l.startsWith('password=')).slice(9).trim();

function api(method, p, body) {
  return new Promise((res, rej) => {
    const data = body ? JSON.stringify(body) : null;
    const req = https.request({
      host: 'api.github.com', path: p, method,
      headers: {
        Authorization: `Bearer ${TOK}`,
        'User-Agent': 'decal-ci',
        Accept: 'application/vnd.github+json',
        ...(data ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) } : {}),
      },
    }, r => {
      let b = '';
      r.on('data', d => b += d);
      r.on('end', () => {
        let j = null;
        try { j = JSON.parse(b); } catch (_) {}
        if (r.statusCode >= 400) rej(new Error(`${method} ${p} -> ${r.statusCode} ${b.slice(0, 300)}`));
        else res(j);
      });
    });
    req.on('error', rej);
    if (data) req.write(data);
    req.end();
  });
}

// API 落出来的提交本地 git 里没有对象，所以「上次推了本地哪个 HEAD」记在 .git/api_pushed_head，
// 下次拿它算 diff；再核对远端 main 的 tree 与它一致（防止别人改过远端）。
const STATE = path.join(ROOT, '.git', 'api_pushed_head');
const STATE_TREE = path.join(ROOT, '.git', 'api_pushed_tree');
const readState = () => (fs.existsSync(STATE) ? fs.readFileSync(STATE, 'utf8').trim() : '');
const readTreeState = () => (fs.existsSync(STATE_TREE) ? fs.readFileSync(STATE_TREE, 'utf8').trim() : '');

(async () => {
  const head = git('git rev-parse HEAD').trim();
  const ref = await api('GET', `/repos/${REPO}/git/ref/heads/main`);
  const baseSha = ref.object.sha;
  console.log('base =', baseSha.slice(0, 7), ' head =', head.slice(0, 7));
  if (baseSha === head) { console.log('already up to date'); return; }

  let prev = readState();
  if (!prev) {
    try { if (git(`git cat-file -t ${baseSha}`).trim() === 'commit') prev = baseSha; } catch (_) {}
  }
  if (!prev) throw new Error('没有上次推送记录（.git/api_pushed_head），远端 main 本地也没有；先 fetch 再推');

  const baseCommit = await api('GET', `/repos/${REPO}/git/commits/${baseSha}`);
  // 上次推送后远端应有的 tree：优先用记下来的（worktree 换行差异会让本地 tree 与远端差个别的文件）
  const expectedTree = readTreeState() || git(`git log -1 --format=%T ${prev}`).trim();
  if (baseCommit.tree.sha !== expectedTree) {
    throw new Error(`远端 main 的 tree ${baseCommit.tree.sha.slice(0, 7)} 与上次推送的 ${expectedTree.slice(0, 7)} 不一致，远端被改过，先人工核对`);
  }

  const diff = git(`git diff --name-status --no-renames ${prev} ${head}`);
  const tree = [];
  for (const line of diff.split('\n').filter(Boolean)) {
    const [st, f] = line.split('\t');
    if (st === 'D') {
      tree.push({ path: f, mode: '100644', type: 'blob', sha: null });
      console.log(`  del  ${f}`);
      continue;
    }
    // 内容与 mode 都取本地 git 对象库（HEAD 的 blob），不读工作区：
    // Windows 工作区可能被 autocrlf 改过换行，读盘会和仓库内容对不上
    const m = git(`git ls-tree HEAD -- "${f}"`).match(/^(\d+) blob ([0-9a-f]+)\t/);
    if (!m) throw new Error(`local blob not found: ${f}`);
    const buf = execSync(`git cat-file blob ${m[2]}`, { cwd: ROOT, maxBuffer: 64 * 1024 * 1024 });
    const blob = await api('POST', `/repos/${REPO}/git/blobs`, {
      content: buf.toString('base64'), encoding: 'base64',
    });
    tree.push({ path: f, mode: m[1], type: 'blob', sha: blob.sha });
    console.log(`  blob ${f}  ${buf.length}B  ${m[1]}`);
  }
  if (!tree.length) { console.log('no file changes'); return; }

  const newTree = await api('POST', `/repos/${REPO}/git/trees`, {
    base_tree: baseCommit.tree.sha, tree,
  });
  console.log('tree =', newTree.sha.slice(0, 7));
  const localTree = git('git log -1 --format=%T HEAD').trim();
  if (newTree.sha !== localTree) console.warn(`WARN: 远端 tree 与本地 HEAD tree 不同（${localTree.slice(0, 7)}），可能漏文件`);

  const MSG = (process.env.CI_MSG || git(`git log --format=%B ${prev}..${head}`)).trim();
  const commit = await api('POST', `/repos/${REPO}/git/commits`, {
    message: MSG, tree: newTree.sha, parents: [baseSha],
  });
  console.log('commit =', commit.sha.slice(0, 7));

  await api('PATCH', `/repos/${REPO}/git/refs/heads/main`, { sha: commit.sha, force: false });
  fs.writeFileSync(STATE, head + '\n');
  fs.writeFileSync(STATE_TREE, newTree.sha + '\n');
  console.log('main 已更新 ->', commit.sha);
})().catch(e => { console.error('ERR', e.message); process.exit(1); });
