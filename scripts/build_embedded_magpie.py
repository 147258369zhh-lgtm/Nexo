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

REVISION = 'v0.1.6224'
GO_VERSION = 'go1.26.8'
REPO = Path(__file__).resolve().parents[1]
SOURCE_SHA = '46bac5892bd87a47f7e676021ff2c1a60ad360a617d8e2c37efdaae64b3d9672'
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
    entry = source/'cmd/nexo-magpie'
    entry.mkdir(parents=True, exist_ok=True)
    for name in ('main.go', 'daemon_nexo.go', 'main_test.go'):
        shutil.copyfile(bridge/name, entry/name)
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
    ):
        shutil.copyfile(bridge/cn_name, prov/cn_name)
    shutil.copyfile(bridge/'gateway_nexo.go', gateway/'gateway_nexo.go')
    patch(
        prov/'account.go',
        '\treturn placeMoved(out, pluginAccounts())',
        '\tout = append(out, nexoCNAccountProviders()...)\n\treturn placeMoved(out, pluginAccounts())',
    )
    for method, result in [('load() file', 'file{Providers: []Provider{nexoEmbeddedProvider.clone()}}'),
                           ('allProviders() []Provider', '[]Provider{nexoEmbeddedProvider.clone()}')]:
        anchor = f'func {method} {{'
        patch(prov/'provider.go', anchor, anchor + '\n\tif nexoEmbeddedProvider != nil { return ' + result + ' }')
    patch(gateway/'gateway.go', '\ts.loadSights()\n\treturn s', '\tif nexoUpstream != nil { s.client = nexoEmbeddedClient() } else { s.loadSights() }\n\treturn s')
    for name, anchor in [
        ('lan.go', 'func appendUsage(r *http.Request, rec usage.Record) {'),
        ('vision_cache.go', 'func (s *Server) saveSight(key, text, by string) {'),
    ]:
        patch(gateway/name, anchor, anchor + '\n\tif nexoUpstream != nil { return }')
    if args.host_test:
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
