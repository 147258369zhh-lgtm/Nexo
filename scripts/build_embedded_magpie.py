#!/usr/bin/env python3
"""Reproducible Magpie gateway, without desktop binaries or unpinned build inputs."""
import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import zipfile

REVISION = 'v0.1.6903'
GO_VERSION = 'go1.26.8'
REPO = Path(__file__).resolve().parents[1]
SOURCE_SHA = 'b5807a1487cc91483295e90fccd706e3b707d6d0ab65265e6e737e9cad0d9eef'
GO_ARCHIVES = {
    'win32': ('windows-amd64.zip', 'b92c3b2adae85a11ba71fe7216daf0d84e82af4c8ab6c5625807f28622043a59'),
    'linux': ('linux-amd64.tar.gz', 'd0f743b33e8d8945e6b1f432edd15785c70507121d6e2a723b21285eddf8b57b'),
}


def fetch(path, url, digest):
    if not path.exists():
        partial = path.with_suffix(path.suffix + '.part')
        subprocess.run(['curl', '-fLsS', '--retry', '2', '--max-time', '300', url, '-o', str(partial)], check=True)
        verify(partial, digest)
        partial.replace(path)
    verify(path, digest)
    return path


def verify(path, digest):
    with path.open('rb') as src:
        actual = hashlib.file_digest(src, 'sha256').hexdigest()
    if actual != digest:
        raise SystemExit(f'Checksum mismatch: {path.name}; delete that cached archive and retry.')


def patch(path, needle, new):
    text = path.read_text(encoding='utf-8')
    if text.count(needle) != 1:
        raise SystemExit(f'Unexpected Magpie patch anchor in {path.name}: {needle}')
    path.write_text(text.replace(needle, new), encoding='utf-8')


def patch_redaction(source, bridge):
    # Preserve the upstream streaming parser. A Nexo writer may only restore
    # secrets actually masked for its request, even with concurrent sessions.
    folder = source/'internal/redact'
    shutil.copyfile(bridge/'redact_nexo.go', folder/'redact_nexo.go')
    core, body, writer = (folder/name for name in ('redact.go', 'json.go', 'writer.go'))
    patch(source/'internal/gateway/gateway.go',
          'redact.SetSentPath(filepath.Join(settings.Dir(), "redact-sent"))',
          'if !redact.NexoEmbedded() { redact.SetSentPath(filepath.Join(settings.Dir(), "redact-sent")) }')
    patch(core, 'Seen func(Hit)', 'Seen func(Hit)\n\tnexoValues map[string]string')
    patch(core, 'func (o Options) put() func(kind, v string) string {',
          'func (o Options) put() func(kind, v string) string {\n'
          '\tif o.nexoValues != nil { return o.nexoPut }')
    for path, signature, result in (
        (core, 'func restore(s string, escaped bool, put map[string]int, unresolved *int', 'string'),
        (body, 'func restoreJSON(body []byte, put map[string]int, unresolved *int', '[]byte'),
    ):
        patch(path, signature + ') ' + result + ' {',
              signature + ', scope ...map[string]string) ' + result + ' {')
    patch(core, 's = restoreShapes(s, put)',
          'if len(scope) == 0 || scope[0] == nil { s = restoreShapes(s, put) }')
    patch(core, 'a, z, enc := braces(s, a, z)',
          'if len(scope) > 0 && scope[0] != nil {\n'
          '\t\t\tv, ok = scope[0][p]\n\t\t\tif !ok { continue }\n\t\t}\n'
          '\t\ta, z, enc := braces(s, a, z)')
    for call in ('restore(s, asJSON(key, typ), put, unresolved)',
                 'restore(string(body), false, put, unresolved)'):
        patch(body, call, call[:-1] + ', scope...)')
    patch(writer, 'type Writer struct {', 'type Writer struct {\n\tnexoValues map[string]string')
    for call in ('restoreJSON(rw.buf.Bytes(), rw.count(), &rw.missed)',
                 'restore(rw.buf.String(), false, rw.count(), &rw.missed)',
                 'restore(string(ev), false, rw.count(), &rw.missed)',
                 'restoreJSON(data, rw.count(), &rw.missed)',
                 'restore(s, asJSON(key, typ), rw.count(), nil)'):
        patch(writer, call, call[:-1] + ', rw.nexoValues)')
    patch(writer, 'Restore(s[:len(s)-n], asJSON(key, typ))',
          'restore(s[:len(s)-n], asJSON(key, typ), nil, nil, rw.nexoValues)')


def main():
    cli = argparse.ArgumentParser()
    cli.add_argument('--work', type=Path, required=True)
    cli.add_argument('--jni', type=Path, required=True)
    cli.add_argument('--assets', type=Path, required=True)
    cli.add_argument('--go', type=Path)
    cli.add_argument('--host-test', action='store_true')
    args = cli.parse_args()
    root = args.work.resolve()
    root.mkdir(parents=True, exist_ok=True)
    go = args.go.resolve() if args.go else root/'go/bin'/('go.exe' if sys.platform == 'win32' else 'go')
    if not go.is_file() and not args.go:
        spec = GO_ARCHIVES.get(sys.platform)
        if spec is None:
            raise SystemExit('Supply the pinned Go compiler path with --go or NEXO_MAGPIE_GO on this host.')
        name = f'{GO_VERSION}.{spec[0]}'
        archive = fetch(root/name, f'https://go.dev/dl/{name}', spec[1])
        if name.endswith('.zip'):
            with zipfile.ZipFile(archive) as src:
                src.extractall(root)
        else:
            with tarfile.open(archive) as src:
                src.extractall(root, filter='data')
    env = dict(os.environ, GOTOOLCHAIN='local', GOWORK='off', GOFLAGS='-mod=readonly', CGO_ENABLED='0')
    env.pop('GOOS', None)
    env.pop('GOARCH', None)
    version = subprocess.check_output([go, 'version'], env=env, text=True).split()
    if version[:3] != ['go', 'version', GO_VERSION]:
        raise SystemExit(f'Magpie requires {GO_VERSION}')
    archive = fetch(root/f'magpie-{REVISION}.tar.gz', f'https://codeload.github.com/yetone/magpie/tar.gz/refs/tags/{REVISION}', SOURCE_SHA)
    source = root/f'magpie-{REVISION[1:]}'
    # Re-extract the pinned source (and thus restore the anchors) before patching.
    with tarfile.open(archive) as src:
        src.extractall(root, filter='data')
    bridge = REPO/'native/embedded-magpie'
    patch_redaction(source, bridge)
    entry = source/'cmd/nexo-magpie'
    entry.mkdir(parents=True, exist_ok=True)
    for name in ('main.go', 'daemon_nexo.go', 'privacy_nexo.go', 'main_test.go', 'privacy_nexo_test.go'):
        shutil.copyfile(bridge/name, entry/name)
    secure = source/'internal/nexosecure'
    secure.mkdir(parents=True, exist_ok=True)
    for name in ('securestore.go', 'securestore_test.go'):
        shutil.copyfile(bridge/'securestore'/name, secure/name)
    prov = source/'internal/provider'
    gateway = source/'internal/gateway'
    shutil.copyfile(bridge/'provider_nexo.go', prov/'provider_nexo.go')
    for cn_name in (
        'cn_accounts_nexo.go',
        'cn_pool_nexo.go',
        'cn_quota_nexo.go',
        'cn_checkin_nexo.go',
        'cn_workbuddy_nexo.go',
        'cn_zcode_nexo.go',
        'cn_mimo_nexo.go',
        'cn_trae_nexo.go',
        'cn_qoder_nexo.go',
        'cn_nexo_test.go',
        'cn_checkin_settings_nexo_test.go',
        'cn_pool_strategy_nexo_test.go',
    ):
        shutil.copyfile(bridge/cn_name, prov/cn_name)
    shutil.copyfile(bridge/'gateway_nexo.go', gateway/'gateway_nexo.go')
    # The upstream quota report projects away the period. Retain it in memory
    # so pace can identify weekly allowances without guessing from a label.
    patch(prov/'quotas.go', 'type QuotaSpan struct {',
          'type QuotaSpan struct {\n\tSpan time.Duration `json:"-"`')
    patch(prov/'quotas.go', 's := QuotaSpan{Unlimited: w.Unlimited,',
          's := QuotaSpan{Span: w.Span, Unlimited: w.Unlimited,')
    patch(
        prov/'account.go',
        '\treturn placeMoved(out, pluginAccounts())',
        '\tout = append(out, nexoCNAccountProviders()...)\n\treturn placeMoved(out, pluginAccounts())',
    )
    for method, result in [('load() file', 'file{Providers: []Provider{nexoEmbeddedProvider.clone()}}'),
                           ('allProviders() []Provider', '[]Provider{nexoEmbeddedProvider.clone()}')]:
        anchor = f'func {method} {{'
        patch(prov/'provider.go', anchor, anchor + '\n\tif nexoEmbeddedProvider != nil { return ' + result + ' }')
    steady = source/'internal/steady/steady.go'
    patch(steady, 'import (', 'import (\n\t"github.com/yetone/magpie/internal/nexosecure"')
    for signature in ('func ReadFile(p string) ([]byte, error) {', 'func ReadThere(p string) ([]byte, error) {'):
        patch(steady, signature, signature + '\n\tif nexosecure.Protected(p) { return nexosecure.Read(p) }')
    signature = 'func ReadThereInto(p string, buf []byte) ([]byte, error) {'
    patch(steady, signature, signature + '\n\tif nexosecure.Protected(p) { return nexosecure.Read(p) }')
    signature = 'func WriteFile(p string, b []byte, perm fs.FileMode) error {'
    patch(steady, signature, signature + '\n\tif nexosecure.Protected(p) { return nexosecure.Write(p, b) }')
    lastgood = source/'internal/lastgood/lastgood.go'
    patch(lastgood, 'import (', 'import (\n\t"github.com/yetone/magpie/internal/nexosecure"')
    signature = 'func KeepBad(path string, b []byte) (string, error) {'
    patch(lastgood, signature, signature + '\n\tif nexosecure.Protected(path) { return "", fmt.Errorf("invalid encrypted credential file") }')
    for name, pathfunc in [('qianfan_plan.go', 'qianfanPath'), ('qianwen_plan.go', 'qianwenPath'),
                           ('stepfun_plan.go', 'stepfunPath')]:
        patch(prov/name, 'import (', 'import (\n\t"github.com/yetone/magpie/internal/steady"')
        patch(prov/name, f'os.ReadFile({pathfunc}())', f'steady.ReadFile({pathfunc}())')
    patch(prov/'kiro.go', 'import (', 'import (\n\t"github.com/yetone/magpie/internal/nexosecure"')
    signature = 'func writeFileAtomic(path string, b []byte) error {'
    patch(prov/'kiro.go', signature, signature + '\n\tif nexosecure.Protected(path) { return nexosecure.Write(path, b) }')
    plugin = source/'internal/plugin'
    patch(plugin/'host.go', 'import (', 'import (\n\t"github.com/yetone/magpie/internal/nexosecure"')
    patch(plugin/'host.go', '"authPath":      AuthPath(),', '"authPath":      AuthPath(),\n\t\t"nexoCredentialKey": nexosecure.HostKey(),')
    host = plugin/'host.js'
    patch(host, 'createHash, randomUUID', 'createHash, randomUUID, createCipheriv, createDecipheriv, randomBytes')
    patch(host, 'let authPath = ""', 'let authPath = ""\n' + (bridge/'plugin_secure_nexo.js').read_text(encoding='utf-8'))
    patch(host, '    authPath = p.authPath', '    authPath = p.authPath\n    nexoKey = p.nexoCredentialKey ? Buffer.from(p.nexoCredentialKey, "base64") : null')
    for signature in ('function readFileSteady(p) {', 'async function readFileSteadyAsync(p) {'):
        patch(host, signature, signature + '\n  if (nexoKey) { try { return nexoRead(p) } catch (e) { if (e?.code === \"ENOENT\") return null; throw e } }')
    patch(host, 'parseAuth(fs.readFileSync(authPath + ".bak", "utf8"))', 'parseAuth(nexoRead(authPath + ".bak").toString("utf8"))')
    patch(host, 'async function writeDurable(p, data) {', 'async function writeDurable(p, data) {\n  if (nexoKey) data = nexoSeal(data)')
    patch(host, '    // and a file held open by a reader refuses', '    if (nexoKey && !nexoOpen(fs.readFileSync(tmp)).equals(nexoPlain)) throw new Error("credential verification failed")\n    // and a file held open by a reader refuses')
    patch(host, '  if (nexoKey) data = nexoSeal(data)', '  const nexoPlain = data\n  if (nexoKey) { try { nexoRead(p) } catch (e) { if (e?.code !== \"ENOENT\") throw e } data = nexoSeal(data) }')
    patch(host, 'function keepBad(buf) {', 'function keepBad(buf) {\n  if (nexoKey) throw new Error("invalid encrypted credential file")')
    patch(host, '    old = fs.readFileSync(bak)', '    old = nexoRead(bak)')
    patch(prov/'fold.go', 'import (', 'import (\n\t"github.com/yetone/magpie/internal/steady"')
    patch(prov/'fold.go', 'os.ReadFile(Path())', 'steady.ReadFile(Path())')
    patch(gateway/'gateway.go', '\ts.loadSights()\n\treturn s', '\tif nexoUpstream != nil { s.client = nexoEmbeddedClient() } else { s.loadSights() }\n\treturn s')
    for name, anchor in [
        ('lan.go', 'func appendUsageWith(r *http.Request, rec usage.Record, x usage.Extra) {'),
        ('vision_cache.go', 'func (s *Server) saveSight(key, text, by string) {'),
    ]:
        patch(gateway/name, anchor, anchor + '\n\tif nexoUpstream != nil { return }')
    if args.host_test:
        subprocess.run([go, 'test', './internal/nexosecure'], check=True, cwd=source, env=env)
        subprocess.run([go, 'test', '-tags', 'nogui', './cmd/nexo-magpie'], check=True, cwd=source, env=env)
        subprocess.run([go, 'test', '-tags', 'nogui', '-run', 'TestNexo', './internal/provider'], check=True, cwd=source, env=env)
    env.update(GOOS='android', GOARCH='arm64')
    out = args.jni.resolve()/'arm64-v8a/libnexo_magpie_exec.so'
    out.parent.mkdir(parents=True, exist_ok=True)
    staged = root/'libnexo_magpie_exec.so'
    subprocess.run([go, 'build', '-buildvcs=false', '-trimpath', '-tags', 'nogui', '-ldflags', '-s -w', '-o', staged,
                    './cmd/nexo-magpie'], check=True, cwd=source, env=env)
    notices = args.assets.resolve()/'licenses/embedded-magpie'
    if notices.exists():
        shutil.rmtree(notices)
    notices.mkdir(parents=True, exist_ok=True)
    output = subprocess.check_output([go, 'list', '-deps', '-tags', 'nogui',
        '-f', '{{if .Module}}{{.Module.Path}}{{"\t"}}{{.Module.Version}}{{"\t"}}{{.Module.Dir}}{{end}}',
        './cmd/nexo-magpie'], cwd=source, env=env, text=True)
    for line in sorted(set(output.splitlines()) - {''}):
        module, version, directory = line.split('\t')
        target = notices.joinpath(*module.split('/'))
        target.mkdir(parents=True, exist_ok=True)
        (target/'VERSION.txt').write_text((version or REVISION) + '\n', encoding='utf-8')
        current = Path(directory)
        # Some Go submodules (for example grpc security modules) inherit the
        # root notice file carried in the module archive.
        for item in current.iterdir():
            if item.is_file() and item.name.upper().startswith(('LICENSE', 'COPYING', 'NOTICE', 'THIRD_PARTY_NOTICES', 'PATENTS')):
                shutil.copyfile(item, target/item.name)
    shutil.copyfile(go.parent.parent/'LICENSE', notices/'GO-LICENSE.txt')
    shutil.copyfile(staged, out)


if __name__ == '__main__':
    main()
